package com.gld.rtsp_camera

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject

class StreamManager(
    private val activity: Activity,
    private val settingsManager: SettingsManager,
    private val videoProvider: H264FrameProvider,
    private val audioProvider: AudioFrameProvider,
    private val cameraManager: CameraManager
) {
    private val tag = "StreamManager"

    @Volatile private var videoEncoder: SurfaceVideoEncoder? = null
    private var configuredGop = 0
    private var encoderWidth = 0
    private var encoderHeight = 0
    private var startingAddress: String? = null
    // Microphone startup and teardown run on the serial camera executor.
    @Volatile private var audioEncoder: AudioEncoder? = null
    private var audioActive = false
    private var preview: RemotePreview? = null
    val mainPlaying get() = videoSender != null || recording
    val previewPlaying get() = preview?.playing == true
    internal val needsMainInput get() = !watchdog.primed || mainPlaying

    // Encoder target: user bitrate, lowered by packet loss and heat (used from several threads)
    private val bitrate = BitrateController()
    private var appliedBitrate = 0

    private val handler = Handler(Looper.getMainLooper())
    // A second is longer than the sports recovery queue. Sample while a TCP
    // client is playing. Keep capture callbacks free of network and codec work.
    private val pressureCheck = object : Runnable {
        private var lastSent = 0L
        override fun run() {
            if (!tcpPlayback || !mainPlaying) return
            val sent = getSentFrames()
            bitrate.onTcpTick(SystemClock.elapsedRealtime(), getQueueSize(), videoProvider.totalDroppedFrames,
                settingsManager.fps, sent > lastSent)
            lastSent = sent
            applyBitrate()
            handler.postDelayed(this, 200)
        }
    }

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
    private var watchdog = VideoWatchdog()

    // The current session may buffer through network stalls (synchronized TCP recording)
    @Volatile private var tcpPlayback = false
    @Volatile private var slowWifi = false
    @Volatile private var wantsRecoveryWindow = false
    @Volatile private var memoryPressureUntil = 0.0

    @Volatile private var rtspserver: SimpleRTSPServer? = null
    private var listenerReady = false
    private var previewBindFailed = false
    private var listening = false
    private val startTimeout = Runnable {
        if (isStarting()) onCameraFailure(activity.getString(if (recording) R.string.disk_error else R.string.stream_start_timeout))
    }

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


    var callback: Callback? = null

    interface Callback {
        fun onClientIpChanged(ip: String?)
        fun onStarting()
        fun onStreamingChanged(streaming: Boolean)
        fun onTransportNegotiated(transport: String)
        /** A user-visible failure (encoder could not start, port in use, ...). Called on the UI thread. */
        fun onStreamError(message: String)
        /** Ongoing conditions that hurt the stream (heat, low battery, slow capture); null when none. */
        fun onWarning(message: String?)
    }

    /** The pipeline owns the camera from Start through Stop, including warmup. */
    fun isStreaming(): Boolean = cameraManager.isStreaming
    fun isStarting(): Boolean = isStreaming() && !listening

    private var movieFps = 0.0
    private var movieMbps = 0.0
    private var previousFrames = 0L
    private var previousBytes = 0L
    private var previousWritten = 0L
    private var muxerMbps = 0.0
    val writeMbps: Double? get() = if (recording) muxerMbps else null
    val audioPeakDbfs: Double? get() = if (recording) movieAudio?.peakDbfs
        else if (audioSender != null) audioEncoder?.peakDbfs else null
    fun getSentFrames(): Long = movie?.frames ?: videoSender?.totalSentFrames ?: 0L
    internal val encodedFrames get() = videoProvider.totalEncodedFrames
    fun getMissingFrames() = videoProvider.missingFrames
    fun getWriteFailures() = videoSender?.failedFrames ?: 0L
    fun getDroppedFrames(): Long = videoProvider.totalDroppedFrames + (videoSender?.failedFrames ?: 0L)
    fun getQueueSize(): Int = videoProvider.getFilledQueueSize()
    fun getQueueCapacity(): Int = videoProvider.effectiveCapacity()
    fun getPushFps(): Double = if (recording) movieFps else videoSender?.currentFps ?: 0.0
    fun getLossPercent(): Double = lastLossPercent
    /** Encoder target and user bitrate in Mbps. */
    fun getAbrBitrate(): Pair<Double, Int> = Pair(bitrate.target / 1e6, settingsManager.outputBitrate)
    /** Video payload written to MP4 or sent over RTP, in Mbps. */
    fun getSentMbps(): Double = if (recording) movieMbps else (videoSender?.currentBitrateBps ?: 0L) / 1e6
    /** Capture to socket write in ms; negative when unknown. */
    fun getLatencyMs(): Double = videoSender?.latencyMs ?: -1.0

    fun streamDiagnostics(): JSONObject {
        val s = settingsManager
        val state = when {
            !isStreaming() -> "stopped"
            previewBindFailed -> "bind_failed"
            !listenerReady -> "starting"
            else -> ""
        }
        val local = recording || s.recordToDisk
        val main = mountDiagnostics(!local, if (local) "recording" else state,
            rtspserver, videoSender, !local && cameraManager.encoderInputEnabled &&
                videoEncoder?.encoding == true, videoProvider)
        val sub = preview?.diagnostics(state) ?: mountDiagnostics(s.remotePreview, when {
            !s.remotePreview -> "disabled"
            s.hdr -> "hdr"
            !s.previewStreamEnabled -> "unsupported"
            else -> state
        }, null, null, false, null)
        return JSONObject().put("main", main).put("preview", sub)
    }

    fun getActiveCodecName(): String {
        return if (cameraManager.isStreaming) {
            if (activeCodec == "h265") "H.265" else "H.264"
        } else {
            settingsManager.videoCodec.uppercase()
        }
    }

    private fun requestEncoderSyncFrame() {
        videoEncoder?.requestSyncFrame()
    }

    @Synchronized
    private fun applyBitrate() {
        val target = bitrate.target
        if (target <= 0 || target == appliedBitrate) return
        appliedBitrate = target
        Log.d(tag, "Encoder target: ${target / 1000} kbps")
        videoEncoder?.updateBitrate(target)
    }

    @Suppress("DEPRECATION")
    private fun on24GHzWifi(): Boolean = runCatching {
        val context = activity.applicationContext
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
            (context.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.frequency in 2400..2500
    }.getOrDefault(false)

    private fun resetBitrate(newSession: Boolean = false) {
        val user = settingsManager.outputBitrate * 1_000_000
        bitrate.reset(user, !recording && settingsManager.adaptiveBitrate, SystemClock.elapsedRealtime(),
            tcp = tcpPlayback, slowBand = newSession && slowWifi,
            dropped = videoProvider.totalDroppedFrames)
        applyBitrate()
    }

    private fun reportError(message: String) {
        Log.e(tag, message)
        activity.runOnUiThread { callback?.onStreamError(message) }
    }

    @Volatile private var movie: MovieRecorder? = null
    private var movieAudio: AudioEncoder? = null
    private var movieFinder: KeyframeFinder? = null
    val recording get() = movie != null
    var finishingMovie = false
        private set
    var moviePart = 0
        private set
    var movieName = ""
        private set

    private var movieStart = 0L
    private var elapsedSeconds = 0L
    var savedMovieBytes = 0L
        private set
    var movieDurationMs = 0L
        private set
    var movieError = ""
        private set
    fun movieSeconds() = if (movieStart == 0L) elapsedSeconds else (System.nanoTime() - movieStart) / 1_000_000_000

    internal var takeStats = TakeStats()
        private set
    var takeID = ""
        private set
    var matchName: String? = null
        private set
    internal fun startRecording(match: String?) = startOutput(true, null, match)
    internal fun startScheduled(plan: TakePlan) = startOutput(true,plan)

    private fun prepareMovie(plan: TakePlan?, match: String?) {
        matchName = match
        takeID = plan?.id ?: java.util.UUID.randomUUID().toString()
        takeStats = TakeStats(plan,settingsManager.fps)
        previousFrames = 0
        previousBytes = 0
        previousWritten = 0
        muxerMbps = 0.0
        movieFps = 0.0
        movieMbps = 0.0
        movieError = ""
        elapsedSeconds = 0
        savedMovieBytes = 0L
        movieDurationMs = 0L
        lateinit var writer: MovieRecorder
        movieFinder = if (cameraManager.canDecodeFinder || cameraManager.usesUhd60Mode())
            KeyframeFinder(cameraManager.finder) { movie === writer && !cameraManager.finderAnalysisActive }
        else null
        writer = MovieRecorder(activity.applicationContext, settingsManager.movieTree, audioActive, settingsManager.movieSegment, takeStats,
            cameraName = settingsManager.cameraName, matchName = match, thumbnails = movieFinder,
            started = { name -> handler.post {
                if (movie !== writer && !finishingMovie) return@post
                movieName = name
                moviePart++
                if (movie === writer && movieStart == 0L) {
                    movieStart = System.nanoTime()
                    handler.removeCallbacks(startTimeout)
                    listening = true
                    // Only offer the optional mount once the first MP4 sample is safe.
                    startListener()
                    callback?.onStreamingChanged(true)
                }
            } },
            failed = { handler.post { if (movie === writer) stopAll() } })
        moviePart = 0
        movie = writer
        movieName = ""
        if (audioActive) {
            val mic = AudioEncoder(audioProvider)
            movieAudio = mic
            mic.movie = writer
            mic.onError = { handler.post {
                if (movie === writer) onCameraFailure(activity.getString(R.string.audio_failed))
            } }
            cameraManager.getCameraExecutor().execute { mic.start(activity.applicationContext) }
        }
    }

    private fun finishMovie() {
        val writer = movie ?: return
        elapsedSeconds = movieSeconds()
        movieStart = 0L
        movie = null
        movieFinder = null // The writer closes it after draining queued samples.
        movieAudio?.let { mic -> cameraManager.getCameraExecutor().execute { mic.stop() } }
        movieAudio = null
        finishingMovie = true
        writer.finish { error, name, size, duration -> handler.post {
            movieName = name
            savedMovieBytes = size
            movieDurationMs = duration
            elapsedSeconds = duration / 1000
            movieError = if (error == 0) "" else activity.resources.getResourceEntryName(error)
            finishingMovie = false
            val msg = if (error != 0) activity.getString(error) else activity.getString(R.string.disk_saved, name)
            android.widget.Toast.makeText(activity.applicationContext, msg, android.widget.Toast.LENGTH_LONG).show()
            if (!activity.isDestroyed) callback?.onStreamingChanged(false)
        } }
    }

    fun startAll(local: Boolean = false) = startOutput(local,null)

    private fun startOutput(local: Boolean, plan: TakePlan?, match: String? = plan?.matchName) {
        if (cameraManager.isStreaming || finishingMovie || local != settingsManager.recordToDisk) return
        if (currentHeat() == Heat.CRITICAL) {
            reportError(activity.getString(R.string.overheated))
            return
        }
        val orientation = cameraManager.orientation
        if (settingsManager.hdr && orientation.rotation != Surface.ROTATION_90) {
            reportError(activity.getString(R.string.orientation_unsupported))
            return
        }
        val caps = cameraManager.getCameraCaps()
        if (caps == null || settingsManager.fps !in cameraManager.rates()) {
            val rotated = orientation.portrait && caps != null && settingsManager.fps in caps.rates(settingsManager.resolution)
            reportError(activity.getString(if (rotated) R.string.orientation_unsupported else R.string.format_invalid))
            return
        }
        val bindAddress = settingsManager.bindAddress.ifEmpty { null }
        if (!local && bindAddress != null && Utils.addresses().none { it.second == bindAddress }) {
            reportError(activity.getString(R.string.bind_missing, bindAddress))
            return
        }
        val audioPermission = androidx.core.content.ContextCompat.checkSelfPermission(
            activity,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (local && settingsManager.audioEnabled && !audioPermission) {
            reportError(activity.getString(R.string.audio_failed))
            return
        }
        orientation.lock()
        videoProvider.resetStats()
        videoProvider.setConsumerActive(false) // nothing to queue until a client plays
        lastLossPercent = -1.0
        cameraManager.isStreaming = true

        startingAddress = bindAddress
        previewBindFailed = false
        activeCodec = settingsManager.videoCodec
        videoProvider.prepare()
        videoProvider.keyframeRequester = { requestEncoderSyncFrame() }
        audioActive = settingsManager.audioEnabled && audioPermission
        if (local) prepareMovie(plan, match)
        cameraManager.encoderInputEnabled = true
        callback?.onStarting()
        // Bound startup even if a driver never requests a surface or binding never completes.
        // Allow the watchdog's two ten-second attempts plus a margin for the socket bind.
        handler.postDelayed(startTimeout, 25_000L)
        startTicker()
        cameraManager.bindCameraUseCases()
    }

    private fun startListener() {
        if (rtspserver != null || !isStreaming()) return
        val local = recording
        if (local && (!listening || !settingsManager.previewStreamEnabled)) return
        val server = SimpleRTSPServer(settingsManager.rtspPort, settingsManager.rtspPath, videoProvider, audioProvider, audioActive, activeCodec,
            startingAddress, SyncService.cameraID)
        server.available = !local
        if (settingsManager.previewStreamEnabled) {
            preview = RemotePreview(cameraManager, settingsManager, audioProvider, ::onPreviewChanged).also {
                it.tick(if (currentHeat() != Heat.NORMAL) "thermal" else "")
                server.addPreview(it.mount)
            }
        }
        server.onPacketLoss = { onReceiverReport(it) }
        server.setStreamingCallbacks(
            start = {},
            stop = {
                // Client disconnected — stop all senders so resources are released
                stopSenders()
            },
            clientChange = { ip ->
                activity.runOnUiThread {
                    if (rtspserver !== server) return@runOnUiThread
                    callback?.onClientIpChanged(ip)
                    updateServiceNotification(ip)
                }
            }
        )
        server.setTransportCallback { transport -> activity.runOnUiThread { if (rtspserver === server) callback?.onTransportNegotiated(transport) } }
        server.setErrorCallback { msg ->
            activity.runOnUiThread {
                if (rtspserver === server) {
                    if (local) {
                        previewBindFailed = true
                        Log.w(tag, "Recording preview listener unavailable: $msg")
                    } else {
                        stopAll()
                        callback?.onStreamError(activity.getString(R.string.server_failed, msg))
                    }
                }
            }
        }
        server.setSessionCallback { addr, vPort, aPort, vSocket, aSocket, vRtcpSocket, aRtcpSocket, tcpOutput, videoTcpCh, audioTcpCh ->
            startSenders(server, addr, vPort, aPort, vSocket, aSocket, vRtcpSocket, aRtcpSocket, tcpOutput, videoTcpCh, audioTcpCh)
        }
        rtspserver = server
        server.start {
            handler.post {
                if (rtspserver !== server) return@post
                listenerReady = true
                if (local || !isStarting()) return@post
                handler.removeCallbacks(startTimeout)
                listening = true
                startForegroundService()
                callback?.onStreamingChanged(true)
            }
        }
    }

    // Keep the codec, audio, RTSP sessions, RTP clocks and sequence numbers intact.
    internal fun prepareLensChange() {
        watchdog.resetTimers()
        slowSince = null
    }

    internal fun lensFrameReady() {
        videoProvider.requestKeyframe()
        preview?.requestKeyframe()
    }

    fun onCameraFailure(message: String) {
        if (isStreaming()) stopAll()
        reportError(message)
    }

    /** Only pause once CameraX has finished with the last producer for this surface. */
    fun onInputDetached(surface: Surface) {
        val encoder = videoEncoder ?: return
        if (!cameraManager.encoderInputEnabled && encoder.getInputSurface() === surface) {
            encoder.setInputPaused(true)
        }
    }

    /** CameraX can select a different size from the preference. Create the codec only
     * once we have its actual SurfaceRequest, before publishing anything to RTSP. */
    fun surfaceFor(width: Int, height: Int): Surface? {
        if (!isStreaming() || !cameraManager.encoderInputEnabled) return null
        val current = videoEncoder
        if (current != null && width == encoderWidth && height == encoderHeight) {
            current.setInputPaused(false)
            return current.getInputSurface()
        }
        if (current != null) {
            if (recording) return null
            releaseVideo()
            videoProvider.discardPending()
        }
        val started = startEncoder(activeCodec, width, height) ||
            (rtspserver == null && !settingsManager.hdr && activeCodec == "h265" && startEncoder("h264", width, height))
        if (!started) return null
        encoderWidth = width
        encoderHeight = height
        videoSender?.resetSPSPPS()
        synchronized(this) { appliedBitrate = settingsManager.outputBitrate * 1_000_000 }
        applyBitrate()
        return videoEncoder?.getInputSurface()
    }

    private fun startEncoder(codec: String, width: Int, height: Int): Boolean {
        val sm = settingsManager
        configuredGop = sm.gop
        val rate = sm.outputBitrate
        // CameraX can negotiate another size and HEVC startup can fall back to AVC.
        if (recording && rate > EncoderTuning.maxRecordingBitrate(width, height, sm.fps, codec == "h265", sm.hdr))
            return false
        val enc = if (codec == "h265") {
            H265Encoder(width, height, rate, sm.fps, configuredGop, videoProvider, sm.hdr)
        } else {
            H264Encoder(width, height, rate, sm.fps, configuredGop, videoProvider)
        }
        videoProvider.resetEncoder()
        enc.movie = movie
        if (!recording && cameraManager.canDecodeFinder)
            enc.thumbnails = KeyframeFinder(cameraManager.finder) { mainPlaying }
        enc.onFatalError = {
            handler.post {
                if (isStreaming() && videoEncoder === enc) handleVideoAction(watchdog.failure())
            }
        }
        enc.onConfigured = {
            handler.post {
                if (isStreaming() && videoEncoder === enc) {
                    watchdog.primed = true
                    startListener()
                }
            }
        }
        if (!enc.start()) return false
        configuredGop = enc.hardwareGop
        activeCodec = codec
        videoEncoder = enc
        return true
    }

    private fun releaseVideo() {
        val old = videoEncoder ?: return
        videoEncoder = null
        val surface = old.getInputSurface()
        old.release()
        if (surface != null) cameraManager.retire(surface)
        // Never prime a replacement from the old encoder's last uncounted frames.
        lastEncoded = videoProvider.totalEncodedFrames
        watchdog.primed = false
        watchdog.resetTimers()
        videoProvider.resetEncoder()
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
            stopAudio()
            // Start with a keyframe and no older audio: seconds of old audio would set the shared
            // start PTS and break A/V sync.
            tcpPlayback = tcpOutput != null
            slowWifi = tcpPlayback && on24GHzWifi()
            wantsRecoveryWindow = tcpPlayback && server.captureTime
            updateRecoveryWindow()
            videoProvider.setExpectedFps(settingsManager.fps)
            videoProvider.setConsumerActive(true)
            val streamStartPtsUs = java.util.concurrent.atomic.AtomicLong(-1L)
            val disconnect = server.currentSessionDisconnect()
            lastLossPercent = -1.0
            SyncClock.setLive(true)
            val captureTime = server.captureTime
            val cname = java.util.UUID.randomUUID().toString()

            val vs = if (tcpOutput != null) {
                RTPSender(addr, 0, videoProvider, tcpOutputStream = tcpOutput, tcpChannel = videoTcpCh, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs, cname = cname, captureTime = captureTime)
            } else {
                RTPSender(addr, vPort, videoProvider, vSocket, rtcpSocket = vRtcpSocket, videoCodec = activeCodec, streamStartPtsUs = streamStartPtsUs, cname = cname, captureTime = captureTime)
            }
            vs.setFramerate(settingsManager.fps)
            vs.onClientActivity = server.currentSessionActivity()
            vs.onTransportError = disconnect
            vs.setPacketLossCallback { if (videoSender === vs) onReceiverReport(it) }
            resetBitrate(newSession = true)
            videoSender = vs
            Thread({ vs.start() }, "VideoRTPSender").start()
            handler.post {
                if (videoSender === vs && isStreaming()) {
                    handler.removeCallbacks(pressureCheck)
                    if (tcpPlayback) handler.postDelayed(pressureCheck, 200)
                    val resuming = !cameraManager.encoderInputEnabled
                    watchdog.onPlay(resuming)
                    // A preview client may have kept CameraX bound with the main drain asleep.
                    videoEncoder?.setInputPaused(false)
                    if (resuming) {
                        cameraManager.encoderInputEnabled = true
                        slowSince = null
                        cameraManager.bindCameraUseCases()
                    }
                    if (videoSender === vs && isStreaming()) videoProvider.requestKeyframe()
                    updatePlaybackLocks()
                }
            }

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
            if (asender != null) {
                asender.onTransportError = disconnect
                cameraManager.getCameraExecutor().execute { startAudio(asender) }
            }
        }
    }

    /** Serialize microphone ownership. A new sender must not poll the previous encoder's queue. */
    private fun startAudio(sender: AudioRTPSender) {
        if (audioSender !== sender) return
        audioEncoder?.stop()
        audioProvider.clear()
        val encoder = AudioEncoder(audioProvider)
        audioEncoder = encoder
        encoder.onError = {
            handler.post {
                synchronized(senderLock) {
                    if (audioSender !== sender) return@post
                    stopAudio()
                }
                reportError(activity.getString(R.string.audio_failed))
            }
        }
        if (encoder.start(activity.applicationContext) && audioSender === sender) {
            Thread({ sender.start() }, "AudioRTPSender").start()
        }
    }

    // Caller owns senderLock. The executor drains pending stops even on activity destruction.
    private fun stopAudio() {
        val sender = audioSender ?: return
        audioSender = null
        sender.stop()
        cameraManager.getCameraExecutor().execute {
            audioEncoder?.stop()
            audioEncoder = null
            audioProvider.clear()
        }
    }

    private fun onPreviewChanged() {
        SyncClock.setLive(videoSender != null || previewPlaying)
        updatePlaybackLocks()
    }

    private fun stopSenders() {
        synchronized(senderLock) {
            videoSender?.stop(); videoSender = null
            stopAudio()
            tcpPlayback = false
            slowWifi = false
            handler.removeCallbacks(pressureCheck)
            wantsRecoveryWindow = false
            videoProvider.setConsumerActive(false)
            updateRecoveryWindow()
            SyncClock.setLive(previewPlaying)
        }
        handler.post { updatePlaybackLocks() }
    }

    fun stopAll(rebind: Boolean = true) {
        val wasStreaming = cameraManager.isStreaming
        preview?.close()
        preview = null
        cameraManager.isStreaming = false
        cameraManager.encoderInputEnabled = false
        cameraManager.orientation.unlock()
        handler.removeCallbacks(startTimeout)
        handler.removeCallbacks(ticker)
        lastLossPercent = -1.0
        if (rebind) cameraManager.bindCameraUseCases() else cameraManager.unbind()
        releaseLocks()
        if (listening && !recording) stopForegroundService()
        finishMovie()
        listening = false
        listenerReady = false
        val server = rtspserver
        rtspserver = null
        server?.stop()
        stopSenders()
        releaseVideo()
        videoProvider.trimPool()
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
        val healthy = now() >= memoryPressureUntil
        val recover = wantsRecoveryWindow && healthy
        videoProvider.updateRecoveryWindow(recover, settingsManager.fps,
            sportsTcp = healthy && tcpPlayback && settingsManager.streamMode == StreamMode.SPORTS,
            slowWifi = healthy && tcpPlayback && slowWifi && settingsManager.adaptiveBitrate)
        audioProvider.limit = if (recover) 87 else 12
    }

    /** The system is short of memory: drop queued frames and keep the queues short for a while. */
    fun onMemoryPressure() {
        if (!cameraManager.isStreaming) return
        Log.w(tag, "Memory pressure: dropping queued frames")
        preview?.suspendPreview("memory")
        cameraManager.finder.suspendPreview()
        memoryPressureUntil = now() + 15
        updateRecoveryWindow()
        videoProvider.discardPending()
        videoProvider.trimPool()
        audioProvider.clear()
    }

    private fun updateServiceNotification(clientIp: String?) {
        if (!listening || !cameraManager.isStreaming) return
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

    fun updateGop() {
        if (!isStreaming() || videoEncoder == null) return
        val frames = settingsManager.gop
        if (frames > configuredGop) {
            // MediaCodec cannot lengthen the configured interval via a sync request.
            restartEncoder()
        } else {
            videoEncoder?.updateGop(frames)
            requestEncoderSyncFrame()
        }
    }

    /** User changed the bitrate or switched ABR on or off. */
    fun updateBitrate() {
        if (cameraManager.isStreaming) resetBitrate()
    }

    // ==================== Health check (once per second while streaming) ====================

    private fun now(): Double = SystemClock.elapsedRealtime() / 1000.0

    fun thermalStatus(): Int = if (Build.VERSION.SDK_INT < 29) -1 else runCatching {
        (activity.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
    }.getOrDefault(-1)

    fun thermalPercent(): Int = if (isStreaming()) (thermal.factor * 100).toInt() else 100

    private fun currentHeat() = ThermalPolicy.heatFor(thermalStatus())

    private fun startTicker() {
        thermal = ThermalPolicy()
        bitrate.setThermal(1.0)
        resetBitrate()
        lastTick = now()
        lastEncoded = 0L
        slowSince = null
        watchdog = VideoWatchdog()
        memoryPressureUntil = 0.0
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 1000)
    }

    private fun tick() {
        if (!cameraManager.isStreaming) return
        val now = now()
        val encoded = videoProvider.totalEncodedFrames
        val elapsed = maxOf(0.001, now - lastTick)
        val fps = (encoded - lastEncoded) / elapsed
        movie?.let {
            val frames = it.frames
            val bytes = it.videoBytes
            val written = it.writtenBytes
            muxerMbps = (written - previousWritten) * 8 / elapsed / 1e6
            previousWritten = written
            movieFps = (frames - previousFrames) / elapsed
            movieMbps = (bytes - previousBytes) * 8 / elapsed / 1e6
            previousFrames = frames
            previousBytes = bytes
        }
        val delivered = encoded != lastEncoded
        lastTick = now
        lastEncoded = encoded

        // CameraX stops the camera while the app is in the background; that is not a fault
        val foreground = (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false
        val expectingVideo = foreground && cameraManager.encoderInputEnabled && (mainPlaying || !previewPlaying)
        slowSince = if (expectingVideo && mainPlaying && fps < settingsManager.fps * 0.9) slowSince ?: now else null
        val slow = slowSince?.let { now - it >= 4 } ?: false
        // Give the recorder a chance to recover before the four-second stall
        // watchdog fires. Ignore a single partial interval at startup.
        val recordingPressure = recording && previewPlaying && expectingVideo &&
            (!delivered || slowSince?.let { now - it >= 1 } == true)

        val heat = currentHeat()
        if (slow) cameraManager.finder.suspendPreview()
        cameraManager.refreshFinder()
        videoEncoder?.thumbnails?.idleCheck()
        movieFinder?.idleCheck()
        preview?.tick(when {
            heat != Heat.NORMAL -> "thermal"
            slow || recordingPressure -> "slow"
            memoryPressureUntil > now -> "memory"
            else -> ""
        }, foreground)
        thermal.update(heat, slow, now)
        if (heat == Heat.CRITICAL) {
            stopAll()
            reportError(activity.getString(R.string.overheated))
            return
        }
        bitrate.setThermal(thermal.factor)
        applyBitrate()
        if (memoryPressureUntil > 0 && now >= memoryPressureUntil) memoryPressureUntil = 0.0
        // Presets and manual queue overrides can change while PLAY is active.
        if (tcpPlayback) updateRecoveryWindow()
        if (delivered && mainPlaying && settingsManager.perfMonitorEnabled &&
            activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            Log.d(tag, "Video frames encoded=$encoded sent=${getSentFrames()} queue=${getQueueSize()}/${getQueueCapacity()} " +
                "dropped=${getDroppedFrames()} writeFailures=${getWriteFailures()} ptsGaps=${getMissingFrames()}")
        }

        // A codec can produce frames without a separate config buffer. The listener
        // can still use in-band parameters and PLAY will request a fresh IDR.
        if (delivered && videoEncoder != null) startListener()
        handleVideoAction(watchdog.tick(expectingVideo, delivered, starting = encoded == 0L,
            canDetach = !mainPlaying && !previewPlaying, inputEnabled = cameraManager.encoderInputEnabled))
        if (previewPlaying && !needsMainInput) videoEncoder?.setInputPaused(true)
        if (isStreaming()) callback?.onWarning(warnings(heat, slow))
    }

    private fun handleVideoAction(action: VideoWatchdog.Action) {
        when (action) {
            VideoWatchdog.Action.WAIT -> Unit
            VideoWatchdog.Action.RESTART -> restartEncoder()
            VideoWatchdog.Action.STOP -> onCameraFailure(activity.getString(R.string.video_stalled))
            VideoWatchdog.Action.DETACH_INPUT -> {
                if (mainPlaying || previewPlaying) return
                cameraManager.encoderInputEnabled = false
                if ((activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == false)
                    cameraManager.unbind()
                else cameraManager.bindCameraUseCases()
                // The lifecycle may already have released the last producer.
                videoEncoder?.getInputSurface()?.let { if (!cameraManager.ownsInput(it)) onInputDetached(it) }
                videoProvider.trimPool()
            }
        }
    }

    /** Keep the negotiated codec and RTSP connection, resume at a new keyframe. */
    private fun restartEncoder() {
        if (recording) {
            onCameraFailure(activity.getString(R.string.video_stalled))
            return
        }
        cameraManager.unbind()
        releaseVideo()
        videoProvider.discardPending()
        cameraManager.encoderInputEnabled = true
        cameraManager.bindCameraUseCases()
    }

    private fun warnings(heat: Heat, slow: Boolean): String? {
        val list = ArrayList<String>()
        if (thermal.factor < 1.0) {
            list.add(activity.getString(R.string.thermal_throttle, (settingsManager.outputBitrate * thermal.factor).toInt().coerceAtLeast(1)))
        } else if (heat == Heat.SERIOUS) {
            list.add(activity.getString(R.string.warn_hot))
        }
        if (previewBindFailed || preview?.mount?.available == false) list.add(activity.getString(R.string.busy_preview))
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
        videoProvider.setExpectedFps(fps)
        videoSender?.setFramerate(fps)
        updateRecoveryWindow()
        // Frame rate also determines the encoder operating rate, level and GOP duration.
        if (isStreaming() && videoEncoder != null) restartEncoder()
    }

    // Main looper only. Re-read both mounts so a late disconnect cannot release
    // the locks of a new player. Listening and SDP warmup need neither lock.
    @Suppress("DEPRECATION", "WakelockTimeout")
    private fun updatePlaybackLocks() {
        if (!isStreaming() || (videoSender == null && !previewPlaying)) {
            releaseLocks()
            return
        }
        try {
            if (wakeLock == null) {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rtsp-camera::stream").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { if (!it.isHeld) it.acquire() }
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
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        } catch (e: Exception) { Log.w(tag, "Failed to acquire WifiLock: ${e.message}") }
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (e: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) {}
    }
}
