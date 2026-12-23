package com.gld.rtsp_camera

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.preference.PreferenceManager
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max

/** Clock state shown in the app and returned by the HTTP control. */
class SyncStatus(
    val cameraID: String, val state: String, val server: String,
    val offsetMS: Double?, val rttMS: Double?, val estimateMS: Double?,
    val driftPPM: Double?, val ageSeconds: Double?, val samples: Int,
    val httpReady: Boolean, val error: String?
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("cameraID", cameraID).put("state", state).put("server", server)
            .put("samples", samples).put("httpReady", httpReady)
        // Absent rather than null, like the iOS app
        offsetMS?.let { o.put("offsetMS", it) }
        rttMS?.let { o.put("rttMS", it) }
        estimateMS?.let { o.put("estimateMS", it) }
        driftPPM?.let { o.put("driftPPM", it) }
        ageSeconds?.let { o.put("ageSeconds", it) }
        error?.let { o.put("error", it) }
        return o.toString()
    }
}

/**
 * Multi-camera sync: follows the NTP clock of a PC on the LAN and can be controlled over HTTP
 * (port 9124). Protocol and behaviour match the iOS app, see ios/SYNC.md.
 */
object SyncService {
    private const val TAG = "SyncService"
    const val HTTP_PORT = 9124

    private lateinit var prefs: SharedPreferences
    var cameraID = ""; private set
    var enabled = false; private set
    var source = ""; private set
    var port = 123; private set
    /** Bearer token for the HTTP control; empty while it is off. Never stored. */
    var token = ""; private set

    private var running = false
    private var poller: Poller? = null
    private var http: ControlServer? = null
    private var lastChange = Double.NEGATIVE_INFINITY

    fun isLocal(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4 || parts.any { it.isEmpty() || it.length > 3 || !it.all { c -> c in '0'..'9' } }) return false
        val b = parts.map { it.toInt() }
        if (b.any { it > 255 }) return false
        return b[0] == 10 || (b[0] == 192 && b[1] == 168) ||
            (b[0] == 172 && b[1] in 16..31) || (b[0] == 169 && b[1] == 254)
    }

    fun isValidID(id: String): Boolean =
        id.length in 1..32 && id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        cameraID = prefs.getString("camera_id", null)
            ?: ("CAM-" + UUID.randomUUID().toString().take(6).uppercase(java.util.Locale.ROOT))
                .also { prefs.edit().putString("camera_id", it).apply() }
        enabled = prefs.getBoolean("sync_enabled", false)
        source = prefs.getString("sync_source", "") ?: ""
        port = prefs.getInt("sync_port", 123).let { if (it in 1..65535) it else 123 }
    }

    /** App in the foreground: resume polling and the HTTP control. */
    @Synchronized
    fun resume() {
        if (running) return
        running = true
        startPoller()
        startHttp()
    }

    /** App in the background without a stream: no sockets, no polling. */
    @Synchronized
    fun pause() {
        running = false
        poller?.cancel(); poller = null
        http?.stop(); http = null
    }

    @Synchronized
    fun configure(id: String, enabled: Boolean, source: String, port: Int, httpOn: Boolean): Boolean {
        if (!isValidID(id) || port !in 1..65535 || (enabled && source.isNotEmpty() && !isLocal(source))) return false
        val changed = this.enabled != enabled || this.source != source || this.port != port
        cameraID = id
        this.enabled = enabled
        this.source = source
        this.port = port
        prefs.edit().putString("camera_id", id).putBoolean("sync_enabled", enabled)
            .putString("sync_source", source).putInt("sync_port", port).apply()
        if (httpOn == token.isEmpty() || (httpOn && http?.ready != true)) {
            http?.stop(); http = null
            token = if (!httpOn) "" else token.ifEmpty { UUID.randomUUID().toString() }
            if (running) startHttp()
        }
        if (changed) {
            poller?.cancel(); poller = null
            SyncClock.reset()
            if (running) startPoller()
        }
        return true
    }

    /** Sample now. False if sync is off, already sampling, or it last started under 3 s ago. */
    @Synchronized
    fun resync(): Boolean = poller?.request() ?: false

    @Synchronized
    fun status(): SyncStatus {
        val server = "$source:$port"
        val ready = http?.ready == true
        val error = http?.error
        if (!enabled) return SyncStatus(cameraID, "off", server, null, null, null, null, null, 0, ready, error)
        val now = SyncClock.now()
        return SyncClock.read { fit ->
            val sample = fit.points.lastOrNull()
            if (sample == null) {
                SyncStatus(cameraID, "waiting", server, null, null, null, null, null, 0, ready, error)
            } else {
                val age = max(0.0, now - sample.time)
                val offset = fit.offset(now)
                val residual = abs(sample.offset + age * fit.drift - offset)
                val estimate = sample.delay / 2 + fit.jitter + residual + age * 0.00005
                val state = when {
                    age > 30 -> "holdover"
                    estimate < 0.003 -> "locked"
                    estimate < 0.008 -> "fair"
                    else -> "poor"
                }
                SyncStatus(cameraID, state, server, offset * 1000, sample.delay * 1000, estimate * 1000,
                    fit.drift * 1e6, age, fit.points.size, ready, error)
            }
        }
    }

    private fun startPoller() {
        if (!enabled || !isLocal(source)) return
        poller = Poller(source, port).also { it.start() }
    }

    private fun startHttp() {
        if (token.isEmpty()) return
        http = ControlServer(token).also { it.start() }
    }

    /** PUT /v1/ntp. Keeps the current offset and slews to the new server. */
    @Synchronized
    private fun changeSource(body: ByteArray): String {
        val host: String
        val newPort: Int
        try {
            val json = JSONObject(String(body, Charsets.UTF_8))
            host = json.getString("host")
            newPort = if (json.isNull("port")) 123 else json.getInt("port")
        } catch (e: Exception) {
            return "400 Bad Request"
        }
        if (!isLocal(host) || newPort !in 1..65535) return "400 Bad Request"
        if (!enabled || !running) return "409 Conflict"
        if (source == host && port == newPort) return "200 OK"
        val now = SyncClock.now()
        if (now - lastChange < 3) return "429 Too Many Requests"
        lastChange = now
        poller?.cancel()
        source = host
        port = newPort
        prefs.edit().putString("sync_source", host).putInt("sync_port", newPort).apply()
        SyncClock.changeSource()
        startPoller()
        return "202 Accepted"
    }

    @Synchronized
    private fun submit(from: Poller, batch: List<ClockSample>) {
        if (poller === from) SyncClock.update(batch) // else: a late answer from the previous server
    }

    /** Five probes every ten seconds; the best three decide (see [ClockFit]). */
    private class Poller(private val host: String, private val port: Int) : Thread("CameraClock") {
        private val lock = java.util.concurrent.locks.ReentrantLock()
        private val wake = lock.newCondition()
        private var cancelled = false
        private var requested = true
        private var polling = false
        private var lastStart = Double.NEGATIVE_INFINITY

        init { isDaemon = true }

        fun cancel() {
            lock.lock()
            try { cancelled = true; wake.signalAll() } finally { lock.unlock() }
        }

        fun request(): Boolean {
            lock.lock()
            try {
                if (cancelled || polling || requested || SyncClock.now() - lastStart < 3) return false
                requested = true
                wake.signalAll()
                return true
            } finally { lock.unlock() }
        }

        private fun pause(ms: Long, untilRequested: Boolean): Boolean {
            lock.lock()
            try {
                var left = ms * 1_000_000
                while (left > 0 && !cancelled && !(untilRequested && requested)) left = wake.awaitNanos(left)
                return !cancelled
            } finally { lock.unlock() }
        }

        override fun run() {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
                while (pause(10_000, untilRequested = true)) {
                    lock.lock()
                    try { requested = false; polling = true; lastStart = SyncClock.now() } finally { lock.unlock() }
                    val batch = ArrayList<ClockSample>(5)
                    for (i in 0 until 5) {
                        probe()?.let { batch.add(it) }
                        if (!pause(120, untilRequested = false)) return
                    }
                    submit(this, batch)
                    lock.lock()
                    try { polling = false } finally { lock.unlock() }
                }
            } catch (e: InterruptedException) {
                // cancelled
            }
        }

        private fun probe(): ClockSample? {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                socket.connect(InetSocketAddress(InetAddress.getByName(host), port))
                val request = ByteArray(48)
                request[0] = 0x23 // NTP v4, client
                val reply = DatagramPacket(ByteArray(128), 128)
                val sent = SyncClock.now()
                val cookie = NetworkTime.pack(SyncClock.base + sent)
                NetworkTime.write(request, 40, cookie)
                socket.send(DatagramPacket(request, request.size))
                socket.soTimeout = 650
                socket.receive(reply)
                val received = SyncClock.now()
                return ClockSample.parse(reply.data, reply.length, sent, received, cookie, SyncClock.base)
            } catch (e: Exception) {
                return null // timeout, no route, port closed: the next probe tries again
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
    }

    private class ControlServer(private val token: String) {
        @Volatile var ready = false; private set
        @Volatile var error: String? = null; private set
        @Volatile private var stopped = false
        @Volatile private var listener: ServerSocket? = null
        private val clients = AtomicInteger(0)

        fun start() {
            Thread({
                try {
                    val socket = ServerSocket()
                    listener = socket
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(HTTP_PORT))
                    if (stopped) { socket.close(); return@Thread }
                    ready = true
                    while (!stopped) accept(socket.accept())
                } catch (e: Exception) {
                    if (!stopped) {
                        Log.w(TAG, "HTTP control unavailable", e)
                        error = e.message ?: e.javaClass.simpleName
                    }
                } finally {
                    ready = false
                    try { listener?.close() } catch (_: Exception) {}
                }
            }, "SyncHttp").apply { isDaemon = true }.start()
        }

        fun stop() {
            stopped = true
            try { listener?.close() } catch (_: Exception) {}
        }

        private fun accept(client: Socket) {
            val address = client.inetAddress
            if (address !is Inet4Address || !isLocal(address.hostAddress ?: "") || clients.get() >= 32) {
                try { client.close() } catch (_: Exception) {}
                return
            }
            clients.incrementAndGet()
            Thread({
                try { serve(client) } catch (_: Exception) {
                } finally {
                    try { client.close() } catch (_: Exception) {}
                    clients.decrementAndGet()
                }
            }, "SyncHttpClient").apply { isDaemon = true }.start()
        }

        private fun serve(client: Socket) {
            val deadline = System.nanoTime() + 3_000_000_000L
            val input = client.getInputStream()
            val buffer = ByteArray(ControlRequest.MAX_BYTES)
            var length = 0
            var request: ControlRequest? = null
            while (request == null) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0 || length == buffer.size || stopped) return
                client.soTimeout = left.toInt().coerceAtLeast(1)
                val n = input.read(buffer, length, buffer.size - length)
                if (n < 0) return
                length += n
                request = ControlRequest.parse(buffer, length)
            }
            var body = "{}"
            val code = when {
                stopped || !MessageDigest.isEqual("Bearer $token".toByteArray(), request.authorization.toByteArray()) ->
                    "401 Unauthorized"
                request.line == "GET /v1/status HTTP/1.1" -> { body = status().toJson(); "200 OK" }
                request.line == ControlRequest.PUT_NTP ->
                    request.body?.let { changeSource(it) } ?: "400 Bad Request"
                request.line == "POST /v1/sync HTTP/1.1" ->
                    if (!enabled || source.isEmpty()) "409 Conflict"
                    else if (resync()) "202 Accepted" else "429 Too Many Requests"
                else -> "404 Not Found"
            }
            val payload = body.toByteArray()
            val head = "HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply { write(head.toByteArray() + payload); flush() }
        }
    }
}

/** A parsed HTTP control request. [body] is null when a PUT has no usable body. */
class ControlRequest(val line: String, val authorization: String, val body: ByteArray?) {
    companion object {
        const val MAX_BYTES = 4096
        const val PUT_NTP = "PUT /v1/ntp HTTP/1.1"

        /** Returns null while the request is still incomplete. */
        fun parse(data: ByteArray, length: Int): ControlRequest? {
            var end = -1
            for (i in 0..length - 4) {
                if (data[i] == 13.toByte() && data[i + 1] == 10.toByte() && data[i + 2] == 13.toByte() && data[i + 3] == 10.toByte()) {
                    end = i
                    break
                }
            }
            if (end < 0) return null
            val lines = String(data, 0, end, Charsets.ISO_8859_1).split("\r\n")
            fun header(name: String) = lines.drop(1).filter { it.startsWith("$name:", ignoreCase = true) }
                .map { it.substring(name.length + 1).trim() }
            val authorization = header("Authorization").firstOrNull() ?: ""
            if (lines[0] != PUT_NTP) return ControlRequest(lines[0], authorization, null)

            val start = end + 4
            val size = header("Content-Length").singleOrNull()?.toIntOrNull()
            if (size == null || size !in 1..512 || size > MAX_BYTES - start || header("Transfer-Encoding").isNotEmpty()) {
                return ControlRequest(lines[0], authorization, null)
            }
            if (length - start < size) return null
            val body = if (length - start == size) data.copyOfRange(start, start + size) else null
            return ControlRequest(lines[0], authorization, body)
        }
    }
}
