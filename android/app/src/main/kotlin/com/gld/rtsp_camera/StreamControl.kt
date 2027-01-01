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
    val bitrate: Int? = null, val gop: Int? = null, val adaptiveBitrate: Boolean? = null,
    val recordingBitrate: Int? = null, val previewEnabled: Boolean? = null, val mode: StreamMode? = null
) {
    val manual get() = bitrate != null || gop != null || adaptiveBitrate != null

    fun valid() = (fps == null || fps > 0) && (bitrate == null || bitrate in 1..60) &&
        (gop == null || gop in 1..120) && (recordingBitrate == null || recordingBitrate in 1..200)

    companion object {
        // Restrict the wire format to a flat object. JSONObject alone silently accepts
        // duplicate keys, trailing commas and numeric strings.
        private val field = Regex("""[ \t\r\n]*"([A-Za-z]+)"[ \t\r\n]*:[ \t\r\n]*(true|false|-?(?:0|[1-9][0-9]*)|"([0-9]+x[0-9]+)"|"([a-z]+)")[ \t\r\n]*""")
        fun parse(data: ByteArray): StreamUpdate? {
            val body = runCatching { data.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
                ?.trim(' ', '\t', '\r', '\n') ?: return null
            if (!body.startsWith('{') || !body.endsWith('}')) return null
            val seen = mutableSetOf<String>()
            var patch = StreamUpdate()
            for (part in body.substring(1, body.length - 1).split(',')) {
                val (key, value, resolution, mode) = field.matchEntire(part)?.destructured ?: return null
                if (!seen.add(key)) return null
                patch = when (key) {
                    "previewEnabled" -> patch.copy(previewEnabled = value.toBooleanStrictOrNull() ?: return null)
                    "streaming" -> patch.copy(streaming = value.toBooleanStrictOrNull() ?: return null)
                    "mode" -> patch.copy(mode = StreamMode.entries.firstOrNull { it.name.lowercase() == mode } ?: return null)
                    "resolution" -> if (resolution.isNotEmpty()) patch.copy(resolution = resolution) else return null
                    "fps" -> patch.copy(fps = value.toIntOrNull() ?: return null)
                    "bitrate" -> patch.copy(bitrate = value.toIntOrNull() ?: return null)
                    "recordingBitrate" -> patch.copy(recordingBitrate = value.toIntOrNull() ?: return null)
                    "gop" -> patch.copy(gop = value.toIntOrNull() ?: return null)
                    "adaptiveBitrate" -> patch.copy(adaptiveBitrate = value.toBooleanStrictOrNull() ?: return null)
                    else -> return null
                }
            }
            return patch.takeIf { (it.streaming == null && it.previewEnabled == null && it.mode == null) || seen.size == 1 }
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
        !camera.changingLens && !stream.isStarting() && !stream.finishingMovie

    val cameraName get() = s.cameraName

    // With local preview off and no viewer, the camera is intentionally unbound.
    // Accept saved controls now. onBound applies them to the next camera session.
    val controlsReady: Boolean get() = ready && (cameraOpen ||
        (!s.previewEnabled && !camera.encoderInputEnabled && camera.getCamera() == null))
    val cameraOpen: Boolean get() =
        camera.getCamera()?.cameraInfo?.cameraState?.value?.type == CameraState.Type.OPEN

    private fun validFormat() = s.fps in camera.rates()
    private fun microphoneOK() = !s.audioEnabled ||
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun canRecord() = ready && !stream.isStreaming() && microphoneOK() && validFormat() &&
        stream.thermalStatus() < 4 && ui.folderAvailable != false && ui.recordingSpace()?.free != 0L

    fun preflight(): CameraReply {
        val errors = JSONArray()
        val warnings = JSONArray()
        val battery = activity.getSystemService(android.os.BatteryManager::class.java)
        val level = battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val heat = when (stream.thermalStatus()) { in 4..6 -> 3; 3 -> 2; 1,2 -> 1; else -> 0 }
        val clock = SyncService.status()
        val space = ui.recordingSpace()
        val file = s.recordToDisk
        val diag = stream.streamDiagnostics()
        if (!foreground || camera.getCameraCaps() == null || !controlsReady) errors.put("camera")
        if (stream.isStreaming() || stream.finishingMovie || camera.changingLens) errors.put("busy")
        if (!validFormat()) errors.put("format")
        if (!microphoneOK()) errors.put("microphone")
        if (file && (ui.folderAvailable == false || space?.free == 0L)) errors.put("storage")
        if (!file && s.bindAddress.isNotEmpty() && Utils.addresses().none { it.second == s.bindAddress }) errors.put("network")
        if (heat >= 3) errors.put("overheat") else if (heat >= 2) warnings.put("hot")
        if (level in 0..15) warnings.put("lowBattery")
        if (file && (space == null || ui.folderAvailable == null)) warnings.put("storageUnknown")
        if (file && space != null && space.free in 1L..2_000_000_000L) warnings.put("lowStorage")
        if (clock.state !in listOf("manual","locked","fair")) warnings.put("clock")
        for (key in listOf("main","preview")) {
            if (diag.optJSONObject(key)?.optBoolean("playing") == true) warnings.put(key+"Busy")
        }
        val rate = stream.writeMbps?.takeIf { it > 0 } ?: s.recordingBitrate.toDouble()
        val state = JSONObject().put("cameraID",SyncService.cameraID).put("output",if (file) "file" else "rtsp")
            .put("ready",errors.length() == 0).put("errors", errors).put("warnings",warnings)
            .put("battery",level).put("charging",battery.isCharging).put("heat",heat)
            .put("clockState",clock.state).put("estimateMS",clock.estimateMS).put("freeBytes",space?.free)
            .put("remainingSeconds",space?.let { (it.free / 125000.0 / maxOf(0.1,rate)).toLong() })
            .put("writeMbps",stream.writeMbps).put("audioPeakDb",stream.audioPeakDbfs)
        return CameraReply("200 OK",state.toString())
    }

    fun director(command: CameraCommand.Director): CameraReply {
        if (!foreground) return CameraReply.busy
        if (command.view) return camera.finder.read(command.low).also { camera.refreshFinder() }
        val caps = camera.getCameraCaps() ?: return CameraReply.busy
        val shutter = s.shutter
        val autoExposure = caps.autoExposure(shutter, s.manualIso && !s.autoProfile)
        val payload = command.data
        if (payload == null) {
            val battery = activity.getSystemService(android.os.BatteryManager::class.java)
            val adjustable = controlsReady
            val heat = when (stream.thermalStatus()) { in 4..6 -> 3; 3 -> 2; 1,2 -> 1; else -> 0 }
            camera.finder.hot = heat >= 2
            val data = stream.takeStats.snapshot().put("cameraID",SyncService.cameraID).put("heat",heat)
                .put("cameraName", s.cameraName).put("matchName", stream.matchName.orEmpty())
                .put("battery",battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY))
                .put("charging",battery.isCharging).put("actualFps",stream.getPushFps()).put("mbps",stream.getSentMbps())
                .put("filter",camera.currentEffectMode).put("filters",JSONArray(caps.supportedEffects))
                .put("shutter",shutter).put("iso",camera.currentIso).put("ev",camera.exposureIndex)
                .put("shutterDenominator", shutter).put("shutterOptions", JSONArray(caps.shutterOptions(s.fps)))
                .put("minEV", caps.minEv).put("maxEV", caps.maxEv).put("evStep", camera.selectedLens?.evStep)
                .put("evAdjustable", adjustable && autoExposure && caps.minEv < caps.maxEv)
                .put("isoAdjustable", adjustable && shutter != 0 && caps.iso != null && !s.sportsAutoIso)
                .put("stabilizationSupported",caps.ois || caps.eis).put("stabilization",s.stabilization).put("hdr",s.hdr)
            if (s.sportsAutoIso) camera.measuredExposureNs?.let { data.put("exposureTimeNs", it) }
            caps.iso?.let { data.put("minISO", it.first).put("maxISO", it.last) }
            activity.batteryTempC?.let { data.put("batteryTempC", it) }
            return CameraReply("200 OK",data.toString())
        }
        val values = runCatching { JSONObject(String(payload,Charsets.UTF_8)) }.getOrNull()
            ?: return CameraReply("400 Bad Request")
        if (values.has("startAt")) {
            val plan = TakePlan.parse(values) ?: return CameraReply.unsupported
            if (plan.id == stream.takeStats.plan?.id)
                return if (stream.recording && plan.matchName == stream.matchName) CameraReply.accepted else CameraReply.busy
            if (!s.recordToDisk || !canRecord()) return CameraReply.busy
            stream.startScheduled(plan)
            return if (stream.recording) CameraReply.accepted else CameraReply.busy
        }
        if (!controlsReady) return CameraReply.busy
        if (values.length()!=1) return CameraReply("400 Bad Request")
        val key = values.keys().next()
        val v = values.opt(key)
        val n = v as? Int
        when(key) {
            "shutter" -> {
                if (n==null || (n!=0 && !caps.shutterAllowed(n,s.fps))) return CameraReply.unsupported
                s.streamMode = StreamMode.MANUAL
                s.shutter = n
                s.manualIso = false
            }
            "iso" -> {
                if (s.sportsAutoIso || n==null || shutter==0 || caps.iso==null || n !in caps.iso) return CameraReply.unsupported
                s.streamMode = StreamMode.MANUAL
                s.shutter = shutter
                s.sensorIso = n
                s.manualIso = true
            }
            "ev" -> {
                val value = (v as? Number)?.toDouble() ?: return CameraReply.unsupported
                if (value!=value.toInt().toDouble() || value.toInt() !in caps.minEv..caps.maxEv || !autoExposure)
                    return CameraReply.unsupported
                camera.dialExposure(value.toInt())
            }
            "filter" -> {
                if (n==null || n !in caps.supportedEffects) return CameraReply.unsupported
                camera.setFilter(n)
            }
            "stabilization" -> {
                if (v !is Boolean || (v && !caps.ois && !caps.eis)) return CameraReply.unsupported
                s.streamMode = StreamMode.MANUAL
                s.stabilization = v
            }
            "hdr" -> {
                if (stream.isStreaming()) return CameraReply.busy
                if (v !is Boolean || (v && (camera.orientation.rotation != android.view.Surface.ROTATION_90 ||
                        !caps.encoderSupports(s.resolution,s.fps,true,true,true)))) return CameraReply.unsupported
                if (v) s.videoCodec = "h265"
                s.hdr = v
                camera.bindCameraUseCases()
            }
            else -> return CameraReply.unsupported
        }
        camera.flushControls()
        camera.applyCamera2Options()
        ui.refreshSettingsUI()
        return CameraReply.accepted
    }

    fun controlRecording(command: CameraCommand.Recording): CameraReply {
        if (!foreground && (command.segment != null || command.enabled != null)) return CameraReply.busy
        command.segment?.let {
            if (stream.isStreaming() || stream.finishingMovie) return CameraReply.busy
            s.movieSegment = it
            return CameraReply("200 OK")
        }
        val enabled = command.enabled
        if (command.takeID != null && command.takeID != stream.takeID) return CameraReply.busy
        val canStart = canRecord()
        if (enabled == null) {
            val state = JSONObject().put("cameraID", SyncService.cameraID).put("ready", canStart)
                .put("cameraName", s.cameraName).put("matchName", stream.matchName.orEmpty())
                .put("recording", stream.recording && !stream.isStarting())
                .put("starting", stream.recording && stream.isStarting()).put("stopping", stream.finishingMovie)
                .put("takeID",stream.takeID).put("folderAvailable",ui.folderAvailable)
                .put("writeMbps",stream.writeMbps).put("audioPeakDb",stream.audioPeakDbfs)
                .put("destination", if (s.movieTree.isEmpty()) "phone" else "folder")
                .put("folder", if (s.movieTree.isEmpty()) {
                    if (android.os.Build.VERSION.SDK_INT >= 29) "Movies/RTSPCamera" else "Movies"
                } else android.net.Uri.parse(s.movieTree).lastPathSegment)
                .put("controlAccess", "lan").put("consolePaired", foreground)
                .put("segment", s.movieSegment.code).put("part", stream.moviePart)
                .put("savedBytes", stream.savedMovieBytes).put("durationMs", stream.movieDurationMs)
                .put("file", stream.movieName).put("seconds", stream.movieSeconds()).put("error", stream.movieError)
            if (foreground) {
                ui.recordingSpace()?.let { state.put("freeBytes", it.free).put("totalBytes", it.total) }
            }
            return CameraReply("200 OK", state.toString())
        }
        val ok = CameraReply("200 OK")
        if (!enabled) {
            if (stream.finishingMovie) return CameraReply.accepted
            if (!stream.recording) return ok
            stream.stopAll()
            return CameraReply.accepted
        }
        if (stream.recording && command.matchName != null && command.matchName != stream.matchName) return CameraReply.busy
        if (stream.recording) return if (stream.isStarting()) CameraReply.accepted else ok
        if (!canStart) return CameraReply.busy
        ui.chooseOutput(true)
        stream.startRecording(command.matchName)
        return if (stream.recording) CameraReply.accepted else CameraReply.busy
    }

    // CameraX may negotiate another size and the encoder may fall back to AVC.
    // Both endpoints must report the same limit for the actual format.
    private fun currentFormat(active: Boolean): CapabilityState {
        val codec = if (active) {
            if (stream.getActiveCodecName() == "H.265") "h265" else "h264"
        } else s.videoCodec
        val size = if (active && camera.actualVideoWidth > 0)
            "${camera.actualVideoWidth}x${camera.actualVideoHeight}" else s.resolution
        return CapabilityState(camera.selectedLens?.key.orEmpty(), controlsReady, active, size, s.fps, codec,
            s.hdr, !active && s.autoProfile, stream.recording, s.recordingLimit(size, s.fps, codec == "h265"), camera.orientation.portrait,
            camera.orientation.rotation == android.view.Surface.ROTATION_90)
    }

    fun capabilities(): CameraReply {
        val catalog = camera.catalog ?: return CameraReply.busy
        if (camera.selectedLens == null) return CameraReply.busy
        return catalog.reply(currentFormat(stream.isStreaming()))
    }

    fun handle(patch: StreamUpdate?): CameraReply {
        val active = stream.isStreaming()
        if (patch == null) {
            val current = currentFormat(active)
            val formats = JSONArray()
            if (camera.getCameraCaps() != null) for (size in sizes) {
                val rates = camera.rates(size)
                if (rates.isNotEmpty()) formats.put(JSONObject().put("resolution", size).put("fps", JSONArray(rates)))
            }
            val snapshot = JSONObject().put("cameraID", SyncService.cameraID)
                .put("ready", ready).put("streaming", active && !stream.isStarting() && !stream.recording)
                .put("recording", stream.recording && !stream.isStarting()).put("output", if (s.recordToDisk) "file" else "rtsp")
                .put("starting", stream.isStarting()).put("stopping", stream.finishingMovie)
                .put("resolution", current.size).put("fps", current.fps)
                .put("orientation", camera.orientation.mode.key).put("effectiveOrientation", camera.orientation.effective.key)
                .put("outputWidth", camera.outputWidth).put("outputHeight", camera.outputHeight)
                .put("bitrate", minOf(s.bitrate, current.maxRecordingBitrate))
                .put("recordingBitrate", minOf(s.recordingBitrate, current.maxRecordingBitrate))
                .putBitrates(current.maxRecordingBitrate)
                .put("gop", s.gop).put("adaptiveBitrate", s.adaptiveBitrate)
                .put("mode", s.streamMode.name.lowercase()).put("modeWritable", true).put("formats", formats)
            val diag = stream.streamDiagnostics()
            snapshot.put("rtspPort",s.rtspPort).put("mainPath",s.rtspPath).put("previewPath",s.previewPath)
                .put("codec",current.codec).put("audioEnabled",s.audioEnabled).put("previewEnabled",s.remotePreview)
                .put("main",diag.optJSONObject("main")).put("preview",diag.optJSONObject("preview"))
            return CameraReply("200 OK", snapshot.toString())
        }
        if (!foreground || stream.recording || stream.finishingMovie) return CameraReply.busy
        val ok = CameraReply("200 OK")
        patch.previewEnabled?.let { enable ->
            if (active) return CameraReply.busy
            if (enable && (android.os.Build.VERSION.SDK_INT < 29 || s.hdr || !StreamPaths.distinct(s.rtspPath,s.previewPath)))
                return CameraReply.unsupported
            s.remotePreview = enable
            ui.updateRtspAddress()
            return ok
        }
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
            ui.chooseOutput(false)
            stream.startAll()
            return if (stream.isStreaming()) CameraReply.accepted else CameraReply.busy
        }

        patch.mode?.let { mode ->
            if (active || !controlsReady) return CameraReply.busy
            if (mode == s.streamMode) return ok
            ui.deactivateDial()
            if (mode == StreamMode.MANUAL) s.saveProfileImageSettings(camera.currentIso)
            ui.selectStreamMode(mode)
            return CameraReply.accepted
        }

        val size = patch.resolution ?: s.resolution
        val fps = patch.fps ?: s.fps
        val sizeChanged = size != s.resolution
        val fpsChanged = fps != s.fps
        if (active && (sizeChanged || patch.recordingBitrate != null)) return CameraReply.busy
        if (!patch.valid() || size !in sizes || fps !in camera.rates(size, allowAlternate = !patch.manual))
            return CameraReply.unsupported
        if (patch.recordingBitrate != null || patch.bitrate != null) {
            val hevc = if (!patch.manual && s.autoProfile && (sizeChanged || fpsChanged))
                camera.getCameraCaps()?.encoderSupports(s.encodedSize(size), fps, true, s.hdr, true) == true
            else s.videoCodec == "h265"
            val limit = s.recordingLimit(size, fps, hevc)
            if ((patch.recordingBitrate ?: 0) > limit || (patch.bitrate ?: 0) > minOf(limit, 60))
                return CameraReply.unsupported
        }
        val resetRate = patch.bitrate?.let { it != s.bitrate } == true ||
            patch.adaptiveBitrate?.let { it != s.adaptiveBitrate } == true
        val gopChanged = patch.gop?.let { it != s.gop } == true
        val leaveProfile = patch.manual && s.autoProfile
        // An explicit target can equal the current cap but differ from the saved preference.
        patch.bitrate?.let { s.bitrate = it }
        patch.recordingBitrate?.let { s.recordingBitrate = it }
        if (!sizeChanged && !fpsChanged && !resetRate && !gopChanged && !leaveProfile) {
            if (patch.recordingBitrate != null) ui.refreshBitrateLabel()
            return ok
        }
        camera.flushControls()
        if (leaveProfile) s.streamMode = StreamMode.MANUAL
        if (sizeChanged) s.resolution = size
        if (fpsChanged) s.fps = fps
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
