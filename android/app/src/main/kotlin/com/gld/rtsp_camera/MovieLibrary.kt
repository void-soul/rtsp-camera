package com.gld.rtsp_camera

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/** A single byte range, including large (>2 GiB) parts. Reject malformed/multi-range requests. */
internal data class MovieRange(val start: Long, val end: Long) {
    val length get() = end - start + 1
    companion object {
        private val syntax = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)
        fun resolve(headers: List<String>, size: Long): MovieRange? {
            if (size <= 0) return null
            if (headers.isEmpty()) return MovieRange(0, size - 1)
            val (a, b) = syntax.matchEntire(headers.singleOrNull() ?: return null)?.destructured ?: return null
            if (a.isEmpty()) {
                val suffix = b.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return MovieRange(maxOf(0, size - suffix), size - 1)
            }
            val start = a.toLongOrNull() ?: return null
            val end = if (b.isEmpty()) size - 1 else minOf(size - 1, b.toLongOrNull() ?: return null)
            return if (start <= end) MovieRange(start, end) else null
        }
    }
}

/** Only sealed, app-created parts. A wire ID is never interpreted as a URI or file path. */
internal object MovieLibrary {
    private const val INDEX = "finished_movies"
    private val download = Semaphore(2)
    private val scanning = AtomicBoolean()
    private val worker = Executors.newSingleThreadExecutor { job -> Thread(job, "MovieDigest").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
    } }
    private val request = Regex("GET /v1/files/([a-fA-F0-9-]{36}) HTTP/1\\.1")
    private fun index(c: Context) = c.getSharedPreferences(INDEX, Context.MODE_PRIVATE)

    // An external document or MediaStore ID can be reused after the original was removed.
    private fun identity(fd: java.io.FileDescriptor): String {
        val stat = android.system.Os.fstat(fd)
        return listOf(stat.st_ino,stat.st_size,stat.st_mtime).joinToString(":")
    }

    private fun open(context: Context, item: JSONObject): java.io.FileInputStream? {
        val uri = Uri.parse(item.getString("uri"))
        val descriptor = context.contentResolver.openFileDescriptor(uri,"r") ?: return null
        val input = android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        if (runCatching { identity(input.fd) == item.getString("fileKey") }.getOrDefault(false)) return input
        input.close()
        return null
    }

    fun register(context: Context, takeID: String, part: Int, name: String, bytes: Long, durationMs: Long, uri: Uri) {
        if (bytes <= 0 || durationMs <= 0) return
        val key = context.contentResolver.openFileDescriptor(uri,"r")?.use { identity(it.fileDescriptor) } ?: return
        val id = UUID.randomUUID().toString()
        val item = JSONObject().put("id",id).put("takeID",takeID).put("name",name).put("part",part)
            .put("bytes",bytes).put("durationMs",durationMs).put("uri",uri.toString()).put("fileKey",key).put("sha256","")
        index(context).edit().putString(id,item.toString()).apply()
    }

    // Digest generation is lazy, serial, and suspended while the camera writes a take.
    @Volatile var writing = false
    fun list(context: Context): String {
        val entries = index(context).all.values.mapNotNull { runCatching { JSONObject(it as String) }.getOrNull() }
        val pending = entries.filter { it.optString("sha256").isEmpty() }
        if (!writing && pending.isNotEmpty() && scanning.compareAndSet(false,true)) worker.execute {
            try {
                for (item in pending) {
                    if (writing) break
                    runCatching {
                        val sum = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(256 * 1024)
                        var count = 0L
                        open(context,item)?.use { input ->
                            while (!writing) {
                                val n = input.read(buf)
                                if (n < 0) break
                                count += n
                                sum.update(buf,0,n)
                            }
                        }
                        if (count == item.getLong("bytes")) {
                            val hash = sum.digest().joinToString("") { "%02x".format(it) }
                            val updated = JSONObject(item.toString()).put("sha256",hash)
                            index(context).edit().putString(item.getString("id"),updated.toString()).apply()
                        }
                    }
                }
            } finally { scanning.set(false) }
        }
        val files = JSONArray()
        entries.forEach { item -> files.put(JSONObject(item.toString()).apply { remove("uri"); remove("fileKey") }) }
        return JSONObject().put("cameraID",SyncService.cameraID).put("files",files).toString()
    }

    fun send(context: Context, client: Socket, query: ControlRequest, stopped: () -> Boolean) {
        val out = client.getOutputStream()
        fun error(code: String, extra: String = "") {
            out.write("HTTP/1.1 $code\r\n${extra}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        }
        val id = request.matchEntire(query.line)?.groupValues?.get(1) ?: return error("404 Not Found")
        val item = index(context).getString(id,null)?.let { JSONObject(it) } ?: return error("404 Not Found")
        val size = item.getLong("bytes")
        val range = MovieRange.resolve(query.validators,size)
            ?: return error("416 Range Not Satisfiable","Content-Range: bytes */$size\r\n")
        if (!download.tryAcquire()) return error("503 Service Unavailable")
        var sentHeaders = false
        try {
            val stream = open(context,item) ?: return error("404 Not Found")
            stream.use { input ->
                if (input.channel.size() != size) return error("409 Conflict")
                input.channel.position(range.start)
                val partial = query.validators.isNotEmpty()
                val code = if (partial) "206 Partial Content" else "200 OK"
                val contentRange = if (partial) "Content-Range: bytes ${range.start}-${range.end}/$size\r\n" else ""
                val header = "HTTP/1.1 $code\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\n" +
                    "Cache-Control: no-store\r\n${contentRange}Content-Length: ${range.length}\r\nConnection: close\r\n\r\n"
                sentHeaders = true
                out.write(header.toByteArray())
                val buf = ByteArray(128 * 1024)
                var left = range.length
                while (left > 0 && !stopped()) {
                    val n = input.read(buf,0,minOf(left,buf.size.toLong()).toInt())
                    if (n <= 0) break
                    out.write(buf,0,n)
                    left -= n
                }
            }
        } catch (_: Exception) {
            if (!sentHeaders) error("404 Not Found")
        } finally { download.release() }
    }
}
