package com.gld.rtsp_camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner

class StreamManager(
    private val activity: Activity,
    private val settingsManager: SettingsManager,
    private val videoProvider: H264FrameProvider,
    private val audioProvider: AudioFrameProvider,
    private val cameraManager: CameraManager
) {
    private val tag = "StreamManager"

    @Volatile private var videoEncoder: H264Encoder? = null
    @Volatile private var h265Encoder: H265Encoder? = null
    private var audioEncoder: AudioEncoder? = null
    private var audioActive = false

    // Encoder target: user bitrate, lowered by packet loss and heat (used from several threads)
    private val bitrate = BitrateController()
    private var appliedBitrate = 0

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            tick()
            if (cameraManager.isStreaming) handler.postDelayed(this, 1000)
        }
    }

    // Health check state, main thread only
    private var thermal = ThermalPolicy()
    private var lastTick = 0.0
    private var lastEncoded = 0L
    private var slowSince: Double? = null
    private var silentTicks = 0
    private var attemptedRecovery = false

    // The current session may buffer through network stalls (synchronized TCP recording)
    @Volatile private var wantsRecoveryWindow = false
    @Volatile private var memoryPressureUntil = 0.0

    @Volatile private var rtspserver: SimpleRTSPServer? = null

    // Senders are replaced from the RTSP session thread and stopped from the UI thread
    private val senderLock = Any()
    @Volatile private var videoSender: RTPSender? = null
    @Volatile private var audioSender: AudioRTPSender? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var activeCodec: String = "h264"
    /** From the latest receiver report; negative until one arrives. */
    @Volatile
    private var lastLossPercent = -1.0

    val streamStartPtsUs = java.util.concurrent.atomic.AtomicLong(-1L)

    var callback: Callback? = null

    interface Callback {
        fun onClientIpChanged(ip: String?)
        fun onStreamingChanged(streaming: Boolean)
        fun onTransportNegotiated(transport: String)
        /** A user-visible failure (encoder could not start, port in use, ...). Called on the UI thread. */
        fun onStreamError(message: String)
        /** Ongoing conditions that hurt the stream (heat, low battery, slow capture); null when none. */
        fun onWarning(message: String?)
    }

    fun isStreaming(): Boolean = cameraManager.isStreaming

    fun getSentFrames(): Long = videoSender?.totalSentFrames ?: 0L
    fun getDroppedFrames(): Long = videoProvider.totalDroppedFrames
    fun getQueueSize(): Int = videoProvider.getFilledQueueSize()
    fun getQueueCapacity(): Int = videoProvider.getQueueCapacity()
    fun getPushFps(): Double = videoSender?.currentFps ?: 0.0
    fun getLossPercent(): Double = lastLossPercent
    /** Encoder target and user bitrate in Mbps. */
    fun getAbrBitrate(): Pair<Double, Int> = Pair(bitrate.target / 1e6, settingsManager.bitrate)
    /** Video RTP rate actually sent, in Mbps. */
    fun getSentMbps(): Double = (videoSender?.currentBitrateBps ?: 0L) / 1e6
    /** Capture to socket write in ms; negative when unknown. */
    fun getLatencyMs(): Double = videoSender?.latencyMs ?: -1.0

    fun getActiveCodecName(): String {
        return if (cameraManager.isStreaming) {
            if (activeCodec == "h265") "H.265" else "H.264"
        } else {
            settingsManager.videoCodec.uppercase()
        }
    }

    fun getEncoderSurface(): android.view.Surface? {
        return videoEncoder?.getInputSurface() ?: h265Encoder?.getInputSurface()
    }

    private fun requestEncoderSyncFrame() {
        videoEncoder?.requestSyncFrame() ?: h265Encoder?.requestSyncFrame()
    }

    @Synchronized
    private fun applyBitrate() {
        val target = bitrate.target
        if (target <= 0 || target == appliedBitrate) return
        appliedBitrate = target
        Log.d(tag, "Encoder target: ${target / 1000} kbps")
        videoEncoder?.updateBitrate(target) ?: h265Encoder?.updateBitrate(target)
    }

    /** User bitrate or a fresh encoder: start again from the full rate. */
    private fun resetBitrate() {
        val user = settingsManager.bitrate * 1_000_000
        bitrate.reset(user, settingsManager.adaptiveBitrate, SystemClock.elapsedRealtime())
        applyBitrate()
    }

    private fun reportError(message: String) {
        Log.e(tag, message)
        activity.runOnUiThread { callback?.onStreamError(message) }
    }

    fun startAll() {
        if (cameraManager.isStreaming) return
        if (currentHeat() == Heat.CRITICAL) {
            reportError(activity.getString(R.string.overheated))
            return
        }
        val bindAddress = settingsManager.bindAddress.ifEmpty { null }
        if (bindAddress != null && Utils.addresses().none { it.second == bindAddress }) {
            reportError(activity.getString(R.string.bind_missing, bindAddress))
            return
        }
        videoProvider.resetStats()
        videoProvider.setConsumerActive(false) // nothing to queue until a client plays
        lastLossPercent = -1.0
        cameraManager.isStreaming = true
        acquireLocks()

        val (w, h) = cameraManager.getActualVideoDimensions()
        val width = if (w >= 100) w else settingsManager.getWidth()
        val height = if (h >= 100) h else settingsManager.getHeight()
        Log.d(tag, "Starting encoder: ${width}x${height} (actual=${w}x${h}, target=${settingsManager.getWidth()}x${settingsManager.getHeight()})")

        videoProvider.prepare()
        videoProvider.keyframeRequester = { requestEncoderSyncFrame() }
        // Try H.265 first if configured, fall back to H.264
        var encoderStarted = false
        if (settingsManager.videoCodec == "h265") {
            encoderStarted = startEncoder("h265", width, height)
            if (!encoderStarted) Log.w(tag, "H.265 unavailable, falling back to H.264")
        }
        if (!encoderStarted) encoderStarted = startEncoder("h264", width, height)
        appliedBitrate = settingsManager.bitrate * 1_000_000
        cameraManager.encoderWidth = width
        cameraManager.encoderHeight = height
        if (!encoderStarted) {
            stopAll()
            reportError(activity.getString(R.string.encoder_failed))
            return
        }

        val audioPermission = androidx.core.content.ContextCompat.checkSelfPermission(
            activity,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        audioActive = settingsManager.audioEnabled && audioPermission

        if (audioActive) { audioEncoder = AudioEncoder(audioProvider); audioEncoder?.start() }

        val server = SimpleRTSPServer(settingsManager.rtspPort, settingsManager.rtspPath, videoProvider, audioProvider, audioActive, activeCodec,
            bindAddress, if (SyncService.enabled) SyncService.cameraID else null)
        server.onPacketLoss = { onReceiverReport(it) }
        server.setStreamingCallbacks(
            start = {},
            stop = {
                // Client disconnected — stop all senders so resources are released
                stopSenders()
            },
            clientChange = { ip ->
                activity.runOnUiThread {
                    callback?.onClientIpChanged(ip)
                    updateServiceNotification(ip)
                }
            }
        )
        server.setTransportCallback { transport -> activity.runOnUiThread { callback?.onTransportNegotiated(transport) } }
        server.setErrorCallback { msg ->
            activity.runOnUiThread {
                if (rtspserver === server) {
                    stopAll()
                    callback?.onStreamError(activity.getString(R.string.server_failed, msg))
                }
            }
        }
        server.setSessionCallback { addr, vPort, aPort, vSocket, aSocket, vRtcpSocket, aRtcpSocket, tcpOutput, videoTcpCh, audioTcpCh ->
            startSenders(server, addr, vPort, aPort, vSocket, aSocket, vRtcpSocket, aRtcpSocket, tcpOutput, videoTcpCh, audioTcpCh)
        }
        rtspserver = server
        server.start()
        cameraManager.bindCameraUseCases()
        startForegroundService()
        startTicker()
        callback?.onStreamingChanged(true)
    }

    /** Starts an encoder for [codec] at the user's bitrate; false if the phone cannot. */
    private fun startEncoder(codec: String, width: Int, height: Int): Boolean {
        val sm = settingsManager
        if (codec == "h265") {
            val enc = H265Encoder(width, height, sm.bitrate, sm.fps, sm.gop, videoProvider)
            if (!enc.start()) { enc.release(); return false }
            h265Encoder = enc
        } else {
            val enc = H264Encoder(width, height, sm.bitrate, sm.fps, sm.gop, videoProvider)
            if (!enc.start()) { enc.release(); return false }
            videoEncoder = enc
        }
        activeCodec = codec
        return true
    }

    private fun startSenders(
        server: SimpleRTSPServer,
        addr: java.net.InetAddress, vPort: Int, aPort: Int,
        vSocket: java.net.DatagramSocket?, aSocket: java.net.DatagramSocket?,
        vRtcpSocket: java.net.DatagramSocket?, aRtcpSocket: java.net.DatagramSocket?,
        tcpOutput: java.io.OutputStream?, videoTcpCh: Int, audioTcpCh: Int
    ) {
        synchronized(senderLock) {
            if (!cameraManager.isStreaming || rtspserver !== server) {
                // Stream was stopped while the client was negotiating: release the sockets
                listOf(vSocket, aSocket, vRtcpSocket, aRtcpSocket).forEach { try { it?.close() } catch (_: Exception) {} }
                return
            }
            videoSender?.stop()
            audioSender?.stop()
            // Start with a keyframe and no older audio: seconds of old audio would set the shared
            // start PTS and break A/V sync.
            wantsRecoveryWindow = tcpOutput != null && SyncService.enabled
            updateRecoveryWindow()
            videoProvider.setConsumerActive(true)
            audioProvider.clear()
            streamStartPtsUs.set(-1L)
            lastLossPercent = -1.0
            SyncClock.setLive(true)
            val captureTime = SyncService.enabled
            val cname = java.util.UUID.randomUUID().toString()

            val vs = if (tcpOutput != null) {
                RTPSender(addr, 0, videoProvider, tcpOutputStream = tcpOutput, tcpChannel = videoTcpCh, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs, cname = cname, captureTime = captureTime)
            } else {
                RTPSender(addr, vPort, videoProvider, vSocket, rtcpSocket = vRtcpSocket, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs, cname = cname, captureTime = captureTime)
            }
            vs.setFramerate(settingsManager.fps)
            vs.onClientActivity = { server.markClientAlive() }
            vs.setPacketLossCallback { onReceiverReport(it) }
            resetBitrate()
            videoSender = vs
            Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                try { vs.start() } catch (e: Exception) { Log.e(tag, "Video sender error", e) }
            }.apply { name = "VideoRTPSender" }.start()
            requestEncoderSyncFrame()

            val asender = if (!audioActive) {
                null
            } else if (tcpOutput != null) {
                if (audioTcpCh < 0) null
                else AudioRTPSender(addr, 0, audioProvider, tcpOutputStream = tcpOutput, tcpChannel = audioTcpCh, streamStartPtsUs = streamStartPtsUs, cname = cname)
            } else if (aPort > 0) {
                AudioRTPSender(addr, aPort, audioProvider, aSocket, rtcpSocket = aRtcpSocket, streamStartPtsUs = streamStartPtsUs, cname = cname)
            } else {
                null
            }
            if (asender == null) {
                // Audio track not set up by this client: release its sockets
                try { aSocket?.close() } catch (_: Exception) {}
                try { aRtcpSocket?.close() } catch (_: Exception) {}
            }
            audioSender = asender
            asender?.let {
                Thread {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                    try { it.start() } catch (e: Exception) { Log.e(tag, "Audio sender error", e) }
                }.apply { name = "AudioRTPSender" }.start()
            }
        }
    }

    private fun stopSenders() {
        synchronized(senderLock) {
            videoSender?.stop(); videoSender = null
            audioSender?.stop(); audioSender = null
            wantsRecoveryWindow = false
            updateRecoveryWindow()
            videoProvider.setConsumerActive(false)
            SyncClock.setLive(false)
        }
    }

    fun stopAll() {
        val wasStreaming = cameraManager.isStreaming
        cameraManager.isStreaming = false
        handler.removeCallbacks(ticker)
        lastLossPercent = -1.0
        cameraManager.bindCameraUseCases()
        releaseLocks()
        stopForegroundService()
        val server = rtspserver
        rtspserver = null
        server?.stop()
        stopSenders()
        videoEncoder?.release(); videoEncoder = null
        h265Encoder?.release(); h265Encoder = null
        audioEncoder?.stop(); audioEncoder = null
        audioProvider.clear()
        callback?.onWarning(null)
        if (wasStreaming) callback?.onStreamingChanged(false)
    }

    /** RTCP Receiver Report, over UDP or TCP. [fractionLost] is 0-255, where 255 = 100% loss. */
    private fun onReceiverReport(fractionLost: Int) {
        lastLossPercent = fractionLost / 2.56
        bitrate.onReport(fractionLost, SystemClock.elapsedRealtime())
        applyBitrate()
    }

    private fun updateRecoveryWindow() {
        val recover = wantsRecoveryWindow && now() >= memoryPressureUntil
        videoProvider.setRecoveryWindow(if (recover) settingsManager.fps * 2 else 0)
        audioProvider.limit = if (recover) 87 else 12
    }

    /** The system is short of memory: drop queued frames and keep the queues short for a while. */
    fun onMemoryPressure() {
        if (!cameraManager.isStreaming) return
        Log.w(tag, "Memory pressure: dropping queued frames")
        memoryPressureUntil = now() + 15
        updateRecoveryWindow()
        videoProvider.discardPending()
        audioProvider.clear()
    }

    private fun updateServiceNotification(clientIp: String?) {
        if (!cameraManager.isStreaming) return
        val url = "rtsp://${Utils.getIPAddress(activity)}:${settingsManager.rtspPort}${settingsManager.rtspPath}"
        try {
            activity.startService(Intent(activity, StreamService::class.java).apply {
                action = StreamService.ACTION_UPDATE
                putExtra(StreamService.EXTRA_URL, url)
                putExtra(StreamService.EXTRA_CLIENT, clientIp ?: "")
                putExtra(StreamService.EXTRA_AUDIO, audioActive)
            })
        } catch (e: Exception) { Log.w(tag, "Notification update failed: ${e.message}") }
    }

    private fun startForegroundService() {
        // The notification's Stop action comes back here so the whole pipeline stops,
        // not just the service.
        StreamService.stopListener = { activity.runOnUiThread { stopAll() } }
        val intent = Intent(activity, StreamService::class.java).apply {
            putExtra(StreamService.EXTRA_AUDIO, audioActive)
            putExtra(StreamService.EXTRA_URL, "rtsp://${Utils.getIPAddress(activity)}:${settingsManager.rtspPort}${settingsManager.rtspPath}")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                activity.startForegroundService(intent)
            } else {
                activity.startService(intent)
            }
        } catch (e: Exception) {
            // Streaming still works while the app is in the foreground
            Log.w(tag, "Could not start foreground service: ${e.message}")
        }
    }

    private fun stopForegroundService() {
        StreamService.stopListener = null
        activity.stopService(Intent(activity, StreamService::class.java))
    }

    fun requestSyncFrame() {
        requestEncoderSyncFrame()
    }

    /** User changed the bitrate or switched ABR on or off. */
    fun updateBitrate() {
        if (cameraManager.isStreaming) resetBitrate()
    }

    // ==================== Health check (once per second while streaming) ====================

    private fun now(): Double = SystemClock.elapsedRealtime() / 1000.0

    private fun currentHeat(): Heat {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return Heat.NORMAL
        return try {
            ThermalPolicy.heatFor((activity.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus)
        } catch (e: Exception) { Heat.NORMAL }
    }

    private fun startTicker() {
        thermal = ThermalPolicy()
        bitrate.setThermal(1.0)
        resetBitrate()
        lastTick = now()
        lastEncoded = 0L
        slowSince = null
        silentTicks = 0
        attemptedRecovery = false
        memoryPressureUntil = 0.0
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000)
    }

    private fun tick() {
        if (!cameraManager.isStreaming) return
        val now = now()
        val encoded = videoProvider.totalEncodedFrames
        val fps = (encoded - lastEncoded) / maxOf(0.001, now - lastTick)
        val delivered = encoded != lastEncoded
        lastTick = now
        lastEncoded = encoded

        // CameraX stops the camera while the app is in the background; that is not a fault
        val foreground = (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false
        slowSince = if (foreground && fps < settingsManager.fps * 0.9) slowSince ?: now else null
        val slow = slowSince?.let { now - it >= 4 } ?: false

        val heat = currentHeat()
        thermal.update(heat, slow, now)
        if (heat == Heat.CRITICAL) {
            stopAll()
            reportError(activity.getString(R.string.overheated))
            return
        }
        bitrate.setThermal(thermal.factor)
        applyBitrate()
        if (memoryPressureUntil > 0 && now >= memoryPressureUntil) {
            memoryPressureUntil = 0.0
            updateRecoveryWindow()
        }

        // Some encoders go silent without an error. Restart once per outage; the first frame
        // may take longer because the camera is still opening.
        if (delivered) attemptedRecovery = false
        silentTicks = if (delivered || !foreground) 0 else silentTicks + 1
        if (silentTicks >= (if (encoded == 0L) 10 else 4) && !attemptedRecovery) {
            attemptedRecovery = true
            restartEncoder()
            if (!cameraManager.isStreaming) return
        }

        callback?.onWarning(warnings(heat, slow))
    }

    /** Replace a stuck encoder. The client stays connected and continues at the new keyframe. */
    private fun restartEncoder() {
        Log.w(tag, "No encoded video, restarting the encoder")
        cameraManager.unbind()
        videoEncoder?.release(); videoEncoder = null
        h265Encoder?.release(); h265Encoder = null
        videoProvider.discardPending()
        // The client was told the codec, so it has to stay the same
        if (!startEncoder(activeCodec, cameraManager.encoderWidth, cameraManager.encoderHeight)) {
            stopAll()
            reportError(activity.getString(R.string.encoder_failed))
            return
        }
        videoSender?.resetSPSPPS()
        synchronized(this) { appliedBitrate = settingsManager.bitrate * 1_000_000 }
        applyBitrate()
        cameraManager.bindCameraUseCases()
    }

    private fun warnings(heat: Heat, slow: Boolean): String? {
        val list = ArrayList<String>()
        if (thermal.factor < 1.0) {
            list.add(activity.getString(R.string.thermal_throttle, (settingsManager.bitrate * thermal.factor).toInt().coerceAtLeast(1)))
        } else if (heat == Heat.SERIOUS) {
            list.add(activity.getString(R.string.warn_hot))
        }
        if (slow) list.add(activity.getString(R.string.warn_low_fps))
        if (memoryPressureUntil > 0) list.add(activity.getString(R.string.warn_memory))
        try {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isPowerSaveMode) list.add(activity.getString(R.string.warn_power_save))
            val battery = activity.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (level in 1..20 && !battery.isCharging) list.add(activity.getString(R.string.warn_battery, level))
        } catch (_: Exception) {}
        return if (list.isEmpty()) null else list.joinToString("  ·  ")
    }

    fun setFramerate(fps: Int) {
        videoSender?.setFramerate(fps)
    }

    @Suppress("DEPRECATION", "WakelockTimeout")
    private fun acquireLocks() {
        // CPU must keep running for the whole stream (no 4h cutoff); released in stopAll()
        try {
            if (wakeLock == null) {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rtsp-camera::stream").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire()
        } catch (e: Exception) { Log.w(tag, "Failed to acquire WakeLock: ${e.message}") }
        // Keep Wi-Fi out of power-save mode, which otherwise adds 100ms+ latency spikes and stalls
        try {
            if (wifiLock == null) {
                val wm = activity.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "rtsp-camera::wifi").apply { setReferenceCounted(false) }
            }
            wifiLock?.acquire()
        } catch (e: Exception) { Log.w(tag, "Failed to acquire WifiLock: ${e.message}") }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) {}
    }
}
