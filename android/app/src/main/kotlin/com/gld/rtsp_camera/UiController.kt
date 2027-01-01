package com.gld.rtsp_camera

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.absoluteValue

class UiController(
    private val activity: AppCompatActivity,
    private val cameraManager: CameraManager,
    private val settingsManager: SettingsManager
) {
    private val horizon by lazy { activity.findViewById<HorizonView>(R.id.horizon) }
    private val uiHandler = Handler(Looper.getMainLooper())

    lateinit var surfaceView: View
    lateinit var layoutCenterStatus: View
    lateinit var tvCenterUrl: TextView
    lateinit var tvCenterClient: TextView
    lateinit var tvStreamUrl: TextView
    lateinit var tvClientIp: TextView
    lateinit var tvResolution: TextView
    lateinit var tvBitrate: TextView
    lateinit var tvFps: TextView
    lateinit var tvImageValue: TextView
    lateinit var tvProfileValue: TextView
    lateinit var tvZoomValue: TextView
    lateinit var tvExpValue: TextView
    lateinit var tvFocusValue: TextView
    lateinit var tvWbValue: TextView
    lateinit var fabAction: ImageButton
    lateinit var btnSettings: ImageButton
    lateinit var btnFlip: TextView
    lateinit var btnAudio: ImageButton
    lateinit var btnPreview: ImageButton
    lateinit var layoutBottomControls: View
    lateinit var layoutTopControls: View
    lateinit var rulerWheel: RulerWheelView
    lateinit var tvParamZoom: TextView
    lateinit var tvParamExp: TextView
    lateinit var tvParamFocus: TextView
    lateinit var tvStreamDuration: TextView
    lateinit var tvTransport: TextView
    lateinit var tvCenterTransport: TextView
    lateinit var tvWifi: TextView
    lateinit var viewAlertBorder: View
    lateinit var layoutPerfMonitor: View
    lateinit var tvPerfNetwork: TextView
    lateinit var tvPerfCpu: TextView
    lateinit var tvPerfMemory: TextView
    lateinit var tvPerfAbrLoss: TextView
    lateinit var tvPerfFpsQueue: TextView
    lateinit var tvPerfFrames: TextView
    lateinit var tvPerfRtp: TextView
    lateinit var tvSyncBadge: TextView
    lateinit var tvWarning: TextView

    var isUiVisible = true
    private var activeDialType: String? = null
    private var streamStartTime = 0L

    var callback: Callback? = null

    interface Callback {
        fun onStartStreaming()
        fun onStopStreaming()
        fun onToggleFlash()
        fun onToggleAudio()
        fun onTogglePreview()
        fun onCopyRtspUrl()
        fun onNetworkSettingsChanged()
        fun onResolutionChanged()
        fun onFpsChanged(fps: Int)
        fun onWbOrFilterChanged()
        fun onFocusDialChanged(distance: Float)
        fun onResetAutoFocus()
        fun onCodecChanged(codec: String)
        fun getActiveCodec(): String
        fun isStreaming(): Boolean
        fun isStarting(): Boolean
        fun updateEncoderBitrate()
        fun onStabilizationChanged()
        fun onGopChanged()
        fun onQueueCapacityChanged(capacity: Int)
    }

    // ==================== Status updater ====================

    private val statusUpdater = object : Runnable {
        override fun run() {
            if (callback?.isStreaming() == true) {
                if (settingsManager.recordToDisk) updateRtspAddress()
                tvWifi.text = if (settingsManager.recordToDisk) "" else StreamService.getWifiInfo(activity)
                tvWifi.visibility = if (tvWifi.text.isNullOrBlank()) View.GONE else View.VISIBLE
                tvBitrate.text = bitrateLabel()
                tvFps.text = "${settingsManager.fps} FPS"
                updateResolutionLabel()
                tvCenterUrl.text = tvStreamUrl.text; tvCenterClient.text = tvClientIp.text
                // Streaming duration
                val elapsed = (System.currentTimeMillis() - streamStartTime) / 1000
                val hrs = elapsed / 3600; val mins = (elapsed % 3600) / 60; val secs = elapsed % 60
                tvStreamDuration.text = if (hrs > 0) String.format("%d:%02d:%02d", hrs, mins, secs) else String.format("%02d:%02d", mins, secs)
            }
            if (!settingsManager.previewEnabled) {
                tvCenterUrl.text = tvStreamUrl.text; tvCenterClient.text = tvClientIp.text
            }
            if (callback?.isStreaming() == true) { uiHandler.postDelayed(this, 1000) }
        }
    }

    fun startStatusUpdater() {
        streamStartTime = System.currentTimeMillis()
        tvStreamDuration.text = "00:00"
        tvStreamDuration.visibility = View.VISIBLE
        uiHandler.post(statusUpdater)
    }

    fun stopStatusUpdater() {
        tvWifi.visibility = View.GONE
        uiHandler.removeCallbacks(statusUpdater)
        tvStreamDuration.visibility = View.GONE
    }

    // ==================== Popup menus ====================

    fun showLanguagePopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val items = mapOf(activity.tr("跟随系统", "System default") to "auto", "中文" to "zh", "English" to "en")
        items.forEach { (label, language) ->
            popup.menu.option(label, settingsManager.language == language) {
                if (settingsManager.language != language) {
                    settingsManager.language = language
                    uiHandler.post { activity.recreate() }
                }
            }
        }
        popup.show()
    }

    private fun whiteBalances() = linkedMapOf(
        activity.getString(R.string.wb_auto)           to CaptureRequest.CONTROL_AWB_MODE_AUTO,
        activity.getString(R.string.wb_incandescent)    to CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
        activity.getString(R.string.wb_fluorescent)     to CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
        activity.getString(R.string.wb_day)             to CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
        activity.getString(R.string.wb_cloudy)          to CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
    )

    fun showWbPopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val modes = whiteBalances()
        val caps = cameraManager.getCameraCaps()
        modes.forEach { (name, value) ->
            val item = popup.menu.add(name)
            if (caps != null && !caps.supportedWb.contains(value)) {
                item.isEnabled = false
            }
        }
        popup.setOnMenuItemClickListener {
            cameraManager.setWhiteBalance(modes[it.title]!!)
            callback?.onWbOrFilterChanged(); true
        }
        popup.show()
    }

    private fun filters() = linkedMapOf(
        activity.getString(R.string.filter_none)  to CaptureRequest.CONTROL_EFFECT_MODE_OFF,
        activity.getString(R.string.filter_bw)    to CaptureRequest.CONTROL_EFFECT_MODE_MONO,
        activity.getString(R.string.filter_vivid) to CaptureRequest.CONTROL_EFFECT_MODE_AQUA,
        activity.getString(R.string.filter_warm)  to CaptureRequest.CONTROL_EFFECT_MODE_SEPIA,
        activity.getString(R.string.filter_cool)  to CaptureRequest.CONTROL_EFFECT_MODE_NEGATIVE
    )

    private fun showFilterPopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val effects = filters()
        val caps = cameraManager.getCameraCaps()
        effects.forEach { (name, value) ->
            val item = popup.menu.add(name)
            if (caps != null && !caps.supportedEffects.contains(value)) {
                item.isEnabled = false
            }
        }
        popup.setOnMenuItemClickListener {
            cameraManager.setFilter(effects[it.title]!!)
            callback?.onWbOrFilterChanged(); true
        }
        popup.show()
    }

    fun showResolutionPopup(anchor: View) {
        val entries = activity.resources.getStringArray(R.array.resolution_entries)
        val popup = PopupMenu(activity, anchor)
        entries.forEachIndexed { index, entry ->
            val size = entry.substringBefore(" ")
            val label = if (cameraManager.orientation.portrait)
                entry.replace(size, transposeSize(size))
                    .replace("16:9", "9:16").replace("4:3", "3:4")
            else entry
            popup.menu.add(0, index, index, label).isEnabled = cameraManager.rates(size).isNotEmpty()
        }
        popup.setOnMenuItemClickListener {
            if (cameraManager.isStreaming) return@setOnMenuItemClickListener true
            settingsManager.resolution = entries[it.itemId].substringBefore(" ")
            cameraManager.resetActualVideoDimensions()
            updateResolutionLabel()
            applyCapabilityUI()
            callback?.onResolutionChanged(); true
        }
        popup.show()
    }

    fun showBitratePopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val local = settingsManager.recordToDisk
        val maxRate = if (local) settingsManager.maxRecordingBitrate else settingsManager.maxBitrate
        val current = settingsManager.outputBitrate
        popup.menu.add("${if (local) "MP4" else "RTSP"} · ≤ $maxRate Mbps").isEnabled = false
        RecordingRate.options(maxRate, current).forEach { rate ->
            popup.menu.add(0, rate, 0, "$rate Mbps").apply {
                isCheckable = true
                isChecked = rate == current
            }
        }
        popup.setOnMenuItemClickListener { item ->
            val v = item.itemId
            val limit = if (local) settingsManager.maxRecordingBitrate else settingsManager.maxBitrate
            if (local != settingsManager.recordToDisk || v !in 1..limit)
                return@setOnMenuItemClickListener false
            if (local) {
                if (callback?.isStreaming() == true || cameraManager.streamManager?.finishingMovie == true)
                    return@setOnMenuItemClickListener false
                settingsManager.recordingBitrate = v
            } else {
                leaveAutoProfile()
                settingsManager.bitrate = v
                callback?.updateEncoderBitrate()
            }
            tvBitrate.text = bitrateLabel()
            true
        }
        popup.show()
    }

    private fun modeName(mode: StreamMode) = activity.getString(when (mode) {
        StreamMode.MANUAL -> R.string.mode_manual
        StreamMode.ENDURANCE -> R.string.mode_endurance
        StreamMode.BALANCED -> R.string.mode_balanced
        StreamMode.SPORTS -> R.string.mode_sports
    })

    internal fun refreshBitrateLabel() {
        tvBitrate.text = bitrateLabel()
    }

    private fun bitrateLabel() = settingsManager.outputBitrate.toString() + " Mbps"

    private fun profile(mode: StreamMode): StreamProfile {
        val s = settingsManager
        val hevc = if (callback?.isStreaming() == true) callback?.getActiveCodec() == "H.265"
            else cameraManager.getCameraCaps()?.encoderSupports(s.encodedSize(s.resolution), s.fps, true, s.hdr, true)
                ?: EncoderTuning.hasHevcEncoder()
        return StreamProfile(s.getWidth(), s.getHeight(), s.fps, hevc, mode, s.hdr)
    }

    fun showProfilePopup(anchor: View) {
        deactivateDial()
        val popup = PopupMenu(activity, anchor)
        val modes = popup.menu
        modes.add(activity.getString(R.string.auto_profile)).isEnabled = false
        for (mode in StreamMode.entries) {
            val label = if (mode == StreamMode.MANUAL) modeName(mode) else {
                val p = profile(mode)
                val rate = settingsManager.profileBitrate(p, local = settingsManager.recordToDisk)
                "${modeName(mode)}  ·  $rate Mbps  K:${p.gop}"
            }
            modes.add(label).apply {
                isCheckable = true
                isChecked = settingsManager.streamMode == mode
                isEnabled = cameraManager.streamManager?.recording != true
                setOnMenuItemClickListener {
                    selectStreamMode(mode)
                    true
                }
            }
        }
        modes.option(activity.tr("保存与套用预设…", "Save & apply presets…")) { CapturePresets(activity).show() }
        popup.show()
    }

    internal fun selectStreamMode(mode: StreamMode) {
        settingsManager.streamMode = mode
        if (mode != StreamMode.MANUAL) {
            applyAutoProfile()
            callback?.onGopChanged()
        }
        cameraManager.applyCamera2Options()
        refreshSettingsUI()
    }

    internal fun applyAutoProfile() {
        val s = settingsManager
        if (!s.autoProfile) {
            refreshBitrateLabel()
            return
        }
        val p = profile(s.streamMode)
        val reset = s.bitrate != s.profileBitrate(p, local = false) || !s.adaptiveBitrate
        if (s.savedBitrate() != p.bitrate) s.bitrate = p.bitrate
        if (s.gop != p.gop) s.gop = p.gop
        if (!s.adaptiveBitrate) s.adaptiveBitrate = true
        if (s.queueCapacity != p.queue) {
            s.queueCapacity = p.queue
            callback?.onQueueCapacityChanged(p.queue)
        }
        if (callback?.isStreaming() != true && s.videoCodec != p.codec) s.videoCodec = p.codec
        if (reset) callback?.updateEncoderBitrate()
        refreshBitrateLabel()
        updateCaptureLabels()
    }

    private fun leaveAutoProfile(applyNow: Boolean = true) {
        if (!settingsManager.autoProfile) return
        settingsManager.streamMode = StreamMode.MANUAL
        updateCaptureLabels()
        if (applyNow) {
            cameraManager.applyCamera2Options()
            applyCapabilityUI()
        }
    }

    fun toggleStabilization() {
        val enable = !settingsManager.stabilization
        leaveAutoProfile(applyNow = false)
        settingsManager.stabilization = enable
        applyCapabilityUI()
        callback?.onStabilizationChanged()
    }

    private fun updateCaptureLabels() {
        tvProfileValue.text = modeName(settingsManager.streamMode)
        tvImageValue.text = when {
            settingsManager.sportsAutoIso -> "1/500 · " + activity.tr("自动 ISO", "Auto ISO")
            settingsManager.shutter > 0 -> "1/" + settingsManager.shutter
            cameraManager.usesSportsScene -> activity.getString(R.string.auto_sports)
            else -> activity.getString(R.string.wb_auto)
        }
    }

    fun updateSyncBadge() {
        val status = SyncService.status()
        val text = SyncBadge.badge(activity, status)
        tvSyncBadge.visibility = if (!isUiVisible || text == null) View.GONE else View.VISIBLE
        tvSyncBadge.text = text ?: ""
        tvSyncBadge.setTextColor(Color.parseColor(if (status.state == "locked" || status.state == "manual") "#30D158" else "#FFD60A"))
    }

    fun updateWarning(message: String?) {
        tvWarning.text = message ?: ""
        tvWarning.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    fun showFpsPopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val standardRates = listOf(10, 15, 20, 24, 25, 30, 50, 60, 120)
        val rates = cameraManager.rates()
        (standardRates + rates).distinct().sorted().forEach { fps ->
            val item = popup.menu.add("$fps FPS")
            item.isEnabled = fps in rates
        }
        popup.setOnMenuItemClickListener { item ->
            val v = item.title.toString().removeSuffix(" FPS").toIntOrNull() ?: return@setOnMenuItemClickListener false
            if (settingsManager.fps == v) return@setOnMenuItemClickListener true
            settingsManager.fps = v
            tvFps.text = "$v FPS"
            applyAutoProfile()
            callback?.onFpsChanged(v)
            true
        }
        popup.show()
    }

    private fun showGopPopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        popup.menu.add("1")
        for (v in 5..120 step 5) { popup.menu.add("$v") }
        popup.setOnMenuItemClickListener { item ->
            val v = item.title.toString().toIntOrNull()
            if (v == null || v !in 1..120) return@setOnMenuItemClickListener false
            leaveAutoProfile()
            settingsManager.gop = v
            if (callback?.isStreaming() == true) {
                callback?.onGopChanged()
            }
            true
        }
        popup.show()
    }

    private fun showCodecPopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        val codecs = listOf("H.264", "H.265 (HEVC)")
        codecs.forEach { label ->
            val s = settingsManager
            popup.menu.add(label).isEnabled = cameraManager.getCameraCaps()
                ?.encoderSupports(s.encodedSize(s.resolution), s.fps, label.startsWith("H.265"), s.hdr) == true
        }
        popup.setOnMenuItemClickListener { item ->
            val codecStr = if (item.title == "H.265 (HEVC)") "h265" else "h264"
            leaveAutoProfile()
            settingsManager.videoCodec = codecStr
            refreshBitrateLabel()
            callback?.onCodecChanged(codecStr)
            true
        }
        popup.show()
    }

    private fun showQueuePopup(anchor: View) {
        val popup = PopupMenu(activity, anchor)
        popup.menu.add(activity.tr("主流发送队列（帧）", "Main stream queue (frames)")).isEnabled = false
        listOf(2, 3, 5, 8, 10, 15, 20, 25, 30).forEach { count ->
            popup.menu.add(count.toString()).apply {
                isCheckable = true
                isChecked = count == settingsManager.queueCapacity
            }
        }
        popup.setOnMenuItemClickListener { item ->
            val v = item.title.toString().toIntOrNull()
            if (v == null || v !in 2..30) return@setOnMenuItemClickListener false
            leaveAutoProfile()
            settingsManager.queueCapacity = v
            callback?.onQueueCapacityChanged(v)
            true
        }
        popup.show()
    }

    private fun folderName(): String {
        val tree = settingsManager.movieTree
        if (tree.isEmpty()) return activity.getString(R.string.disk_phone)
        return android.net.Uri.parse(tree).lastPathSegment ?: tree
    }

    private var movieSpace: MovieSpace? = null
    internal var folderAvailable: Boolean? = null
        private set

    private fun checkFolder(tree: String): Boolean? {
        if (tree.isEmpty()) return true
        return try {
            val root = android.net.Uri.parse(tree)
            val uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(root, android.provider.DocumentsContract.getTreeDocumentId(root))
            val flags = android.provider.DocumentsContract.Document.COLUMN_FLAGS
            activity.contentResolver.query(uri,arrayOf(flags),null,null,null)?.use {
                if (!it.moveToFirst()) false else it.getInt(0) and android.provider.DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE != 0
            }
        } catch (_: SecurityException) { false } catch (_: Exception) { null }
    }
    private var nextSpaceRead = 0L
    private var readingSpace = false
    private var watchingSpace = false
    private val refreshSpace = object : Runnable {
        override fun run() {
            if (!watchingSpace || readingSpace) return
            val tree = settingsManager.movieTree
            readingSpace = true
            java.util.concurrent.ForkJoinPool.commonPool().execute {
                val available = checkFolder(tree)
                val result = runCatching { MovieSpace.read(activity.applicationContext, tree) }.getOrNull()
                uiHandler.post {
                    readingSpace = false
                    if (watchingSpace) {
                        if (tree == settingsManager.movieTree) {
                            folderAvailable = if (result?.free == 0L) false else available
                            movieSpace = result
                            nextSpaceRead = android.os.SystemClock.uptimeMillis() + 5000
                            if (settingsManager.recordToDisk) {
                                updateRtspAddress()
                                updateCenterStatus()
                                uiHandler.postAtTime(this, nextSpaceRead)
                            }
                        } else uiHandler.post(this)
                    }
                }
            }
        }
    }

    fun monitorSpace(active: Boolean) {
        watchingSpace = active
        uiHandler.removeCallbacks(refreshSpace)
        movieSpace = null
        folderAvailable = if (settingsManager.movieTree.isEmpty()) true else null
        if (active) refreshSpace.run()
    }

    // Preload once on resume. In RTSP mode only refresh if a client asks.
    internal fun recordingSpace(): MovieSpace? {
        if (!settingsManager.recordToDisk && android.os.SystemClock.uptimeMillis() >= nextSpaceRead)
            refreshSpace.run()
        return movieSpace
    }

    fun chooseOutput(local: Boolean) {
        if (callback?.isStreaming() == true) return
        settingsManager.recordToDisk = local
        refreshBitrateLabel()
        monitorSpace(watchingSpace)
        updateRtspAddress()
        updateTransportLabel(null)
        updateCenterStatus()
        updateFab(false)
    }

    fun showOutput(anchor: View) {
        if (callback?.isStreaming() == true || cameraManager.streamManager?.finishingMovie == true) return
        val s = settingsManager
        val popup = PopupMenu(activity, anchor)
        fun item(title: String, selected: Boolean, action: () -> Unit) {
            popup.menu.add(title).apply {
                isCheckable = true
                isChecked = selected
                setOnMenuItemClickListener { action(); true }
            }
        }
        item(activity.getString(R.string.disk_rtsp), !s.recordToDisk) { chooseOutput(false) }
        item(activity.getString(R.string.disk_phone), s.recordToDisk && s.movieTree.isEmpty()) {
            if (s.movieTree.isNotEmpty()) runCatching {
                activity.contentResolver.releasePersistableUriPermission(android.net.Uri.parse(s.movieTree),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            s.movieTree = ""
            chooseOutput(true)
        }
        if (s.movieTree.isNotEmpty()) item(folderName(), s.recordToDisk) { chooseOutput(true) }
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            popup.menu.add(R.string.disk_pick).setOnMenuItemClickListener {
                (activity as? MainActivity)?.pickMovieFolder()
                true
            }
        }
        val segments = popup.menu.addSubMenu(activity.getString(R.string.disk_segment) + " · " + s.movieSegment.title(activity))
        for (mode in MovieSegment.entries) {
            segments.add(mode.title(activity)).apply {
                isCheckable = true
                isChecked = mode == s.movieSegment
                setOnMenuItemClickListener {
                    if (callback?.isStreaming() != true && cameraManager.streamManager?.finishingMovie != true) {
                        s.movieSegment = mode
                    }
                    true
                }
            }
        }
        popup.show()
    }

    internal fun selectOrientation(mode: ShootingOrientation): Boolean {
        if (cameraManager.isStreaming || cameraManager.changingLens ||
            cameraManager.streamManager?.finishingMovie == true) return false
        return cameraManager.orientation.select(mode)
    }

    private fun ShootingOrientation.label() = when (this) {
        ShootingOrientation.LANDSCAPE -> activity.tr("横屏", "Landscape")
        ShootingOrientation.PORTRAIT -> activity.tr("竖屏", "Portrait")
        ShootingOrientation.AUTO -> activity.tr("自动", "Auto")
    }

    fun showImagePopup(anchor: View) {
        deactivateDial()
        val s = settingsManager
        val caps = cameraManager.getCameraCaps()
        val streaming = callback?.isStreaming() == true
        val popup = PopupMenu(activity, anchor)
        val image = popup.menu
        fun applyImage() {
            cameraManager.applyCamera2Options()
            refreshSettingsUI()
        }
        val speeds = image.addSubMenu(R.string.shutter)
        speeds.option(activity.getString(R.string.wb_auto), s.shutter == 0) {
            leaveAutoProfile(applyNow = false)
            s.shutter = 0
            s.lowLight = false
            applyImage()
        }
        for (v in listOf(50, 60, 100, 120, 250, 500, 1000, 2000, 4000)) {
            val iso = if (caps?.priority == true || (s.sportsAutoIso && s.shutter == v)) activity.getString(R.string.wb_auto) + " ISO" else "ISO ${caps?.iso?.let { s.sensorIso.coerceIn(it) } ?: "—"}"
            speeds.option("1/$v s  ·  $iso", s.shutter == v, caps?.shutterAllowed(v, s.fps) == true) {
                leaveAutoProfile(applyNow = false)
                s.lowLight = false
                s.shutter = v
                s.manualIso = false
                applyImage()
            }
        }
        if (caps?.iso != null && !caps.priority) {
            val values = image.addSubMenu(if (s.sportsAutoIso) activity.tr("自动 ISO","Auto ISO") + " · " + cameraManager.currentIso
                else "ISO  ·  ${s.sensorIso.coerceIn(caps.iso)}")
            values.item.isEnabled = s.shutter > 0 && !s.sportsAutoIso
            (listOf(caps.iso.first, caps.iso.last, s.sensorIso) + listOf(50, 100, 200, 400, 800, 1600, 3200, 6400))
                .filter { it in caps.iso }.distinct().sorted().forEach { v ->
                    values.option("ISO $v", s.sensorIso.coerceIn(caps.iso) == v) {
                        s.sensorIso = v
                        applyImage()
                    }
                }
        }
        val bands = image.addSubMenu(R.string.anti_flicker)
        bands.item.isEnabled = s.shutter == 0 && caps?.antiBanding?.isNotEmpty() == true
        listOf(activity.getString(R.string.option_off), "50 Hz", "60 Hz", activity.getString(R.string.wb_auto))
            .forEachIndexed { i, label ->
                bands.option(label, s.antiBanding == i, caps?.antiBanding?.contains(i) == true) {
                    s.antiBanding = i
                    applyImage()
                }
            }
        image.option(activity.getString(R.string.low_light), s.lowLight,
            s.fps <= 30 && !s.hdr && caps?.boost == true) {
            val enable = !s.lowLight
            leaveAutoProfile(applyNow = false)
            s.shutter = 0
            s.lowLight = enable
            applyImage()
        }
        image.option("10-bit HDR · HLG", s.hdr, !streaming &&
            (s.hdr || (cameraManager.orientation.rotation == android.view.Surface.ROTATION_90 &&
                caps?.encoderSupports(s.resolution, s.fps, true, true) == true))) {
            s.hdr = !s.hdr
            if (s.hdr) s.videoCodec = "h265"
            applyAutoProfile()
            refreshSettingsUI()
            cameraManager.bindCameraUseCases()
        }
        image.option(activity.getString(R.string.param_stab), s.stabilization, caps?.let { it.ois || it.eis } == true) {
            toggleStabilization()
        }
        val filter = filters().entries.firstOrNull { it.value == cameraManager.currentEffectMode }?.key
        image.option(activity.getString(R.string.param_filter) + " · " + filter.orEmpty()) { showFilterPopup(anchor) }
        if (cameraManager.aeLockSupported || cameraManager.awbLockSupported) addCaptureLocks(image)
        popup.show()
    }

    private fun addCaptureLocks(image: android.view.Menu) {
        val locks = image.addSubMenu(activity.tr("画面锁定", "Capture locks"))
        if (cameraManager.aeLockSupported) locks.option(activity.tr("曝光锁定", "Lock exposure"), cameraManager.aeLocked) {
            cameraManager.aeLocked = !cameraManager.aeLocked
            cameraManager.applyCamera2Options()
        }
        if (cameraManager.awbLockSupported) locks.option(activity.tr("白平衡锁定", "Lock white balance"), cameraManager.awbLocked) {
            cameraManager.awbLocked = !cameraManager.awbLocked
            cameraManager.applyCamera2Options()
        }
    }

    private fun addVideoAndNetwork(menu: android.view.Menu, anchor: View, streaming: Boolean) {
        val s = settingsManager
        menu.option(activity.getString(R.string.pref_net_title), enabled = !streaming || !s.recordToDisk || s.previewStreamEnabled) {
            if (streaming) showAddresses() else showNetworkDialog()
        }
        val codec = callback?.getActiveCodec() ?: s.videoCodec.uppercase()
        menu.option(activity.tr("编码格式", "Codec") + " · " + codec, enabled = !streaming) { showCodecPopup(anchor) }
        menu.option(activity.tr("关键帧间隔", "Keyframe interval") + " · " + s.gop,
            enabled = !streaming || !s.recordToDisk) { showGopPopup(anchor) }
        if (!s.recordToDisk) {
            menu.option(activity.getString(R.string.adaptive_bitrate), s.adaptiveBitrate) {
                leaveAutoProfile()
                s.adaptiveBitrate = !s.adaptiveBitrate
                callback?.updateEncoderBitrate()
            }
            menu.option(activity.getString(R.string.queue_label) + " · " + s.queueCapacity + activity.tr(" 帧", " frames")) {
                showQueuePopup(anchor)
            }
        }
    }

    fun showSettings(anchor: View) {
        deactivateDial()
        val s = settingsManager
        val caps = cameraManager.getCameraCaps()
        val streaming = callback?.isStreaming() == true
        val popup = PopupMenu(activity, anchor)
        val tools = (activity as? MainActivity)?.shootingTools
        with(popup.menu) {
            option(activity.getString(R.string.disk_output) + " · " +
                (if (s.recordToDisk) "MP4" else "RTSP"), enabled = !streaming) { showOutput(anchor) }
            val current = cameraManager.orientation.mode
            val direction = addSubMenu(activity.tr("拍摄方向", "Capture orientation") + " · " + current.label())
            direction.item.isEnabled = !streaming && !cameraManager.changingLens &&
                cameraManager.streamManager?.finishingMovie != true
            for (mode in ShootingOrientation.entries) {
                direction.option(mode.label(), selected = current == mode) { selectOrientation(mode) }
            }
            val aids = addSubMenu(activity.tr("拍摄工具", "Shooting tools"))
            aids.option(activity.getString(R.string.horizon), s.horizon, horizon.available) {
                s.horizon = !s.horizon
                updatePreviewState()
            }
            if (caps?.hasFlash == true) aids.option(activity.tr("补光灯", "Torch"), cameraManager.isTorchOn) {
                callback?.onToggleFlash()
            }
            tools?.addTools(aids)
            val monitor = addSubMenu(activity.tr("状态与监控", "Status & monitoring"))
            tools?.addMonitoring(monitor)
            monitor.option(activity.tr("性能监控", "Performance"), s.perfMonitorEnabled) { togglePerfMonitor() }
            addVideoAndNetwork(addSubMenu(activity.tr("视频与网络", "Video & network")), anchor, streaming)
            option(activity.tr("多机控制台","Multi-camera console"), enabled = !streaming && cameraManager.streamManager?.finishingMovie != true) {
                if (callback?.isStreaming() != true) activity.switchRole(true)
            }
            val general = addSubMenu(activity.tr("通用设置", "General"))
            val nameTitle = activity.tr("相机名称", "Camera name")
            general.option(nameTitle + " · " + s.cameraName, enabled = !streaming && cameraManager.streamManager?.finishingMovie != true) {
                activity.editRecordingName(nameTitle, s.cameraName, SyncService.cameraID) { s.cameraName = it }
            }
            general.option(activity.tr("语言 / Language", "Language"), enabled = !streaming) { showLanguagePopup(anchor) }
            general.option(activity.getString(R.string.help_label)) { showHelpDialog() }
        }
        popup.show()
    }

    private fun urls(): List<String> {
        val s = settingsManager
        val addresses = if (s.bindAddress.isNotEmpty()) listOf(s.bindAddress)
            else Utils.addresses().map { it.second }.distinct()
        val paths = if (s.recordToDisk) listOf(s.previewPath) else if (s.previewStreamEnabled) listOf(s.rtspPath, s.previewPath) else listOf(s.rtspPath)
        return addresses.flatMap { ip -> paths.map { "rtsp://$ip:${s.rtspPort}$it" } }
    }

    fun showAddresses() {
        val choices = urls()
        AlertDialog.Builder(activity)
            .setTitle(R.string.copy_address)
            .setItems(choices.toTypedArray()) { _, i -> copyUrl(choices[i]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun showNetworkDialog() {
        val dp = activity.resources.displayMetrics.density
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt(), (8 * dp).toInt())
        }

        TextView(activity).apply {
            text = urls().joinToString("\n")
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            textSize = 15f
        }.also { container.addView(it) }

        // Port
        TextView(activity).apply {
            text = activity.getString(R.string.pref_port_title)
            setTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 12f
        }.also { container.addView(it) }
        val portInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(settingsManager.rtspPort.toString())
            setTextColor(Color.WHITE)
            setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
        }.also { container.addView(it) }

        // Path
        TextView(activity).apply {
            text = activity.getString(R.string.pref_path_title)
            setTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 12f
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }.also { container.addView(it) }
        val pathInput = EditText(activity).apply {
            setText(settingsManager.rtspPath)
            setTextColor(Color.WHITE)
            setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
        }.also { container.addView(it) }

        val enablePreview = CheckBox(activity).apply {
            setText(R.string.remote_preview)
            isEnabled = android.os.Build.VERSION.SDK_INT >= 29 && !settingsManager.hdr
            isChecked = settingsManager.previewStreamEnabled
        }.also { container.addView(it) }
        val previewInput = EditText(activity).apply {
            setHint(R.string.preview_path)
            setText(settingsManager.previewPath)
            setTextColor(Color.WHITE)
            isEnabled = enablePreview.isChecked
            setSingleLine()
        }.also { container.addView(it) }
        enablePreview.setOnCheckedChangeListener { _, enabled -> previewInput.isEnabled = enabled }
        // Listen address
        TextView(activity).apply {
            text = activity.getString(R.string.bind_title)
            setTextColor(Color.parseColor("#88FFFFFF"))
            textSize = 12f
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }.also { container.addView(it) }
        val anyAddress = activity.getString(R.string.bind_all)
        var bindAddress = settingsManager.bindAddress
        Button(activity).apply {
            isAllCaps = false
            text = bindAddress.ifEmpty { anyAddress }
            setOnClickListener { view ->
                val popup = PopupMenu(activity, view)
                val choices = LinkedHashMap<String, String>()
                choices[anyAddress] = ""
                com.gld.rtsp_camera.Utils.addresses().forEach { (name, ip) -> choices["$name  ·  $ip"] = ip }
                choices.keys.forEach { popup.menu.add(it) }
                popup.setOnMenuItemClickListener { item ->
                    bindAddress = choices[item.title.toString()] ?: ""
                    text = bindAddress.ifEmpty { anyAddress }
                    true
                }
                popup.show()
            }
        }.also { container.addView(it) }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.pref_net_title))
            .setView(ScrollView(activity).apply { addView(container) })
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val port = portInput.text.toString().toIntOrNull()
            val path = StreamPaths.normalize(pathInput.text.toString())
            val previewPath = StreamPaths.normalize(previewInput.text.toString())
            if (port == null || port !in 1..65535 || path == null ||
                (enablePreview.isChecked && (previewPath == null || !StreamPaths.distinct(path, previewPath)))) {
                Toast.makeText(activity, R.string.invalid_path, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            settingsManager.rtspPort = port
            settingsManager.rtspPath = path
            if (enablePreview.isEnabled) settingsManager.remotePreview = enablePreview.isChecked
            if (previewPath != null) settingsManager.previewPath = previewPath
            settingsManager.bindAddress = bindAddress
            callback?.onNetworkSettingsChanged()
            updateCenterStatus()
            dialog.dismiss()
        }
    }

    // ==================== Dial control ====================

    fun activateDial(type: String) {
        if (activeDialType == type) { deactivateDial(); return }
        deactivateDial()

        activeDialType = type
        val activeColor = Color.parseColor("#FFD700")
        when (type) {
            "zoom"  -> tvParamZoom.setTextColor(activeColor)
            "ev"    -> tvParamExp.setTextColor(activeColor)
            "focus" -> tvParamFocus.setTextColor(activeColor)
        }

        data class DialData(val labels: List<String>, val realValues: List<Float>, val initIdx: Int)
        val cam = cameraManager.getCamera()
        val data: DialData? = when (type) {
            "zoom" -> {
                val state = cameraManager.getCameraCaps() ?: run { deactivateDial(); return }
                val list = mutableListOf<Float>()
                var v = state.minZoom
                while (v <= state.maxZoom + 0.001f) { list.add(v); v += 0.05f }
                val idx = list.indexOfFirst { (it - cameraManager.zoomRatio).absoluteValue < 0.03f }.coerceIn(0, list.size - 1)
                DialData(list.map { "%.2fx".format(it) }, list, idx)
            }
            "ev" -> {
                val evState = cam?.cameraInfo?.exposureState ?: run { deactivateDial(); return }
                val r = evState.exposureCompensationRange
                if (r.lower >= r.upper) { deactivateDial(); return }
                val curIdx = cameraManager.exposureIndex - r.lower
                val labels = (r.lower..r.upper).map { if (it > 0) "+$it" else "$it" }
                val vals = (r.lower..r.upper).map { it.toFloat() }
                DialData(labels, vals, curIdx.coerceIn(0, vals.size - 1))
            }
            "focus" -> {
                val max = cameraManager.getCameraCaps()?.maxDiopters ?: return
                val list = (0..200).map { it * max / 200f }
                val cur = if (cameraManager.isManualFocus) cameraManager.currentFocusDistance else 3.0f
                val idx = list.indexOfFirst { (it - cur).absoluteValue < 0.03f }.coerceIn(0, list.size - 1)
                DialData(list.map { if (it == 0f) "∞" else "%.2fm".format(1f / it) }, list, idx)
            }
            else -> null
        } ?: run { deactivateDial(); return }

        val d = data!!
        rulerWheel.visibility = View.VISIBLE
        rulerWheel.setData(d.labels, d.initIdx)
        rulerWheel.onItemSelectedListener = { index, _ ->
            if (!cameraManager.changingLens && index in d.realValues.indices) {
                val realVal = d.realValues[index]
                when (type) {
                    "zoom" -> {
                        cameraManager.dialZoom(realVal)
                        tvZoomValue.text = "%.2fx".format(cameraManager.zoomRatio)
                    }
                    "ev" -> {
                        cameraManager.dialExposure(realVal.toInt())
                        tvExpValue.text = exposureLabel()
                    }
                    "focus" -> { tvFocusValue.text = if (realVal == 0f) "∞" else "%.2fm".format(1f / realVal); callback?.onFocusDialChanged(realVal) }
                }
            }
        }
    }

    fun deactivateDial() {
        rulerWheel.onItemSelectedListener = null
        activeDialType = null; rulerWheel.visibility = View.GONE
        tvParamZoom.setTextColor(Color.WHITE); tvParamExp.setTextColor(Color.WHITE); tvParamFocus.setTextColor(Color.WHITE)
    }

    // ==================== Help dialog ====================

    fun showHelpDialog() {
        val isZh = settingsManager.language == "zh" || (settingsManager.language == "auto" && java.util.Locale.getDefault().language == "zh")

        data class HelpItem(val iconRes: Int, val title: String, val desc: String)

        val items = if (isZh) listOf(
            HelpItem(android.R.drawable.ic_menu_crop, "分辨率", "视频画面尺寸。仅支持设备硬件支持的分辨率，不同摄像头支持的分辨率可能不同。"),
            HelpItem(android.R.drawable.ic_menu_crop, "码率", "RTSP 和 MP4 分别记忆码率。录制前可设置 MP4 目标，设备支持时最高 200 Mbps。调整 MP4 码率保留当前模式。自适应码率仅用于推流，热保护始终有效。"),
            HelpItem(android.R.drawable.ic_media_play, "帧率(FPS)", "每秒编码帧数。越高越流畅，但发热和带宽增加。"),
            HelpItem(android.R.drawable.ic_menu_preferences, "配置", "推荐模式随分辨率和帧率调整参数。高速运动优先固定 1/500 秒，自动调整 ISO。点「保存与套用预设」可复用固定参数，或在控制台对多个机位应用。"),
            HelpItem(android.R.drawable.ic_menu_agenda, "视频与网络", "可调整编码格式、关键帧间隔和推流自适应码率。运动拖影优先调整快门。"),
            HelpItem(android.R.drawable.ic_menu_agenda, "发送队列", "主流网络阻塞时暂存待发送帧。队列越大，能承受的短时抖动越大，积压时延迟也越高。建议沿用推荐模式。"),
            HelpItem(android.R.drawable.ic_menu_compass, "拍摄工具", "水平仪和构图参考线只在本机取景中显示。防误触锁屏后长按解锁。"),
            HelpItem(R.drawable.ic_network, "网络设置", "可选网卡地址、端口和两路路径。SDR 下可开启按需预览流。推流时点地址可复制完整链接。"),
            HelpItem(R.drawable.ic_network, "UDP/TCP 传输", "由播放器协商使用 UDP 或 TCP。无线网络有丢包时，可在播放器中指定 TCP。"),
            HelpItem(R.drawable.ic_eye, "预览渲染", "开关预览画面，关闭可降低发热。"),
            HelpItem(R.drawable.ic_mic, "音频", "开关麦克风声音推送。"),
            HelpItem(R.drawable.ic_flash_off, "闪光灯", "在拍摄工具中开关补光灯。"),
            HelpItem(R.drawable.ic_flip_camera, "摄像头切换", "切换前置/后置摄像头。推流中不可切换。"),
            HelpItem(android.R.drawable.ic_menu_sort_by_size, "变焦/曝光/对焦", "通过底部拨轮调节。不同镜头支持程度不同。"),
            HelpItem(android.R.drawable.ic_menu_sort_by_size, "白平衡/滤镜", "底部可选白平衡，在画面中选择滤镜和防抖。"),
            HelpItem(android.R.drawable.ic_menu_preferences, "语言", "切换界面语言(中文/English/自动)。"),
        ) else listOf(
            HelpItem(android.R.drawable.ic_menu_crop, "Resolution", "Video size. Only hardware-supported resolutions are available; support varies by camera."),
            HelpItem(android.R.drawable.ic_menu_crop, "Bitrate", "Set MP4 separately before recording, up to 200 Mbps where supported. This keeps the current profile. Only RTSP uses network adaptation. Thermal protection applies to both."),
            HelpItem(android.R.drawable.ic_media_play, "FPS", "Frames per second. Higher = smoother but more heat & bandwidth."),
            HelpItem(android.R.drawable.ic_menu_preferences, "Setup", "Auto modes adapt to the resolution and frame rate. Sports uses 1/500 s with auto ISO when supported. Save and apply presets to reuse fixed values on one or more cameras."),
            HelpItem(android.R.drawable.ic_menu_agenda, "Video & network", "Choose codec, keyframe interval and adaptive bitrate. Use a faster shutter to reduce motion blur."),
            HelpItem(android.R.drawable.ic_menu_agenda, "Send queue", "Buffers main stream frames when the network stalls. A larger queue tolerates longer stalls but may add delay under load. Auto modes choose a size for you."),
            HelpItem(android.R.drawable.ic_menu_compass, "Shooting tools", "The level and grid appear on this phone only. Hold to unlock the controls."),
            HelpItem(R.drawable.ic_network, "Network", "Select the interface, port and paths. Enable on-demand preview for SDR. Tap an address while streaming to copy it."),
            HelpItem(R.drawable.ic_network, "UDP/TCP Transport", "The player negotiates UDP or TCP. Try TCP if Wi-Fi drops packets."),
            HelpItem(R.drawable.ic_eye, "Preview", "Toggle preview rendering. Disable to reduce heat."),
            HelpItem(R.drawable.ic_mic, "Audio", "Toggle microphone streaming."),
            HelpItem(R.drawable.ic_flash_off, "Flash", "Toggle the torch in Shooting tools."),
            HelpItem(R.drawable.ic_flip_camera, "Camera Switch", "Switch front/rear camera. Not available during streaming."),
            HelpItem(android.R.drawable.ic_menu_sort_by_size, "Zoom/EV/Focus", "Adjust via bottom dial. Support varies by camera."),
            HelpItem(android.R.drawable.ic_menu_sort_by_size, "WB/Filter", "Choose white balance in the bottom bar. Find filters and stabilization under Image."),
            HelpItem(android.R.drawable.ic_menu_preferences, "Language", "Switch interface language (中文/English/Auto)."),
        )

        val note = if (isZh)
            "\n推流时可调码率、帧率、关键帧间隔和相机参数。切换帧率或增大关键帧间隔可能短暂停顿。更改镜头、分辨率、HDR 或网络设置前请先停止推流。"
        else
            "\nAdjust bitrate, FPS, GOP and image controls during playback. Changing FPS or increasing GOP may briefly pause video. Stop streaming before changing cameras, resolution, HDR or network settings."

        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = items.size
            override fun getItem(pos: Int) = items[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val item = items[pos]
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 12, 0, 12)
                    gravity = Gravity.CENTER_VERTICAL
                }
                ImageView(activity).apply {
                    setImageResource(item.iconRes)
                    val sz = (24 * activity.resources.displayMetrics.density).toInt()
                    layoutParams = LinearLayout.LayoutParams(sz, sz)
                    setColorFilter(Color.WHITE)
                }.also { row.addView(it) }
                TextView(activity).apply {
                    text = "${item.title} — ${item.desc}"
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setPadding((10 * activity.resources.displayMetrics.density).toInt(), 0, 0, 0)
                }.also { row.addView(it) }
                return row
            }
        }

        val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val build = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)
        val version = activity.getString(R.string.help_version, info.versionName ?: "?", build)
        val about = TextView(activity).apply {
            val gap = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, gap, 0, gap)
            setTextColor(Color.WHITE)
            setLinkTextColor(activity.getColor(R.color.text_accent))
            textSize = 13f
            val url = "https://github.com/void-soul/rtsp-camera"
            text = android.text.SpannableString("$version\n$url").apply {
                setSpan(android.text.style.UnderlineSpan(),version.length+1,length,0)
                setSpan(android.text.style.ForegroundColorSpan(activity.getColor(R.color.text_accent)),version.length+1,length,0)
            }
            setOnClickListener {
                if (cameraManager.isStreaming || cameraManager.streamManager?.finishingMovie == true) copyUrl(url)
                else runCatching { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                    .onFailure { copyUrl(url) }
            }
        }
        val listView = ListView(activity).apply {
            addHeaderView(about, null, false)
            this.adapter = adapter
            choiceMode = ListView.CHOICE_MODE_NONE
            setPadding(24, 0, 24, 0)
            dividerHeight = 0
        }

        val noteView = TextView(activity).apply {
            text = note
            setTextColor(Color.parseColor("#FFD700"))
            textSize = 11f
            setPadding(36, 16, 36, 24)
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#222222"))
            addView(listView)
            addView(noteView)
        }

        AlertDialog.Builder(activity)
            .setTitle(if (isZh) "参数说明" else "Parameter Help")
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ==================== UI state ====================

    fun layoutCameraControls() {
        val narrow = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        val bar = layoutTopControls as LinearLayout
        bar.orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER
        val address = bar.findViewById<View>(R.id.cameraAddressContainer)
        val gap = if (narrow) (5 * activity.resources.displayMetrics.density).toInt() else 0
        address.layoutParams = (address.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (narrow) LinearLayout.LayoutParams.MATCH_PARENT else 0
            weight = if (narrow) 0f else 1f
            topMargin = gap
            bottomMargin = gap
        }
    }

    fun updateResolutionLabel() {
        tvResolution.text = "${cameraManager.outputWidth}x${cameraManager.outputHeight}"
    }

    fun refreshSettingsUI() {
        updateResolutionLabel()
        tvBitrate.text = bitrateLabel()
        tvFps.text = "${settingsManager.fps} FPS"
        updatePreviewState(); updateTogglesUI(); applyCapabilityUI()
    }

    private fun exposureLabel() = cameraManager.exposureIndex.let { if (it > 0) "+$it" else "$it" }

    fun updateCameraControls() {
        updateCaptureLabels()
        tvZoomValue.text = "%.2fx".format(cameraManager.zoomRatio)
        tvWbValue.text = whiteBalances().entries.firstOrNull { it.value == cameraManager.currentWbMode }?.key
        val focus = cameraManager.currentFocusDistance
        tvFocusValue.text = if (!cameraManager.isManualFocus) "AF" else if (focus <= 0f) "∞" else "%.2fm".format(1f / focus)
        tvExpValue.text = exposureLabel()
        updateTogglesUI()
    }

    fun updateLensLabel() {
        val current = cameraManager.selectedLens
        val name = activity.getString(current?.kind?.label ?: R.string.camera_label)
        val active = cameraManager.activePhysical
        val label = when {
            cameraManager.changingLens -> "…"
            current?.kind == LensKind.AUTO && active != null -> "A · " + activity.getString(active.kind.label)
            current?.logicalZoom != null && active != null -> activity.getString(active.kind.label)
            else -> name
        }
        btnFlip.text = "$label ▾"
        btnFlip.contentDescription = activity.getString(R.string.camera_label) + " · " + label
        btnFlip.isEnabled = cameraManager.lensOptions.size > 1 && !cameraManager.changingLens
        btnFlip.alpha = if (btnFlip.isEnabled) 1f else 0.45f
    }

    fun showLensMenu() {
        deactivateDial()
        val popup = PopupMenu(activity, btnFlip)
        val options = cameraManager.lensOptions
        options.forEach { lens ->
            val name = activity.getString(lens.kind.label)
            val focal = lens.mm?.takeIf { lens.kind != LensKind.AUTO }?.let { " · ${Math.round(it)} mm" }.orEmpty()
            val suffix = if (options.count { it.kind == lens.kind } > 1) " #${lens.physicalId ?: lens.logicalId}" else ""
            val enabled = cameraManager.canSelect(lens)
            val details = if (enabled) focal + lens.logicalZoom?.let { " · ${it}×" }.orEmpty()
                else " · " + activity.getString(R.string.lens_incompatible, settingsManager.resolution, settingsManager.fps)
            popup.menu.add(name + suffix + details).apply {
                isCheckable = true
                isChecked = lens == cameraManager.selectedLens
                isEnabled = enabled
                setOnMenuItemClickListener { cameraManager.selectLens(lens); true }
            }
        }
        popup.show()
    }

    fun applyCapabilityUI() {
        updateLensLabel()
        updateCameraControls()
        val caps = cameraManager.getCameraCaps()

        // EV Button
        val evLayout = activity.findViewById<View>(R.id.btnParamExpLayout)
        if (evLayout != null) {
            val supportsEv = caps != null && caps.minEv < caps.maxEv && (settingsManager.shutter == 0 || caps.priority)
            evLayout.alpha = if (supportsEv) 1.0f else 0.35f
            evLayout.isEnabled = supportsEv
        }

        // Zoom Button
        val zoomLayout = activity.findViewById<View>(R.id.btnParamZoomLayout)
        if (zoomLayout != null) {
            val supportsZoom = caps != null && caps.minZoom < caps.maxZoom
            zoomLayout.alpha = if (supportsZoom) 1.0f else 0.35f
            zoomLayout.isEnabled = supportsZoom
        }

        // Focus Button
        val focusLayout = activity.findViewById<View>(R.id.btnParamFocusLayout)
        if (focusLayout != null) {
            focusLayout.isEnabled = caps?.supportsManualFocus == true
            focusLayout.alpha = if (focusLayout.isEnabled) 1.0f else 0.35f
        }

        if (caps == null) return
        val s = settingsManager
        if (callback?.isStreaming() != true) {
            val oldSize = s.resolution
            val oldFps = s.fps
            val oldHdr = s.hdr
            if (s.hdr && !caps.encoderSupports(s.resolution, s.fps, true, true)) s.hdr = false
            // A temporary turn must not overwrite the saved sensor format because
            // an encoder cannot handle its transposed dimensions or frame rate.
            val preserveFormat = cameraManager.orientation.portrait && s.fps in caps.rates(s.resolution)
            if (!preserveFormat && cameraManager.rates().isEmpty()) {
                val fallback = listOf("1920x1080", "1280x720", "640x480")
                    .firstOrNull { cameraManager.rates(it).isNotEmpty() }
                if (fallback != null) s.resolution = fallback
            }
            val fps = if (preserveFormat) s.fps else CapturePolicy.fallback(cameraManager.rates(), s.fps)
            if (fps != null && fps != s.fps) s.fps = fps
            if (oldSize != s.resolution || oldFps != s.fps || oldHdr != s.hdr) {
                Toast.makeText(activity, activity.getString(R.string.camera_adjusted, s.resolution, s.fps) +
                    (if (s.hdr) " HLG" else " SDR"), Toast.LENGTH_LONG).show()
            }
            updateResolutionLabel()
            tvFps.text = "${s.fps} FPS"
            applyAutoProfile()
        }
    }

    fun updateCenterStatus() {
        tvCenterUrl.text = tvStreamUrl.text; tvCenterClient.text = tvClientIp.text
    }

    fun updatePreviewState() {
        val visible = settingsManager.previewEnabled && cameraManager.previewAvailable
        surfaceView.visibility = if (visible) View.VISIBLE else View.GONE
        horizon.visibility = if (visible && isUiVisible && settingsManager.horizon) View.VISIBLE else View.GONE
        horizon.sample(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
        layoutCenterStatus.visibility = if (!visible) View.VISIBLE else View.GONE
    }

    fun sampleHorizon(active: Boolean) = horizon.sample(active)

    fun updateTogglesUI() {
        val activeColor = Color.parseColor("#FFD700"); val inactiveColor = Color.parseColor("#B3FFFFFF")
        val disabledAlpha = 0.35f
        btnAudio.contentDescription = activity.tr("麦克风", "Microphone")
        btnPreview.contentDescription = activity.tr("本机预览", "Local preview")
        btnAudio.setImageResource(if (settingsManager.audioEnabled) R.drawable.ic_mic else R.drawable.ic_mic_off)
        btnAudio.setColorFilter(if (settingsManager.audioEnabled) activeColor else inactiveColor)
        btnPreview.setImageResource(if (settingsManager.previewEnabled) R.drawable.ic_eye else R.drawable.ic_eye_off)
        btnPreview.setColorFilter(if (settingsManager.previewEnabled) activeColor else inactiveColor)
        btnSettings.setColorFilter(if (cameraManager.isTorchOn) activeColor else inactiveColor)
        val isStreaming = callback?.isStreaming() == true
        btnSettings.alpha = 1f
        btnSettings.isEnabled = true
        btnAudio.isEnabled = !isStreaming
        btnAudio.alpha = if (isStreaming) disabledAlpha else 1f
        updateLensLabel()
        tvResolution.alpha = if (isStreaming) disabledAlpha else 1f
        tvResolution.isEnabled = !isStreaming
        tvFps.alpha = if (isStreaming && settingsManager.recordToDisk) disabledAlpha else 1f
        tvBitrate.alpha = tvFps.alpha
        tvWbValue.setTextColor(if (cameraManager.currentWbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO) activeColor else Color.parseColor("#FFD700"))
        updatePerfMonitorUI()
    }

    fun togglePerfMonitor() {
        settingsManager.perfMonitorEnabled = !settingsManager.perfMonitorEnabled
        updatePerfMonitorUI()
        (activity as? MainActivity)?.updatePerfMonitorPolling()
    }

    fun updatePerfMonitorUI() {
        if (::layoutPerfMonitor.isInitialized) {
            layoutPerfMonitor.visibility = if (settingsManager.perfMonitorEnabled && isUiVisible) View.VISIBLE else View.GONE
        }
    }

    fun updatePerfData(
        net: String, cpu: String, mem: String,
        isStreaming: Boolean,
        sent: Long = 0, dropped: Long = 0,
        queueSize: Int = 0, queueCap: Int = 5,
        fps: Double = 0.0, loss: Double = 0.0,
        abr: Double = 0.0, targetAbr: Int = 0,
        sentMbps: Double = 0.0, latencyMs: Double = -1.0,
        gaps: Long = 0, failed: Long = 0, remote: Boolean = false
    ) {
        if (::tvPerfNetwork.isInitialized && ::tvPerfCpu.isInitialized && ::tvPerfMemory.isInitialized) {
            tvPerfNetwork.text = net
            tvPerfCpu.text = cpu
            tvPerfMemory.text = mem
        }

        if (::tvPerfAbrLoss.isInitialized && ::tvPerfFpsQueue.isInitialized && ::tvPerfFrames.isInitialized) {
            if (isStreaming) {
                tvPerfAbrLoss.visibility = View.VISIBLE
                tvPerfFpsQueue.visibility = View.VISIBLE
                tvPerfFrames.visibility = View.VISIBLE
                tvPerfRtp.visibility = View.VISIBLE

                if (settingsManager.recordToDisk) {
                    tvPerfAbrLoss.text = String.format(java.util.Locale.US, "MP4: %.1f Mbps", sentMbps)
                    tvPerfFpsQueue.text = String.format(java.util.Locale.US, "FPS: %.1f/%d", fps, settingsManager.fps)
                    tvPerfRtp.visibility = View.GONE
                    tvPerfFrames.visibility = View.GONE
                    return
                }
                val mode = if (settingsManager.adaptiveBitrate) "ABR" else "TARGET"
                val lossText = if (loss < 0) "--" else String.format(java.util.Locale.US, "%.1f%%", loss)
                tvPerfAbrLoss.text = String.format(java.util.Locale.US, "%s: %.1f/%d Mbps | Loss: %s", mode, abr, targetAbr, lossText)
                tvPerfRtp.text = String.format(java.util.Locale.US, "RTP: %.1f Mbps | TX: %s", sentMbps,
                    if (latencyMs < 0) "--" else String.format(java.util.Locale.US, "%.0f ms", latencyMs))
                tvPerfFpsQueue.text = String.format(java.util.Locale.US, "FPS: %.1f/%d | Buf: %d/%d", fps, settingsManager.fps, queueSize, queueCap)
                
                val preview = if (remote) " | P" else ""
                tvPerfFrames.text = "Sent: $sent | Drop Q/TX: ${dropped - failed}/$failed | Gap≈$gaps$preview"
            } else {
                tvPerfAbrLoss.visibility = View.GONE
                tvPerfFpsQueue.visibility = View.GONE
                tvPerfFrames.visibility = View.GONE
                tvPerfRtp.visibility = View.GONE
            }
        }
    }

    fun updateRtspAddress() {
        val stream = cameraManager.streamManager
        if (settingsManager.recordToDisk) {
            val space = movieSpace?.let { activity.getString(R.string.disk_free, it.free / 1e9, it.total / 1e9) }
                ?: activity.getString(R.string.disk_unknown)
            tvStreamUrl.text = when {
                stream?.finishingMovie == true -> activity.getString(R.string.disk_finishing)
                callback?.isStarting() == true -> activity.getString(R.string.disk_starting)
                stream?.recording == true -> "● REC #${stream.moviePart} · $space"
                else -> "MP4 · $space · " + folderName()
            }
            return
        }
        tvStreamUrl.text = if (callback?.isStarting() == true) activity.getString(R.string.stream_starting)
        else urls().firstOrNull() ?: "rtsp://${Utils.getIPAddress(activity)}:${settingsManager.rtspPort}${settingsManager.rtspPath}"
    }

    /** The client picks the transport: null shows "Auto" until it has, then "UDP" or "TCP". */
    fun updateTransportLabel(transport: String?) {
        val color = when (transport) {
            "UDP" -> "#0A84FF"
            "TCP" -> "#D9660A"
            else -> "#48484A"
        }
        val tint = android.content.res.ColorStateList.valueOf(Color.parseColor(color))
        for (badge in listOf(tvTransport, tvCenterTransport)) {
            badge.text = if (settingsManager.recordToDisk) "MP4" else transport ?: activity.getString(R.string.transport_auto)
            badge.backgroundTintList = tint
        }
    }

    fun copyRtspAddress() {
        if (callback?.isStarting() == true) return
        copyUrl(tvStreamUrl.text.toString())
    }

    private fun copyUrl(url: String) {
        if (url.isBlank()) return
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("RTSP URL", url))
        Toast.makeText(activity, url, Toast.LENGTH_SHORT).show()
    }

    // ==================== Alert border animation ====================

    private var alertBorderAnimator: ValueAnimator? = null

    fun isAlertActive(): Boolean {
        return alertBorderAnimator?.isRunning == true
    }

    /**
     * 启动红色边框闪烁报警（客户端断开时调用）。
     * 已运行时重复调用不会产生多个动画。
     */
    fun startAlertBorder() {
        if (alertBorderAnimator?.isRunning == true) return
        (activity as? MainActivity)?.wakeUpScreen()
        val view = viewAlertBorder
        view.visibility = View.VISIBLE
        view.alpha = 1f

        alertBorderAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 800
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { anim ->
                val fraction = anim.animatedFraction
                // Fast pulse: sharp flash, slow fade
                val alpha = if (fraction < 0.3f) {
                    1f - fraction / 0.3f * 0.6f  // 1.0 → 0.4 quick fade
                } else {
                    0.4f + (fraction - 0.3f) / 0.7f * 0.6f  // 0.4 → 1.0 slow rise
                }
                view.alpha = alpha
            }
        }.also { it.start() }
    }

    /**
     * 停止红色边框闪烁报警（客户端重连时调用）。
     */
    fun stopAlertBorder() {
        alertBorderAnimator?.cancel()
        alertBorderAnimator = null
        viewAlertBorder.alpha = 1f
        viewAlertBorder.visibility = View.GONE
        (activity as? MainActivity)?.resetDimTimer()
    }

    fun updateFab(streaming: Boolean) {
        // Idle: red dot (start). Streaming: red rounded square (stop).
        fabAction.setImageDrawable(null)
        fabAction.setBackgroundResource(if (streaming) R.drawable.ic_shutter_stop else R.drawable.ic_shutter_pro)
        fabAction.isEnabled = cameraManager.streamManager?.finishingMovie != true
        fabAction.contentDescription = activity.getString(if (settingsManager.recordToDisk) {
            if (streaming) R.string.disk_stop else R.string.disk_start
        } else if (streaming) R.string.action_stop_stream else R.string.action_start_stream)
        updateLensLabel()
        tvResolution.isEnabled = !streaming; tvBitrate.isEnabled = !streaming || !settingsManager.recordToDisk; tvFps.isEnabled = !streaming || !settingsManager.recordToDisk
        updateTogglesUI()
    }

    fun toggleUI() {
        if (activeDialType != null) { deactivateDial(); return }
        isUiVisible = !isUiVisible
        val v = if (isUiVisible) View.VISIBLE else View.GONE
        layoutBottomControls.visibility = v; layoutTopControls.visibility = v; fabAction.visibility = v
        updatePreviewState()
        updatePerfMonitorUI()
        updateSyncBadge()
        (activity as? MainActivity)?.let {
            it.shootingTools.setUiVisible(isUiVisible)
            if (settingsManager.perfMonitorEnabled) it.updatePerfMonitorPolling()
        }
        if (!isUiVisible) rulerWheel.visibility = View.GONE
    }

    fun setFullScreen() {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val controller = androidx.core.view.WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.statusBars() or androidx.core.view.WindowInsetsCompat.Type.navigationBars())
        controller.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
            activity.window.attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
}

internal fun android.view.Menu.option(text: String, selected: Boolean? = null, enabled: Boolean = true, action: () -> Unit) {
    add(text).apply {
        isEnabled = enabled
        if (selected != null) { isCheckable = true; isChecked = selected }
        setOnMenuItemClickListener { action(); true }
    }
}
