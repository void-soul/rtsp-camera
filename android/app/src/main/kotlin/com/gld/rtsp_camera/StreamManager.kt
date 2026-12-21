package com.gld.rtsp_camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log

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

    // ABR state (touched from the RTCP thread and the UI thread)
    @Volatile private var currentBitrate: Int = 0
    @Volatile private var targetBitrate: Int = 0
    @Volatile private var minBitrate: Int = 1
    @Volatile private var lastLossTime = 0L
    // Share of the user bitrate allowed at the current temperature (1.0 = no limit)
    @Volatile private var thermalFactor = 1.0
    private var thermalListener: Any? = null

    @Volatile private var rtspserver: SimpleRTSPServer? = null

    // Senders are replaced from the RTSP session thread and stopped from the UI thread
    private val senderLock = Any()
    @Volatile private var videoSender: RTPSender? = null
    @Volatile private var audioSender: AudioRTPSender? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var activeCodec: String = "h264"
    @Volatile
    private var lastLossPercent = 0.0

    val streamStartPtsUs = java.util.concurrent.atomic.AtomicLong(-1L)

    var callback: Callback? = null

    interface Callback {
        fun onClientIpChanged(ip: String?)
        fun onStreamingChanged(streaming: Boolean)
        fun onTransportNegotiated(transport: String)
        /** A user-visible failure (encoder could not start, port in use, ...). Called on the UI thread. */
        fun onStreamError(message: String)
    }

    fun isStreaming(): Boolean = cameraManager.isStreaming

    fun getSentFrames(): Long = videoSender?.totalSentFrames ?: 0L
    fun getDroppedFrames(): Long = videoProvider.totalDroppedFrames
    fun getQueueSize(): Int = videoProvider.getFilledQueueSize()
    fun getQueueCapacity(): Int = videoProvider.getQueueCapacity()
    fun getPushFps(): Double = videoSender?.currentFps ?: 0.0
    fun getLossPercent(): Double = lastLossPercent
    fun getAbrBitrate(): Pair<Int, Int> = Pair(currentBitrate, targetBitrate)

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

    private fun updateEncoderBitrate(mbps: Int) {
        videoEncoder?.updateBitrate(mbps) ?: h265Encoder?.updateBitrate(mbps)
    }

    private fun reportError(message: String) {
        Log.e(tag, message)
        activity.runOnUiThread { callback?.onStreamError(message) }
    }

    fun startAll() {
        if (cameraManager.isStreaming) return
        videoProvider.resetStats()
        lastLossPercent = 0.0
        cameraManager.isStreaming = true
        acquireLocks()

        val (w, h) = cameraManager.getActualVideoDimensions()
        val width = if (w >= 100) w else settingsManager.getWidth()
        val height = if (h >= 100) h else settingsManager.getHeight()
        Log.d(tag, "Starting encoder: ${width}x${height} (actual=${w}x${h}, target=${settingsManager.getWidth()}x${settingsManager.getHeight()})")

        videoProvider.prepare()
        videoProvider.keyframeRequester = { requestEncoderSyncFrame() }
        val codec = settingsManager.videoCodec
        activeCodec = codec

        // Try H.265 first if configured, fall back to H.264
        var encoderStarted = false
        if (codec == "h265") {
            val enc = H265Encoder(width, height, settingsManager.bitrate, settingsManager.fps, settingsManager.gop, videoProvider)
            encoderStarted = enc.start()
            if (encoderStarted) {
                h265Encoder = enc
            } else {
                Log.w(tag, "H.265 unavailable, falling back to H.264")
                enc.release()
            }
        }
        if (!encoderStarted) {
            val enc = H264Encoder(width, height, settingsManager.bitrate, settingsManager.fps, settingsManager.gop, videoProvider)
            encoderStarted = enc.start()
            if (encoderStarted) videoEncoder = enc
            activeCodec = "h264"
        }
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

        val server = SimpleRTSPServer(settingsManager.rtspPort, settingsManager.rtspPath, videoProvider, audioProvider, audioActive, activeCodec)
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
        callback?.onStreamingChanged(true)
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
            // Drop stale frames accumulated before PLAY to avoid initial latency, and audio too,
            // otherwise seconds of old audio set the shared start PTS and break A/V sync.
            videoProvider.clearFilledQueue()
            audioProvider.clear()
            videoSender?.stop()
            audioSender?.stop()
            streamStartPtsUs.set(-1L)

            val vs = if (tcpOutput != null) {
                RTPSender(addr, 0, videoProvider, tcpOutputStream = tcpOutput, tcpChannel = videoTcpCh, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs)
            } else {
                RTPSender(addr, vPort, videoProvider, vSocket, rtcpSocket = vRtcpSocket, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs)
            }
            vs.setFramerate(settingsManager.fps)
            vs.onClientActivity = { server.markClientAlive() }
            setupAbr(vs)
            videoSender = vs
            Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                try { vs.start() } catch (e: Exception) { Log.e(tag, "Video sender error", e) }
            }.apply { name = "VideoRTPSender" }.start()
            requestEncoderSyncFrame()

            val asender = if (!audioActive) {
                null
            } else if (tcpOutput != null) {
                AudioRTPSender(addr, 0, audioProvider, tcpOutputStream = tcpOutput, tcpChannel = audioTcpCh, streamStartPtsUs = streamStartPtsUs)
            } else if (aPort > 0) {
                AudioRTPSender(addr, aPort, audioProvider, aSocket, rtcpSocket = aRtcpSocket, streamStartPtsUs = streamStartPtsUs)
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
        }
    }

    fun stopAll() {
        val wasStreaming = cameraManager.isStreaming
        cameraManager.isStreaming = false
        lastLossPercent = 0.0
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
        if (wasStreaming) callback?.onStreamingChanged(false)
    }

    private fun setupAbr(sender: RTPSender) {
        targetBitrate = settingsManager.bitrate
        minBitrate = maxOf(1, targetBitrate / 5)
        currentBitrate = bitrateCeiling()
        if (currentBitrate < targetBitrate) updateEncoderBitrate(currentBitrate) // already hot
        lastLossTime = 0L
        sender.setPacketLossCallback { fractionLost ->
            // fractionLost: 0-255, where 255 = 100% loss. Called for every RTCP Receiver Report.
            val lossPercent = fractionLost / 2.56
            lastLossPercent = lossPercent
            val now = System.currentTimeMillis()
            if (fractionLost > 12) { // > ~5% loss: reduce bitrate
                val newBr = maxOf(minBitrate, (currentBitrate * 0.75).toInt())
                if (newBr < currentBitrate) {
                    Log.d(tag, "ABR: loss ${"%.1f".format(lossPercent)}%, reducing bitrate $currentBitrate→$newBr Mbps")
                    currentBitrate = newBr
                    updateEncoderBitrate(newBr)
                }
                lastLossTime = now
            } else if (fractionLost <= 2 && currentBitrate < bitrateCeiling() &&
                       now - lastLossTime > 15_000) {
                // ~15s without real loss: step back up towards the user's bitrate
                val newBr = minOf(bitrateCeiling(), maxOf(currentBitrate + 1, (currentBitrate * 1.15).toInt()))
                Log.d(tag, "ABR: recovering $currentBitrate→$newBr Mbps")
                currentBitrate = newBr
                updateEncoderBitrate(newBr)
                lastLossTime = now // wait another interval before the next step
            }
        }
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

    /** User changed the bitrate: becomes the new ABR ceiling. */
    fun updateBitrate(mbps: Int) {
        targetBitrate = mbps
        minBitrate = maxOf(1, mbps / 5)
        currentBitrate = bitrateCeiling()
        updateEncoderBitrate(currentBitrate)
    }

    /** Highest bitrate ABR may use: the user's bitrate, lowered while the phone is hot. */
    private fun bitrateCeiling(): Int {
        val user = if (targetBitrate > 0) targetBitrate else settingsManager.bitrate // before ABR setup
        return maxOf(minBitrate, (user * thermalFactor).toInt())
    }

    // ==================== Thermal protection ====================
    // Lower the bitrate before the phone throttles itself (frame drops, stutter) or the
    // camera service shuts the camera down. Android 10+ reports the thermal status.

    private fun startThermalMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || thermalListener != null) return
        try {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
            val listener = PowerManager.OnThermalStatusChangedListener { status -> applyThermalStatus(status) }
            pm.addThermalStatusListener(activity.mainExecutor, listener) // also reports the current status
            thermalListener = listener
        } catch (e: Exception) { Log.w(tag, "Thermal monitor unavailable: ${e.message}") }
    }

    private fun stopThermalMonitor() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalListener = null
        try {
            (activity.getSystemService(Context.POWER_SERVICE) as PowerManager).removeThermalStatusListener(listener)
        } catch (_: Exception) {}
        thermalFactor = 1.0
    }

    private fun applyThermalStatus(status: Int) {
        val factor = when (status) {
            PowerManager.THERMAL_STATUS_MODERATE -> 0.75
            PowerManager.THERMAL_STATUS_SEVERE -> 0.5
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> 0.3
            else -> 1.0 // NONE, LIGHT
        }
        if (factor == thermalFactor) return
        val hotter = factor < thermalFactor
        thermalFactor = factor
        Log.w(tag, "Thermal status $status: bitrate ceiling ${bitrateCeiling()} Mbps (factor $factor)")
        if (!cameraManager.isStreaming) return
        val ceiling = bitrateCeiling()
        if (hotter) {
            if (currentBitrate > ceiling) {
                currentBitrate = ceiling
                updateEncoderBitrate(ceiling)
            }
            reportError(activity.getString(R.string.thermal_throttle, ceiling))
        } else if (System.currentTimeMillis() - lastLossTime > 15_000 && currentBitrate < ceiling) {
            // Cooled down and the network is clean: go straight back up
            currentBitrate = ceiling
            updateEncoderBitrate(ceiling)
        }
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
        startThermalMonitor()
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) {}
        stopThermalMonitor()
    }
}
