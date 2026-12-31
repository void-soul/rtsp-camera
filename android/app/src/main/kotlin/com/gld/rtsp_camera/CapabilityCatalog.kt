package com.gld.rtsp_camera

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Only metadata from normal capture sessions. Never open a camera or an encoder to answer HTTP. */
internal fun JSONObject.putBitrates(maximum: Int): JSONObject {
    val rtsp = minOf(60, maximum)
    return put("maxBitrate", rtsp).put("bitrateOptions", JSONArray(RecordingRate.options(rtsp)))
        .put("maxRecordingBitrate", maximum)
        .put("recordingBitrateOptions", JSONArray(RecordingRate.options(maximum)))
}

internal class FormatRates(
    val size: String, val capture: List<Int>, val avc: List<Int>, val hevc: List<Int>, val hlg: List<Int>,
    limit: (fps: Int, hevc: Boolean, hdr: Boolean) -> Int
) {
    // Built on the discovery worker. Unsupported combinations have no entry.
    private val limits = JSONObject()
        .put("h264", JSONObject(avc.associate { it.toString() to limit(it, false, false) }))
        .put("h265", JSONObject(hevc.associate { it.toString() to limit(it, true, false) }))
        .put("hlg10", JSONObject(hlg.associate { it.toString() to limit(it, true, true) }))

    val fps = capture.filter { it in avc || it in hevc || it in hlg }

    fun available(codec: String, hdr: Boolean, alternate: Boolean) = when {
        hdr -> if (codec == "h265" || alternate) hlg else emptyList()
        alternate -> capture.filter { it in avc || it in hevc }
        codec == "h265" -> hevc
        else -> avc
    }

    fun json(state: CapabilityState) = JSONObject().put("resolution", size)
        .put("recordingBitrateLimits", if (state.hlgAllowed) limits else JSONObject()
            .put("h264",limits.get("h264")).put("h265",limits.get("h265")).put("hlg10",JSONObject()))
        .put("captureFps", JSONArray(capture)).put("fps", JSONArray(if (state.hlgAllowed) fps else capture.filter { it in avc || it in hevc }))
        .put("h264Fps", JSONArray(avc)).put("h265Fps", JSONArray(hevc)).put("hlg10Fps", JSONArray(if (state.hlgAllowed) hlg else emptyList()))
        .put("availableFps", JSONArray(if (state.hdr && !state.hlgAllowed) emptyList() else available(state.codec, state.hdr, state.alternate)))
}

internal data class CapabilityState(
    val lens: String, val ready: Boolean, val streaming: Boolean, val size: String,
    val fps: Int, val codec: String, val hdr: Boolean, val alternate: Boolean, val recording: Boolean,
    val maxRecordingBitrate: Int, val portrait: Boolean = false, val hlgAllowed: Boolean = !portrait
)

internal class CapabilityCatalog(context: Context, lenses: List<CameraLens>, sizes: List<String>) {
    private val root = JSONObject().put("cameraID", SyncService.cameraID)
        .put("platform", "android").put("deviceName", Build.MODEL).put("model", Build.DEVICE)
        .put("osVersion", Build.VERSION.RELEASE)
        .put("appVersion", context.packageManager.getPackageInfo(context.packageName, 0).versionName)
    private class Entry(val id: String, val info: JSONObject, val landscape: List<FormatRates>, val portrait: List<FormatRates>) {
        fun formats(vertical: Boolean) = if (vertical) portrait else landscape
    }

    // Built once on a worker after CameraX discovery, using the same encoder selection as the stream.
    private val entries = lenses.map { lens ->
        val c = lens.caps
        fun formats(portrait: Boolean) = sizes.mapNotNull { size ->
            // The UI has a fallback when Camera2 returns no size map. Do not
            // advertise those guesses as discovered capabilities.
            if (size !in c.durations) return@mapNotNull null
            val rates = c.rates(size)
            val raster = if (portrait) transposeSize(size) else size
            val width = raster.substringBefore('x').toInt()
            val height = raster.substringAfter('x').toInt()
            if (rates.isEmpty()) null else FormatRates(size, rates,
                rates.filter { c.encoderSupports(raster, it, false) },
                rates.filter { c.encoderSupports(raster, it, true) },
                rates.filter { !portrait && c.encoderSupports(raster, it, true, true) }) { fps, hevc, hdr ->
                EncoderTuning.maxRecordingBitrate(width, height, fps, hevc, hdr)
            }
        }
        val info = JSONObject().put("id", lens.key).put("kind", lens.kind.name.lowercase())
            .put("name", lens.kind.nameZh).put("nameEn", lens.kind.nameEn).put("position", lens.position)
            .put("minZoom", c.minZoom).put("maxZoom", c.maxZoom)
            .put("switchZoom", lens.logicalZoom).put("focalLengthMm", lens.focalMm)
            .put("equivalentFocalLengthMm", lens.mm.takeUnless { lens.kind == LensKind.AUTO })
            .put("manualFocus", c.supportsManualFocus && c.maxDiopters > 0f)
            .put("autoFocus", c.supportsAutoFocus).put("torch", c.hasFlash)
            .put("whiteBalances", JSONArray(whiteBalances.filterValues { it in c.supportedWb }.keys.sorted()))
            .put("stabilization", c.ois || c.eis)
            .put("ois", c.ois).put("eis", c.eis).put("lowLightBoost", c.boost)
            .put("manualExposure", c.iso != null || c.priority)
        if (lens.mm != null && lens.kind != LensKind.AUTO) {
            info.put("focalLengthEstimated", true)
            if (lens.physicalId != null) {
                val wide = lenses.firstOrNull { it.logicalId == lens.logicalId && it.kind == LensKind.WIDE }?.mm
                if (wide != null && wide > 0) info.put("opticalZoom", lens.mm / wide)
            }
        }
        lens.evStep?.let {
            info.put("minEV", c.minEv * it).put("maxEV", c.maxEv * it).put("evStep", it)
        }
        c.iso?.let { info.put("minISO", it.first).put("maxISO", it.last) }
        if (c.minNs > 0 && c.maxNs >= c.minNs)
            info.put("minExposureNs", c.minNs).put("maxExposureNs", c.maxNs)
        Entry(lens.key, info, formats(false), formats(true))
    }

    fun format(lens: String, size: String, portrait: Boolean = false): FormatRates? =
        entries.firstOrNull { it.id == lens }?.formats(portrait)?.firstOrNull { it.size == size }

    // After publication only the UI thread accesses this one-entry cache.
    private var cached: Pair<CapabilityState, CameraReply>? = null

    fun reply(state: CapabilityState): CameraReply {
        cached?.let { if (it.first == state) return it.second }
        val list = JSONArray()
        for (entry in entries) {
            val formats = entry.formats(state.portrait)
            val matches = (!state.hdr || state.hlgAllowed) && formats.any { it.size == state.size &&
                state.fps in it.available(state.codec, state.hdr, false) }
            entry.info.put("hdr", state.hlgAllowed && formats.any { it.hlg.isNotEmpty() })
                .put("selectable", state.ready && (!state.streaming || entry.id == state.lens || matches))
                .put("formats", JSONArray(formats.map { it.json(state) }))
            list.put(entry.info)
        }
        val body = root.putBitrates(state.maxRecordingBitrate).put("ready", state.ready).put("streaming", state.streaming && !state.recording).put("recording", state.recording)
            .put("lens", state.lens).put("resolution", state.size).put("fps", state.fps)
            .put("codec", state.codec).put("hdr", state.hdr).put("lenses", list)
        return CameraReply("200 OK", capabilities = CapabilityResponse(body.toString(), state.streaming)).also { cached = state to it }
    }
}

/** Serialize once per snapshot. Build the wire bytes on the HTTP worker, never the capture thread. */
internal class CapabilityResponse(private val json: String, private val streaming: Boolean) {
    val tag = "\"" + java.util.UUID.randomUUID() + "\""
    private val headers = "ETag: $tag\r\nCache-Control: private, no-cache\r\nConnection: close\r\n\r\n"
    private val unchanged = "HTTP/1.1 304 Not Modified\r\n$headers".toByteArray()
    private val full by lazy {
        val data = json.toByteArray()
        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\n$headers").toByteArray() + data
    }

    // Only repeated full downloads compete for significant uplink. Allow three
    // simultaneous controllers, then refill at ten snapshots per second.
    private val limited = ("HTTP/1.1 429 Too Many Requests\r\nRetry-After: 1\r\nCache-Control: no-store\r\n" +
        "Connection: close\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}").toByteArray()
    private var next: Long? = null

    @Synchronized private fun allowed(now: Long): Boolean {
        val debt = maxOf(0L, (next ?: now) - now)
        if (debt > 200_000_000L) return false
        next = now + debt + 100_000_000L
        return true
    }

    fun packet(validators: List<String>, now: Long = System.nanoTime()): ByteArray {
        for (header in validators) for (item in header.split(',')) {
            val value = item.trim()
            if (value == "*" || value.removePrefix("W/") == tag) return unchanged
        }
        return if (!streaming || allowed(now)) full else limited
    }
}
