package com.gld.rtsp_camera

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraState
import androidx.lifecycle.Lifecycle
import org.json.JSONArray
import org.json.JSONObject

/** A lifecycle operation is separate from a validated batch of settings. */
internal data class StreamUpdate(
    val streaming: Boolean? = null, val resolution: String? = null, val fps: Int? = null,
    val bitrate: Int? = null, val gop: Int? = null, val adaptiveBitrate: Boolean? = null
) {
    val manual get() = bitrate != null || gop != null || adaptiveBitrate != null

    fun valid() = (fps == null || fps > 0) && (bitrate == null || bitrate in 1..60) &&
        (gop == null || gop in 1..120)

    companion object {
        // Restrict the wire format to a flat object. JSONObject alone silently accepts
        // duplicate keys, trailing commas and numeric strings.
        private val field = Regex("""[ \t\r\n]*"([A-Za-z]+)"[ \t\r\n]*:[ \t\r\n]*(true|false|-?(?:0|[1-9][0-9]*)|"[0-9]+x[0-9]+")[ \t\r\n]*""")
        fun parse(data: ByteArray): StreamUpdate? {
            val body = runCatching { data.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                ?.trim(' ', '\t', '\r', '\n') ?: return null
            if (!body.startsWith('{') || !body.endsWith('}')) return null
            val seen = mutableSetOf<String>()
            var patch = StreamUpdate()
            for (part in body.substring(1, body.length - 1).split(',')) {
                val (key, value) = field.matchEntire(part)?.destructured ?: return null
                if (!seen.add(key)) return null
                patch = when (key) {
                    "streaming" -> patch.copy(streaming = value.toBooleanStrictOrNull() ?: return null)
                    "resolution" -> if (value.startsWith('"')) patch.copy(resolution = value.trim('"')) else return null
                    "fps" -> patch.copy(fps = value.toIntOrNull() ?: return null)
                    "bitrate" -> patch.copy(bitrate = value.toIntOrNull() ?: return null)
                    "gop" -> patch.copy(gop = value.toIntOrNull() ?: return null)
                    "adaptiveBitrate" -> patch.copy(adaptiveBitrate = value.toBooleanStrictOrNull() ?: return null)
                    else -> return null
                }
            }
            return patch.takeIf { it.streaming == null || seen.size == 1 }
        }
    }
}

internal class StreamControl(
    private val activity: MainActivity, private val s: SettingsManager, private val camera: CameraManager,
    private val stream: StreamManager, private val ui: UiController
) {
    private val sizes = activity.resources.getStringArray(R.array.resolution_values).toList()
    private val foreground get() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
        activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private val ready get() = foreground && camera.getCameraCaps() != null &&
        !camera.changingLens && !stream.isStarting()

    // With local preview off and no viewer, the camera is intentionally unbound.
    // Accept saved controls now. onBound applies them to the next camera session.
    val controlsReady: Boolean get() = ready && (cameraOpen ||
        (!s.previewEnabled && !camera.encoderInputEnabled && camera.getCamera() == null))
    val cameraOpen: Boolean get() =
        camera.getCamera()?.cameraInfo?.cameraState?.value?.type == CameraState.Type.OPEN

    fun capabilities(): CameraReply {
        val catalog = camera.catalog ?: return CameraReply.busy
        val lens = camera.selectedLens ?: return CameraReply.busy
        val active = stream.isStreaming()
        val codec = if (active) {
            if (stream.getActiveCodecName() == "H.265") "h265" else "h264"
        } else s.videoCodec
        val size = if (active && camera.actualVideoWidth > 0)
            "${camera.actualVideoWidth}x${camera.actualVideoHeight}" else s.resolution
        return catalog.reply(CapabilityState(lens.key, controlsReady, active, size, s.fps, codec, s.hdr,
            !active && s.autoProfile))
    }

    fun handle(patch: StreamUpdate?): CameraReply {
        val active = stream.isStreaming()
        if (patch == null) {
            val formats = JSONArray()
            if (camera.getCameraCaps() != null) for (size in sizes) {
                val rates = camera.rates(size)
                if (rates.isNotEmpty()) formats.put(JSONObject().put("resolution", size).put("fps", JSONArray(rates)))
            }
            val snapshot = JSONObject().put("cameraID", SyncService.cameraID)
                .put("ready", ready).put("streaming", active && !stream.isStarting())
                .put("starting", stream.isStarting()).put("stopping", false)
                .put("resolution", s.resolution).put("fps", s.fps).put("bitrate", s.bitrate)
                .put("gop", s.gop).put("adaptiveBitrate", s.adaptiveBitrate)
                .put("mode", s.streamMode.name.lowercase()).put("formats", formats)
            return CameraReply("200 OK", snapshot.toString())
        }
        val ok = CameraReply("200 OK")
        if (patch.streaming == false) {
            if (!active) return ok
            stream.stopAll()
            return CameraReply.accepted
        }
        if (patch.streaming == true && active) return if (stream.isStarting()) CameraReply.accepted else ok
        if (!ready) return CameraReply.busy
        if (patch.streaming == true) {
            if (s.audioEnabled && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return CameraReply.busy
            stream.startAll()
            return if (stream.isStreaming()) CameraReply.accepted else CameraReply.busy
        }

        val size = patch.resolution ?: s.resolution
        val fps = patch.fps ?: s.fps
        val sizeChanged = size != s.resolution
        val fpsChanged = fps != s.fps
        if (active && sizeChanged) return CameraReply.busy
        if (!patch.valid() || size !in sizes || fps !in camera.rates(size, allowAlternate = !patch.manual))
            return CameraReply.unsupported
        val resetRate = patch.bitrate?.let { it != s.bitrate } == true ||
            patch.adaptiveBitrate?.let { it != s.adaptiveBitrate } == true
        val gopChanged = patch.gop?.let { it != s.gop } == true
        val leaveProfile = patch.manual && s.autoProfile
        if (!sizeChanged && !fpsChanged && !resetRate && !gopChanged && !leaveProfile) return ok
        camera.flushControls()
        if (leaveProfile) s.streamMode = StreamMode.MANUAL
        if (sizeChanged) s.resolution = size
        if (fpsChanged) s.fps = fps
        patch.bitrate?.let { s.bitrate = it }
        patch.gop?.let { s.gop = it }
        patch.adaptiveBitrate?.let { s.adaptiveBitrate = it }
        ui.deactivateDial()
        if (active && fpsChanged) ui.applyAutoProfile()
        if (resetRate) stream.updateBitrate()
        if (fpsChanged) stream.setFramerate(fps) else if (gopChanged) stream.updateGop()
        if (sizeChanged) camera.bindCameraUseCases()
        else if (fpsChanged || leaveProfile) camera.applyCamera2Options()
        ui.refreshSettingsUI()
        return CameraReply.accepted
    }
}
