package com.gld.rtsp_camera

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

internal data class Calibration(val offset: Double, val uncertainty: Double, val measured: Double)
internal data class ClockProbe(val before: Double, val camera: Double, val after: Double)

internal object ConsoleClock {
    fun now() = System.nanoTime() / 1e6
    fun estimate(probes: List<ClockProbe>): Calibration {
        val best = probes.filter { it.after - it.before in 0.0..100.0 && it.camera.isFinite() }
            .sortedBy { it.after - it.before }.take(5)
        require(best.size >= 3) { "RTT > 100 ms" }
        val offsets = best.map { (it.after + it.before) / 2 - it.camera }.sorted()
        val offset = offsets[offsets.size / 2]
        val jitter = offsets.map { abs(it - offset) }.sorted()[offsets.size / 2]
        val error = (best[best.size / 2].after - best[best.size / 2].before) / 2 + jitter
        require(error <= 50) { "Clock jitter" }
        return Calibration(offset, error, now())
    }
}

internal class ConsoleClient(val ip: String) {
    init { require(SyncService.isLocal(ip)) }
    private val updates = Executors.newSingleThreadScheduledExecutor()
    private val actions = Executors.newSingleThreadExecutor()
    @Volatile var calibration: Calibration? = null
    @Volatile var preview = 1
    @Volatile var paused = false
    @Volatile var last = JSONObject()
    @Volatile var online = false
    @Volatile var identity = ""
    @Volatile var closed = false
    var stamp = 0.0
    var fresh = 0.0
    @Volatile var nextStatus = 0.0
    var lastLog = 0.0

    fun run(loop: () -> Unit) = updates.scheduleWithFixedDelay({
        if (!paused && !closed) loop()
    }, 0, 67, TimeUnit.MILLISECONDS)

    fun action(job: () -> Unit) {
        if (!closed) actions.execute { if (!closed) job() }
    }

    fun close() {
        closed = true
        updates.shutdownNow()
        actions.shutdownNow()
    }

    fun request(route: String, payload: JSONObject? = null): JSONObject {
        check(!closed)
        val c = URL("http://" + ip + ":9124/v1/" + route).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 650
            c.readTimeout = 1400
            c.useCaches = false
            if (preview == 1) c.setRequestProperty("X-Preview", "low")
            if (payload != null) {
                val data = payload.toString().toByteArray()
                c.requestMethod = "PUT"
                c.doOutput = true
                c.setFixedLengthStreamingMode(data.size)
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(data) }
            }
            val code = c.responseCode
            if (code !in 200..202) throw IOException("HTTP " + code)
            require(c.contentLength in 2..524288)
            val bytes = ByteArray(c.contentLength)
            java.io.DataInputStream(c.inputStream).use { it.readFully(bytes) }
            return JSONObject(String(bytes, Charsets.UTF_8))
        } finally { c.disconnect() }
    }

    fun verify(): JSONObject {
        val state = request("director")
        val id = state.getString("cameraID")
        require(identity.isEmpty() || identity == id) { "Camera ID changed" }
        identity = id
        return state
    }

    fun calibrate(): Calibration {
        verify()
        val samples = List(9) {
            val before = ConsoleClock.now()
            val remote = request("probe").getDouble("tick")
            ClockProbe(before, remote, ConsoleClock.now())
        }
        return ConsoleClock.estimate(samples).also { calibration = it }
    }
}
