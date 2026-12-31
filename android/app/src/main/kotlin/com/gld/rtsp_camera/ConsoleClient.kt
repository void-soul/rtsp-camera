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
    private val updates = Executors.newScheduledThreadPool(2)
    private val actions = Executors.newSingleThreadExecutor()
    @Volatile var calibration: Calibration? = null
    @Volatile var preview = 1
    @Volatile var paused = false
    @Volatile var last = JSONObject()
    @Volatile var online = false
    @Volatile var identity = ""
    @Volatile var closed = false
    @Volatile var stamp = 0.0
    @Volatile var fresh = 0.0
    @Volatile var nextStatus = 0.0
    var lastLog = 0.0

    // Slow status reads must not starve the viewfinder. Delay after each
    // response so each path has at most one request in flight, with no backlog.
    fun run(status: () -> Unit, viewfinder: () -> Unit) {
        updates.scheduleWithFixedDelay({
            if (!paused && !closed) status()
        }, 0, 100, TimeUnit.MILLISECONDS)
        updates.scheduleWithFixedDelay({
            if (!paused && !closed && online && preview != 0) viewfinder()
        }, 0, 67, TimeUnit.MILLISECONDS)
    }

    fun action(job: () -> Unit) {
        if (!closed) actions.execute { if (!closed) job() }
    }

    fun close() {
        closed = true
        updates.shutdownNow()
        actions.shutdownNow()
    }

    @Volatile private var challenge = ""

    fun request(route: String, payload: JSONObject? = null): JSONObject {
        val director = route == "director" && payload == null
        // Only the status query can be repeated, never a command such as start/stop.
        val body = payload?.toString()?.toByteArray()
        val initial = challenge
        return try {
            exchange(route,body,initial)
        } catch (e: IOException) {
            val fresh = challenge
            if (!director || e.message != "HTTP 403" || fresh.isEmpty() || fresh == initial) throw e
            exchange(route,null,fresh)
        }
    }

    private fun exchange(route: String, body: ByteArray?, token: String): JSONObject {
        check(!closed)
        val director = route == "director" && body == null
        val c = URL("http://"+ip+":9124/v1/"+route).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 650
            c.readTimeout = 1400
            c.useCaches = false
            c.requestMethod = if (body == null) "GET" else "PUT"
            if (preview == 1) c.setRequestProperty("X-Preview", "low")
            if (director) ConsoleIdentity.shared?.let { c.setRequestProperty("X-Console-Key",it.publicKey) }
            if (token.isNotEmpty()) {
                val identity = ConsoleIdentity.shared ?: throw IOException("Console key unavailable")
                val nonce = ConsoleIdentity.randomToken()
                val signature = identity.proof(token,nonce,c.requestMethod+" /v1/"+route,body)
                c.setRequestProperty("X-Console-Challenge",token)
                c.setRequestProperty("X-Console-Nonce",nonce)
                c.setRequestProperty("X-Console-Signature",signature)
            }
            if (body != null) {
                c.doOutput = true
                c.setFixedLengthStreamingMode(body.size)
                c.setRequestProperty("Content-Type","application/json")
                c.outputStream.use { it.write(body) }
            }
            val code = c.responseCode
            if (director && (code == 403 || code == 200)) {
                val fresh = c.getHeaderField("X-Console-Challenge")
                if (fresh != null && ConsoleIdentity.token.matches(fresh)) challenge = fresh
                else if (code == 200) challenge = ""
            }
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

    // Never retry the command itself. A 202 acknowledges the request, not the saved file.
    fun confirmStop(needsFile: Boolean): Boolean {
        val until = ConsoleClock.now() + 6500
        while (!closed && ConsoleClock.now() < until) {
            val state = try { request("recording") } catch (_: IOException) { null }
            if (state != null) {
                if (state.optString("cameraID") != identity || state.optString("error").isNotEmpty()) return false
                if (listOf("recording", "starting", "stopping").all { state.opt(it) == false }) {
                    return !needsFile || (state.optString("file").isNotBlank() &&
                        state.optLong("savedBytes") > 0 && state.optLong("durationMs") > 0)
                }
            }
            Thread.sleep(250)
        }
        return false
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

// The wire ID is opaque. Names can be absent on older peers or repeated on
// phones with two telephoto lenses. Keep IDs as the only selection keys.
internal data class ConsoleLens(val id: String, val kind: String, val name: String, val mm: Double) {
    companion object {
        fun labels(lenses: List<ConsoleLens>, chinese: Boolean): Map<String,String> {
            val names = lenses.map { lens ->
                val type = LensKind.entries.firstOrNull { it.name.equals(lens.kind, true) } ?: LensKind.OTHER
                lens.name.takeIf { it.isNotBlank() && it != lens.id } ?: if (chinese) type.nameZh else type.nameEn
            }
            val labels = linkedMapOf<String,String>()
            lenses.forEachIndexed { index, lens ->
                val name = names[index]
                val base = when {
                    names.count { it == name } == 1 -> name
                    lens.mm.isFinite() && lens.mm in 1.0..9999.0 -> "$name · ${Math.round(lens.mm)} mm"
                    else -> "$name · ${names.take(index+1).count { it == name }}"
                }
                var title = base
                var suffix = 2
                while (title in labels.values) title = "$base · ${suffix++}"
                labels[lens.id] = title
            }
            return labels
        }
    }
}
