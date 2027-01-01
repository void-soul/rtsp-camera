package com.gld.rtsp_camera

import android.hardware.camera2.CaptureRequest
import org.json.JSONArray
import org.json.JSONObject

/** Apply one control at a time, since switching lenses restores its own saved controls. */
internal sealed class CameraCommand {
    data class Director(val data: ByteArray? = null, val view: Boolean = false, val low: Boolean = false) : CameraCommand()
    object Capabilities : CameraCommand()
    object Preflight : CameraCommand()
    object Snapshot : CameraCommand()
    data class Recording(val enabled: Boolean? = null, val segment: MovieSegment? = null,
                         val takeID: String? = null, val matchName: String? = null) : CameraCommand() {
        companion object {
            private const val START = """"recording"\s*:\s*true"""
            private const val MATCH = """"matchName"\s*:\s*"(?:[^"\\\x00-\x1F]|\\(?:["\\/bfnrt]|u[0-9A-Fa-f]{4}))*+""""
            private val named = Regex("""\s*\{\s*(?:$START\s*,\s*$MATCH|$MATCH\s*,\s*$START)\s*\}\s*""")
            private val field = Regex("""\s*\{\s*"recording"\s*:\s*(true|false)\s*\}\s*""")
            private val stop = Regex("""\s*\{\s*(?:"recording"\s*:\s*false\s*,\s*"takeID"\s*:\s*"([A-Za-z0-9_-]{1,40})"|"takeID"\s*:\s*"([A-Za-z0-9_-]{1,40})"\s*,\s*"recording"\s*:\s*false)\s*\}\s*""")
            private val split = Regex("""\s*\{\s*"segment"\s*:\s*"([a-zA-Z0-9]+)"\s*\}\s*""")
            fun parse(data: ByteArray): Recording? {
                val text = data.toString(Charsets.UTF_8)
                stop.matchEntire(text)?.let { return Recording(false, takeID = it.groupValues[1] + it.groupValues[2]) }
                field.matchEntire(text)?.let { return Recording(it.groupValues[1].toBooleanStrict()) }
                if (named.matches(text)) {
                    val name = runCatching { JSONObject(text).getString("matchName") }.getOrNull()
                    return Recording(true, matchName = RecordingNames.parse(name) ?: return null)
                }
                val code = split.matchEntire(text)?.groupValues?.get(1) ?: return null
                return Recording(segment = MovieSegment.parse(code) ?: return null)
            }
        }
    }
    data class Stream(val update: StreamUpdate? = null) : CameraCommand()
    data class Lens(val id: String) : CameraCommand()
    data class Zoom(val ratio: Double) : CameraCommand()
    data class Focus(val position: Double?) : CameraCommand()
    data class WhiteBalance(val preset: String) : CameraCommand()
    data class Orientation(val mode: ShootingOrientation) : CameraCommand()
    data class Rotated180(val enabled: Boolean) : CameraCommand()

    fun inRange(minZoom: Float, maxZoom: Float) = when (this) {
        // Compare at CameraX precision. The JSON minimum 0.6 is below 0.6f.toDouble().
        is Zoom -> ratio.toFloat() in minZoom..maxZoom
        is Focus -> position == null || position in 0.0..1.0
        else -> true
    }

    companion object {
        // Android JSONObject accepts duplicate keys and non-JSON literals. Match the iOS wire format.
        private val singleField = Regex("""\s*\{\s*"[A-Za-z0-9]+"\s*:\s*(?:"(?:[^"\\\x00-\x1f]|\\.)*"|true|false|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?)\s*\}\s*""")

        fun parse(data: ByteArray): CameraCommand? {
            return try {
                val textBody = data.decodeToString(throwOnInvalidSequence = true)
                if (!singleField.matches(textBody)) return null
                val json = JSONObject(textBody)
                val key = json.keys().next()
                val value = json.get(key)
                val number = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
                val text = (value as? String)?.takeIf { it.isNotEmpty() }
                when (key) {
                    "lens" -> text?.let { Lens(it) }
                    "zoom" -> number?.let { Zoom(it) }
                    "focus" -> if (text == "auto") Focus(null) else number?.let { Focus(it) }
                    "whiteBalance" -> text?.let { WhiteBalance(it) }
                    "orientation" -> ShootingOrientation.parse(text)?.let { Orientation(it) }
                    "rotated180" -> (value as? Boolean)?.let { Rotated180(it) }
                    else -> null
                }
            } catch (_: Exception) { null }
        }
    }
}

internal data class CameraReply(
    val code: String, val body: String = "{}", val capabilities: CapabilityResponse? = null
) {
    companion object {
        val busy = CameraReply("409 Conflict")
        val unsupported = CameraReply("422 Unprocessable Entity")
        val accepted = CameraReply("202 Accepted")
    }
}

internal val whiteBalances = mapOf(
    "AUTO" to CaptureRequest.CONTROL_AWB_MODE_AUTO,
    "CLOUDY" to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
    "DAYLIGHT" to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
    "FLUORESCENT" to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
    "INCANDESCENT" to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
)

/** Called only from the main thread, just like the controls in UiController. */
internal class RemoteCameraControl(
    private val camera: CameraManager, private val ui: UiController, private val stream: StreamControl
) {
    fun handle(command: CameraCommand): CameraReply {
        if (command is CameraCommand.Director) return stream.director(command)
        if (command == CameraCommand.Preflight) return stream.preflight()
        if (command == CameraCommand.Capabilities) return stream.capabilities()
        if (command is CameraCommand.Recording) return stream.controlRecording(command)
        if (command is CameraCommand.Stream) return stream.handle(command.update)
        val caps = camera.getCameraCaps()
        val lens = camera.selectedLens
        val ready = lens != null && caps != null && stream.controlsReady
        val manual = caps?.supportsManualFocus == true && caps.maxDiopters > 0f
        if (command == CameraCommand.Snapshot) {
            val lenses = JSONArray()
            camera.lensOptions.forEach {
                val selectable = ready && camera.canSelect(it)
                val info = JSONObject().put("id", it.key).put("kind", it.kind.name.lowercase())
                    .put("name", it.kind.nameZh).put("nameEn", it.kind.nameEn)
                    .put("equivalentFocalLengthMm", if (it.kind == LensKind.AUTO) null else it.mm)
                    .put("selectable", selectable)
                if (selectable && lens?.kind == LensKind.AUTO && lens.logicalId == it.logicalId) {
                    info.put("switchZoom", it.logicalZoom)
                }
                lenses.put(info)
            }
            val state = JSONObject().put("cameraID", SyncService.cameraID).put("cameraName", stream.cameraName)
                .put("ready", ready).put("streaming", camera.isStreaming && camera.streamManager?.recording != true)
                .put("orientation", camera.orientation.mode.key).put("effectiveOrientation", camera.orientation.effective.key)
                .put("switching", camera.changingLens).put("lens", lens?.key ?: "").put("lenses", lenses)
            if (ready) {
                val physical = camera.activePhysical ?: lens.takeUnless { it.kind == LensKind.AUTO }
                state.put("physicalLens", physical?.key?.takeIf { stream.cameraOpen })
                    .put("zoom", camera.zoomRatio).put("minZoom", caps.minZoom).put("maxZoom", caps.maxZoom)
                    .put("manualFocusSupported", manual).put("autoFocusSupported", caps.supportsAutoFocus)
                    .put("focus", when {
                        manual && camera.isManualFocus -> 1f - camera.currentFocusDistance / caps.maxDiopters
                        caps.supportsAutoFocus -> "auto"
                        else -> null
                    })
                    .put("whiteBalance", whiteBalances.entries.firstOrNull { it.value == camera.currentWbMode }?.key)
                    .put("whiteBalances", JSONArray(whiteBalances.filterValues { it in caps.supportedWb }.keys))
            }
            return CameraReply("200 OK", state.toString())
        }

        if (!ready) return CameraReply.busy
        if (!command.inRange(caps.minZoom, caps.maxZoom)) return CameraReply.unsupported
        when (command) {
            CameraCommand.Preflight, CameraCommand.Capabilities, CameraCommand.Snapshot, is CameraCommand.Stream, is CameraCommand.Recording, is CameraCommand.Director -> return CameraReply.busy
            is CameraCommand.Lens -> {
                val target = camera.lensOptions.firstOrNull { it.key == command.id }
                    ?: return CameraReply.unsupported
                if (!camera.canSelect(target)) return CameraReply.unsupported
                camera.selectLens(target)
            }
            is CameraCommand.Zoom -> {
                camera.dialZoom(command.ratio.toFloat())
            }
            is CameraCommand.Focus -> {
                val position = command.position
                if (position == null) {
                    if (!caps.supportsAutoFocus) return CameraReply.unsupported
                    camera.setFocus(null)
                } else {
                    if (!manual) return CameraReply.unsupported
                    camera.setFocus(((1.0 - position) * caps.maxDiopters).toFloat())
                }
            }
            is CameraCommand.WhiteBalance -> {
                val mode = whiteBalances[command.preset] ?: return CameraReply.unsupported
                if (mode !in caps.supportedWb) return CameraReply.unsupported
                camera.setWhiteBalance(mode)
                camera.applyCamera2Options()
            }
            is CameraCommand.Orientation -> {
                if (!ui.selectOrientation(command.mode)) return CameraReply.busy
                return CameraReply.accepted
            }
            is CameraCommand.Rotated180 -> return CameraReply.unsupported
        }
        // HTTP updates are discrete, unlike continuous dial gestures.
        camera.flushControls()
        ui.deactivateDial()
        ui.updateCameraControls()
        ui.updateLensLabel()
        return CameraReply.accepted
    }
}
