package com.gld.rtsp_camera

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.RejectedExecutionException
import kotlin.math.abs
import kotlin.math.max

/** Clock state shown in the app and returned by the HTTP control. */
class SyncStatus(
    val cameraID: String, val state: String, val server: String,
    val offsetMS: Double?, val rttMS: Double?, val estimateMS: Double?,
    val driftPPM: Double?, val ageSeconds: Double?, val samples: Int,
    val httpReady: Boolean, val error: String?, val rejectedBatches: Int = 0
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("cameraID", cameraID).put("state", state).put("server", server)
            .put("samples", samples).put("httpReady", httpReady).put("rejectedBatches", rejectedBatches)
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
 * Lets the PC set this phone's clock or NTP server over HTTP (port 9124). There is nothing to
 * configure on the phone. Protocol and behaviour match the iOS app, see ios/SYNC.md.
 */
object SyncService {
    private const val TAG = "SyncService"
    const val HTTP_PORT = 9124
    @Volatile internal var cameraControl: RemoteCameraControl? = null

    private lateinit var prefs: SharedPreferences
    var cameraID = ""; private set
    /** NTP server on the LAN; empty while the PC has not set one. */
    private var source = ""
    private var port = 123
    /** Set while the PC has set the time itself instead of an NTP server. */
    private var manual: ManualTime? = null

    private class ManualTime(val time: Double, val slept: Long)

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

    @Synchronized
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        cameraID = prefs.getString("camera_id", null)
            ?: ("CAM-" + UUID.randomUUID().toString().take(6).uppercase(java.util.Locale.ROOT))
                .also { prefs.edit().putString("camera_id", it).apply() }
        val saved = if (prefs.getBoolean("sync_enabled", false)) prefs.getString("sync_source", "") ?: "" else ""
        source = if (isLocal(saved)) saved else ""
        port = prefs.getInt("sync_port", 123).let { if (it in 1..65535) it else 123 }
        SyncClock.synced = source.isNotEmpty()
    }

    /** App in the foreground: follow the NTP server and accept requests from the PC. */
    @Synchronized
    fun resume() {
        if (running) return
        running = true
        startPoller()
        http = ControlServer().also { it.start() }
    }

    /** App in the background without a stream: no sockets, no polling. */
    @Synchronized
    fun pause() {
        running = false
        poller?.cancel(); poller = null
        http?.stop(); http = null
    }

    /** Sample now. False without a server, while sampling, or if it last started under 3 s ago. */
    @Synchronized
    private fun resync(): Boolean = poller?.request() ?: false

    @Synchronized
    fun status(): SyncStatus {
        val server = if (source.isEmpty()) "" else "$source:$port"
        val ready = http?.ready == true
        val error = http?.error
        val now = SyncClock.now()
        val set = manual
        if (set != null && abs(sleptMs() - set.slept) > 50) {
            // Slept since: the time that was set no longer holds, and nothing corrects it.
            manual = null
            SyncClock.synced = false
        } else if (set != null) {
            val offset = SyncClock.read { it.offset(now) }
            return SyncStatus(cameraID, "manual", server, offset * 1000, null, null, null, max(0.0, now - set.time), 0, ready, error)
        }
        if (source.isEmpty()) return SyncStatus(cameraID, "off", server, null, null, null, null, null, 0, ready, error)
        return SyncClock.read { fit ->
            val sample = fit.points.lastOrNull()
            if (sample == null) {
                SyncStatus(cameraID, "waiting", server, null, null, null, null, null, 0, ready, error, fit.rejectedBatches)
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
                    fit.drift * 1e6, age, fit.points.size, ready, error, fit.rejectedBatches)
            }
        }
    }

    private fun startPoller() {
        if (source.isEmpty()) return
        poller = Poller(source, port).also { it.start() }
    }

    /** Milliseconds spent asleep since boot. The media clock stands still meanwhile. */
    private fun sleptMs(): Long = SystemClock.elapsedRealtime() - System.nanoTime() / 1_000_000

    /** PUT /v1/ntp. Without a host, the PC that sent the request is the server. */
    @Synchronized
    private fun changeSource(body: ByteArray, caller: String): String {
        val config = NtpRequest.parse(body, caller) ?: return "400 Bad Request"
        if (!running) return "409 Conflict"
        if (!config.enabled) {
            if (source.isEmpty()) return "200 OK"
            poller?.cancel(); poller = null
            save("", port)
            SyncClock.synced = false
            SyncClock.reset()
            return "200 OK"
        }
        if (source == config.host && port == config.port) return "200 OK"
        val now = SyncClock.now()
        if (now - lastChange < 3) return "429 Too Many Requests"
        lastChange = now
        poller?.cancel()
        manual = null
        save(config.host, config.port)
        // Keeps the current offset and slews to the new server
        SyncClock.changeSource()
        SyncClock.synced = true
        startPoller()
        return "202 Accepted"
    }

    private fun save(host: String, newPort: Int) {
        source = host
        port = newPort
        prefs.edit().putBoolean("sync_enabled", host.isNotEmpty())
            .putString("sync_source", host).putInt("sync_port", newPort).apply()
    }

    /** PUT /v1/time. Refused while an NTP server is in charge, which would undo it. */
    @Synchronized
    private fun setTime(body: ByteArray, received: Double): String {
        val unix = parseTime(body) ?: return "400 Bad Request"
        if (source.isNotEmpty()) return "409 Conflict"
        SyncClock.set(unix, received)
        manual = ManualTime(received, sleptMs())
        SyncClock.synced = true
        return "200 OK"
    }

    /** Seconds since 1970 from {"unixMS": …}; null unless it is a plausible date (2020–2100). */
    fun parseTime(body: ByteArray): Double? = try {
        JSONObject(String(body, Charsets.UTF_8)).getDouble("unixMS")
            .takeIf { it in 1_577_836_800_000.0..4_102_444_800_000.0 }?.div(1000)
    } catch (e: Exception) {
        null
    }

    @Synchronized
    private fun submit(from: Poller, batch: List<ClockSample>): Boolean =
        poller === from && SyncClock.update(batch)

    /** Stagger probes across phones. Retry a rejected burst sooner only if the server replied. */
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
                var retry = false
                while (pause(if (retry) 3_000 else 10_000, untilRequested = true)) {
                    lock.lock()
                    try { requested = false; polling = true; lastStart = SyncClock.now() } finally { lock.unlock() }
                    val batch = ArrayList<ClockSample>(8)
                    for (i in 0 until (if (retry) 8 else 5)) {
                        if (i >= 5 && batch.isEmpty()) break
                        if (i > 0 && !pause(kotlin.random.Random.nextLong(100, 151), untilRequested = false)) return
                        probe()?.let { batch.add(it) }
                    }
                    retry = !submit(this, batch) && batch.isNotEmpty()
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

    private class ControlServer {
        @Volatile var ready = false; private set
        @Volatile var error: String? = null; private set
        @Volatile private var stopped = false
        @Volatile private var listener: ServerSocket? = null
        // Bound concurrent connections as before, but reuse workers during polling.
        private val workers = ThreadPoolExecutor(0, 32, 10L, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "SyncHttpClient").apply { isDaemon = true }
        }

        fun start() {
            Thread({
                while (!stopped) {
                    try {
                        ServerSocket().use { socket ->
                            listener = socket
                            socket.reuseAddress = true
                            socket.bind(InetSocketAddress(HTTP_PORT))
                            error = null
                            ready = true
                            while (!stopped) accept(socket.accept())
                        }
                    } catch (e: Exception) {
                        if (!stopped) {
                            Log.w(TAG, "HTTP control unavailable", e)
                            error = e.message ?: e.javaClass.simpleName
                        }
                    }
                    ready = false
                    if (!stopped) Thread.sleep(5000) // port in use: try again
                }
            }, "SyncHttp").apply { isDaemon = true }.start()
        }

        fun stop() {
            stopped = true
            workers.shutdown()
            try { listener?.close() } catch (_: Exception) {}
        }

        private fun accept(client: Socket) {
            val address = client.inetAddress
            if (address !is Inet4Address || !isLocal(address.hostAddress ?: "")) {
                try { client.close() } catch (_: Exception) {}
                return
            }
            try {
                workers.execute {
                    try { client.use { serve(it, address.hostAddress ?: "") } } catch (_: Exception) {}
                }
            } catch (_: RejectedExecutionException) {
                try { client.close() } catch (_: Exception) {}
            }
        }

        // Wait only on this socket's worker. Expired requests must not mutate a later session.
        private fun camera(command: CameraCommand, deadline: Long, grant: Long): CameraReply {
            val owner = cameraControl ?: return CameraReply.busy
            val until = minOf(deadline, System.nanoTime() + 1_000_000_000L)
            val task = FutureTask {
                if (stopped || owner !== cameraControl || grant != DirectorAccess.generation || System.nanoTime() >= until) CameraReply.busy
                else owner.handle(command)
            }
            Handler(Looper.getMainLooper()).post(task)
            return try {
                task.get(until - System.nanoTime(), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                task.cancel(false)
                CameraReply.busy
            }
        }

        private fun serve(client: Socket, caller: String) {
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
            val received = SyncClock.now()
            var body = "{}"
            val grant = DirectorAccess.generation
            val access = DirectorAccess.authorize(caller,request)
            val peer = access.caller
            val code = if (peer == null) "403 Forbidden" else when (request.line) {
                "GET /v1/probe HTTP/1.1" -> { body = JSONObject().put("tick", ConsoleClock.now()).toString(); "200 OK" }
                "GET /v1/status HTTP/1.1" -> { body = status().toJson(); "200 OK" }
                "GET /v1/capabilities HTTP/1.1", "GET /v1/camera HTTP/1.1", ControlRequest.PUT_CAMERA,
                "GET /v1/preview HTTP/1.1", "GET /v1/director HTTP/1.1", ControlRequest.PUT_DIRECTOR,
                "GET /v1/recording HTTP/1.1", ControlRequest.PUT_RECORDING,
                "GET /v1/stream HTTP/1.1", ControlRequest.PUT_STREAM -> {
                    val command = when (request.line) {
                        "GET /v1/preview HTTP/1.1" -> CameraCommand.Director(peer,view=true,low=request.validators.contains("low"))
                        "GET /v1/director HTTP/1.1" -> CameraCommand.Director(peer)
                        ControlRequest.PUT_DIRECTOR -> request.body?.let { CameraCommand.Director(peer,it) }
                        "GET /v1/recording HTTP/1.1" -> CameraCommand.Recording(caller = peer)
                        ControlRequest.PUT_RECORDING -> request.body?.let { CameraCommand.Recording.parse(it) }
                        ControlRequest.PUT_CAMERA -> request.body?.let { CameraCommand.parse(it) }
                        ControlRequest.PUT_STREAM -> request.body?.let { StreamUpdate.parse(it) }?.let { CameraCommand.Stream(it) }
                        "GET /v1/capabilities HTTP/1.1" -> CameraCommand.Capabilities
                        "GET /v1/stream HTTP/1.1" -> CameraCommand.Stream()
                        else -> CameraCommand.Snapshot
                    }
                    if (command == null) "400 Bad Request" else {
                        val reply = camera(command, deadline,grant)
                        reply.capabilities?.let {
                            client.getOutputStream().write(it.packet(request.validators))
                            return
                        }
                        body = reply.body
                        reply.code
                    }
                }
                ControlRequest.PUT_NTP -> request.body?.let { changeSource(it, caller) } ?: "400 Bad Request"
                ControlRequest.PUT_TIME -> request.body?.let { setTime(it, received) } ?: "400 Bad Request"
                "POST /v1/sync HTTP/1.1" ->
                    if (source.isEmpty()) "409 Conflict"
                    else if (resync()) "202 Accepted" else "429 Too Many Requests"
                else -> "404 Not Found"
            }
            if (request.line.startsWith("PUT ") && DirectorAccess.peer == caller) {
                Log.d(TAG, "Console ${request.line} -> $code")
            }
            val payload = body.toByteArray()
            val challenge = access.challenge?.let { "X-Console-Challenge: $it\r\n" }.orEmpty()
            val head = "HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\n" +
                challenge + "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply { write(head.toByteArray() + payload); flush() }
        }
    }
}

/** A parsed HTTP control request. [body] is null when a PUT has no usable body. */
internal class ControlRequest(val line: String, val body: ByteArray?, val validators: List<String> = emptyList(),
                              val proof: ConsoleProof = ConsoleProof()) {
    companion object {
        const val MAX_BYTES = 4096
        const val PUT_DIRECTOR = "PUT /v1/director HTTP/1.1"
        const val PUT_RECORDING = "PUT /v1/recording HTTP/1.1"
        const val PUT_STREAM = "PUT /v1/stream HTTP/1.1"
        const val PUT_CAMERA = "PUT /v1/camera HTTP/1.1"
        const val PUT_NTP = "PUT /v1/ntp HTTP/1.1"
        const val PUT_TIME = "PUT /v1/time HTTP/1.1"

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
            fun single(key: String) = header("X-Console-$key").singleOrNull().orEmpty()
            val proof = ConsoleProof(single("Key"),single("Challenge"),single("Nonce"),single("Signature"))
            val validators = when (lines[0]) {
                "GET /v1/capabilities HTTP/1.1" -> header("If-None-Match")
                "GET /v1/preview HTTP/1.1" -> header("X-Preview")
                else -> emptyList()
            }
            fun parsed(body: ByteArray? = null) = ControlRequest(lines[0],body,validators,proof)
            if (!lines[0].startsWith("PUT ")) return parsed()

            val start = end + 4
            val size = header("Content-Length").singleOrNull()?.toIntOrNull()
            if (size == null || size !in 1..512 || size > MAX_BYTES - start || header("Transfer-Encoding").isNotEmpty()) {
                return parsed()
            }
            if (length - start < size) return null
            val body = if (length - start == size) data.copyOfRange(start, start + size) else null
            return parsed(body)
        }
    }
}

/** Body of PUT /v1/ntp: {"enabled": true, "host": "…", "port": 123}, every field optional. */
class NtpRequest(val enabled: Boolean, val host: String, val port: Int) {
    companion object {
        /** Null if invalid. [caller] is the address the request came from. */
        fun parse(body: ByteArray, caller: String): NtpRequest? = try {
            val json = JSONObject(String(body, Charsets.UTF_8))
            val enabled = if (json.isNull("enabled")) true else json.getBoolean("enabled")
            val host = if (json.isNull("host")) caller else json.getString("host")
            val port = if (json.isNull("port")) 123 else json.getInt("port")
            if (enabled && (!SyncService.isLocal(host) || port !in 1..65535)) null else NtpRequest(enabled, host, port)
        } catch (e: Exception) {
            null
        }
    }
}
