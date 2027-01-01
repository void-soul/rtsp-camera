package com.gld.rtsp_camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

internal data class MovieSpace(val free: Long, val total: Long) {
    companion object {
        // A SAF document ID is opaque outside Android's own external storage provider.
        fun read(context: Context, tree: String): MovieSpace? {
            val path = if (tree.isEmpty()) {
                if (Build.VERSION.SDK_INT >= 29) Environment.getExternalStorageDirectory()
                else context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            } else {
                val uri = Uri.parse(tree)
                if (uri.authority != "com.android.externalstorage.documents") return null
                val id = DocumentsContract.getTreeDocumentId(uri).substringBefore(':')
                val storage = context.getSystemService(android.os.storage.StorageManager::class.java)
                val volume = storage.storageVolumes.firstOrNull {
                    if (id == "primary") it.isPrimary else id.equals(it.uuid, ignoreCase = true)
                } ?: return null
                if (Build.VERSION.SDK_INT >= 30) volume.directory
                else context.getExternalFilesDirs(null).filterNotNull().firstOrNull { storage.getStorageVolume(it) == volume }
            } ?: return null
            val stat = android.os.StatFs(path.absolutePath)
            return MovieSpace(stat.availableBytes, stat.totalBytes).takeIf { it.total > 0 && it.free in 0..it.total }
        }
    }
}

internal enum class MovieSegment(val code: String, private val seconds: Long = 0, private val bytes: Long = 0) {
    OFF("off"), S10("10s", 10), M10("10min", 600), M30("30min", 1800), M60("60min", 3600),
    MB100("100MB", bytes = 100_000_000), GB2("2GB", bytes = 2_000_000_000), GB4("4GB", bytes = 4_000_000_000);

    fun title(context: Context): String = when {
        this == OFF -> context.getString(R.string.disk_single)
        seconds >= 60 -> context.getString(R.string.disk_minutes, seconds / 60)
        seconds > 0 -> context.getString(R.string.disk_seconds, seconds)
        else -> code.replace("MB", " MB").replace("GB", " GB")
    }

    // Called on sync samples only. Disk stalls should not change media duration.
    fun shouldSplit(elapsedUs: Long, videoBytes: Long) =
        (seconds > 0 && elapsedUs >= seconds * 1_000_000) || (bytes > 0 && videoBytes >= bytes)

    companion object {
        fun parse(code: String?) = entries.firstOrNull { it.code == code }
    }
}

internal class MovieSample(val video: Boolean, val pts: Long, val data: ByteArray, val key: Boolean)

/**
 * Codec callbacks are ordered within a track, not across tracks. Merge by capture
 * PTS before splitting so late audio stays with the previous part and early audio
 * waits for the next one. A keyframe owns audio at the exact cut. Bound lookahead
 * even if a microphone stalls. Held samples still count against MovieBudget.
 */
internal class MovieInterleaver(private val write: (MovieSample) -> Unit) {
    private val video = ArrayDeque<MovieSample>()
    private val audio = ArrayDeque<MovieSample>()
    private var bytes = 0

    fun add(sample: MovieSample) {
        (if (sample.video) video else audio).addLast(sample)
        bytes += sample.data.size
        drain(false)
    }

    fun finish() = drain(true)

    private fun drain(finishing: Boolean) {
        while (video.isNotEmpty() || audio.isNotEmpty()) {
            val track = when {
                video.isEmpty() -> audio
                audio.isEmpty() -> video
                video.first().pts <= audio.first().pts -> video
                else -> audio
            }
            if (!finishing && (audio.isEmpty() || video.isEmpty()) &&
                track.last().pts - track.first().pts < 250_000L && bytes < 6 * 1024 * 1024 &&
                track.size < 60) return
            val next = track.removeFirst()
            bytes -= next.data.size
            write(next)
        }
    }
}

/** All I/O, even closing a removed volume, stays off the codec and UI threads. */
internal class MovieRecorder(
    private val context: Context, private val tree: String, private val audio: Boolean,
    private val segment: MovieSegment, private val stats: TakeStats,
    private val cameraName: String, private val matchName: String?,
    private val thumbnails: KeyframeFinder?,
    private val started: (String) -> Unit, private val failed: (Int) -> Unit
) {
    private val io = Executors.newSingleThreadExecutor()
    private val budget = MovieBudget()
    private val interleaver = if (audio) MovieInterleaver(::writeSample) else null
    private var accepting = true
    @Volatile private var error = 0
    private var output: MovieFile? = null
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var origin = 0L
    private var videoPts = -1L
    private var audioPts = -1L
    private var bytes = 0L
    private var lastName = ""
    private var part = 0
    @Volatile var frames = 0L
        private set
    @Volatile var videoBytes = 0L
        private set
    @Volatile var writtenBytes = 0L
        private set
    private var savedBytes = 0L
    private var durationMs = 0L
    private val prefix = SimpleDateFormat("'RTSP_'yyyyMMdd_HHmmss", Locale.US).format(Date()) +
        "_" + UUID.randomUUID().toString().take(6)

    @Synchronized private fun fail(reason: Int) {
        if (error != 0) return
        error = reason
        failed(reason)
    }

    fun requestStartKeyframe(pts: Long, key: Boolean) = stats.startKeys?.request(pts, key) == true

    // A codec buffer is only valid until releaseOutputBuffer. Reserve space before copying.
    @Synchronized fun offer(video: Boolean, format: MediaFormat, data: ByteBuffer, pts: Long, key: Boolean) {
        if (!accepting || error != 0) return
        // Keep warming the codec, but don't allocate/copy discarded pre-roll.
        if (video && stats.plan != null && pts / 1000.0 < stats.plan.deadline) return
        val size = data.remaining()
        if (!budget.take(size)) return fail(R.string.disk_slow)
        val sample = MovieSample(video, pts, ByteArray(size).also { data.get(it) }, key)
        io.execute {
            if (video) videoFormat = format else audioFormat = format
            if (interleaver == null) writeSample(sample) else interleaver.add(sample)
        }
    }

    private fun writeSample(sample: MovieSample) {
        try {
            if (error == 0) write(sample.video, sample.data, sample.pts, sample.key)
        } catch (e: Exception) {
            Log.e("MovieRecorder", "Write failed", e)
            fail(R.string.disk_error)
        } finally {
            budget.release(sample.data.size)
        }
    }

    private fun write(video: Boolean, data: ByteArray, pts: Long, key: Boolean) {
        if (video && key && output != null && segment.shouldSplit(pts - origin, bytes)) closePart()
        if (output == null) {
            if (!video || !key || (audio && audioFormat == null)) return
            val take = stats.plan?.let {
                if (pts/1000.0 < it.deadline) return
                "%s_%s_%d_".format(Locale.US, it.id,SyncService.cameraID,pts + (it.offset * 1000).toLong())
            }.orEmpty()
            part++
            val name = if (matchName == null) take + prefix + "_" + part + ".mp4"
                else RecordingNames.filename(cameraName, part)
            val file = MovieFile(context, tree, name, matchName, cameraName, part)
            output = file
            file.open(checkNotNull(videoFormat), audioFormat)
            origin = pts
            videoPts = -1
            audioPts = -1
            lastName = file.displayName
        }
        val delta = pts - origin
        if (delta < 0) return
        val time = maxOf(delta, (if (video) videoPts else audioPts) + 1)
        val file = checkNotNull(output)
        if (video) videoPts = time else audioPts = time
        val flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        file.write(video, data, time, flags)
        writtenBytes += data.size
        if (video) {
            stats.append(pts, bytes == 0L)
            if (bytes == 0L) started(lastName)
            bytes += data.size
            frames++
            videoBytes += data.size
            if (key) thumbnails?.offer(checkNotNull(videoFormat), data, pts)
        }
    }

    private fun closePart() {
        val file = output ?: return
        output = null
        val (size, duration) = file.finish(bytes)
        lastName = file.displayName
        savedBytes += size
        durationMs += duration
        bytes = 0
    }

    @Synchronized fun finish(done: (Int, String, Long, Long) -> Unit) {
        if (!accepting) return
        accepting = false
        io.execute {
            try {
                interleaver?.finish()
                closePart()
            } catch (e: Exception) {
                Log.e("MovieRecorder", "Could not finalize MP4", e)
                fail(R.string.disk_error)
            }
            thumbnails?.close()
            if (lastName.isEmpty()) fail(R.string.disk_empty)
            done(error, lastName, savedBytes, durationMs)
        }
        io.shutdown()
    }
}

internal class MovieBudget {
    private var count = 0
    private var bytes = 0
    @Synchronized fun take(size: Int): Boolean {
        if (size !in 1..(12 * 1024 * 1024 - bytes) || count >= 180) return false
        count++
        bytes += size
        return true
    }
    @Synchronized fun release(size: Int) { count--; bytes -= size }
}

private class MovieFile(context: Context, private val tree: String, private val name: String,
                        private val matchName: String?, camera: String, part: Int) {
    private val resolver = context.contentResolver
    private val legacy = if (Build.VERSION.SDK_INT < 29 && tree.isEmpty()) {
        val root = checkNotNull(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES))
        if (matchName == null) File(root, name) else RecordingNames.reserve(root, matchName, camera, part)
    } else null
    var displayName = legacy?.name ?: name
        private set
    private var uri: Uri? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var muxer: MediaMuxer? = null
    private var running = false
    private var videoTrack = -1
    private var audioTrack = -1

    // A provider may resolve a name collision at creation or when publishing the MP4.
    private fun readDisplayName(dest: Uri) {
        if (matchName == null) return
        runCatching {
            resolver.query(dest, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) displayName = it.getString(0) ?: displayName
            }
        }.onFailure { Log.w("MovieRecorder", "Could not read the saved file name", it) }
    }

    private fun documentDirectory(root: Uri): Uri {
        val id = DocumentsContract.getTreeDocumentId(root)
        val dir = DocumentsContract.buildDocumentUriUsingTree(root, id)
        val match = matchName ?: return dir
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(root, id)
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE)
        checkNotNull(resolver.query(children, columns, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(0) != match) continue
                check(cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
                return DocumentsContract.buildDocumentUriUsingTree(root, cursor.getString(1))
            }
        }
        return checkNotNull(DocumentsContract.createDocument(resolver, dir, DocumentsContract.Document.MIME_TYPE_DIR, match))
    }

    fun open(video: MediaFormat, audio: MediaFormat?) {
        val mp4 = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        val target = if (legacy != null) MediaMuxer(legacy.absolutePath, mp4) else {
            check(Build.VERSION.SDK_INT >= 26)
            val dest = if (tree.isNotEmpty()) {
                val dir = documentDirectory(Uri.parse(tree))
                DocumentsContract.createDocument(resolver, dir, "video/mp4", name)
            } else {
                check(Build.VERSION.SDK_INT >= 29)
                resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/RTSPCamera" + (matchName?.let { "/$it" } ?: ""))
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                })
            }
            uri = checkNotNull(dest)
            readDisplayName(dest)
            val fd = checkNotNull(resolver.openFileDescriptor(dest, "rw"))
            descriptor = fd
            MediaMuxer(fd.fileDescriptor, mp4)
        }
        muxer = target
        videoTrack = target.addTrack(video)
        if (audio != null) audioTrack = target.addTrack(audio)
        target.start()
        running = true
    }

    fun write(video: Boolean, data: ByteArray, time: Long, flags: Int) {
        val info = MediaCodec.BufferInfo().apply { set(0, data.size, time, flags) }
        checkNotNull(muxer).writeSampleData(if (video) videoTrack else audioTrack, ByteBuffer.wrap(data), info)
    }

    fun finish(bytes: Long): Pair<Long, Long> {
        try {
            try {
                if (running) muxer?.stop()
            } finally { muxer?.release() }
            descriptor?.fileDescriptor?.sync()
            val length = descriptor?.statSize ?: legacy?.length() ?: 0
            check(bytes > 0 && length > 0)
            val reader = android.media.MediaMetadataRetriever()
            val duration = try {
                if (legacy != null) reader.setDataSource(legacy.absolutePath)
                else reader.setDataSource(checkNotNull(descriptor).fileDescriptor)
                check(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes")
                checkNotNull(reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
            } finally { reader.release() }
            if (tree.isEmpty() && Build.VERSION.SDK_INT >= 29) {
                check(resolver.update(checkNotNull(uri), ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }, null, null) == 1)
                readDisplayName(checkNotNull(uri))
            }
            return length to duration
        } finally {
            descriptor?.close()
            if (bytes == 0L) {
                legacy?.delete()
                uri?.let {
                    if (tree.isEmpty()) resolver.delete(it, null, null)
                    else DocumentsContract.deleteDocument(resolver, it)
                }
            }
        }
    }
}
