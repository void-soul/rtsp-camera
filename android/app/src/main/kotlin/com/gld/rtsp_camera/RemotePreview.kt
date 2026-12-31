package com.gld.rtsp_camera

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** Counters describe the current PLAY, not warmup, an MP4, or a previous client. */
internal fun mountDiagnostics(enabled: Boolean, reason: String, server: SimpleRTSPServer?,
                              sender: RTPSender?, encoding: Boolean, frames: H264FrameProvider?): JSONObject {
    val state = server?.sessionState
    val player = sender?.takeIf { state == "playing" }
    return JSONObject()
        .put("enabled", enabled).put("available", enabled && reason.isEmpty() && server?.available == true)
        .put("playing", player != null).put("paused", state == "paused")
        .put("client", server?.clientIP.orEmpty()).put("transport", server?.transport.orEmpty())
        .put("encoding", encoding).put("fps", player?.currentFps ?: 0.0)
        .put("mbps", (player?.currentBitrateBps ?: 0L) / 1e6).put("frames", player?.totalSentFrames ?: 0L)
        .put("droppedFrames", if (player == null) 0L else (frames?.totalDroppedFrames ?: 0L) + player.failedFrames)
        .put("queue", if (player == null) 0 else frames?.getFilledQueueSize() ?: 0)
        .put("reason", reason)
}

/** Independent video-only mount. CameraX and codec lifetime changes run on the main looper. */
internal class RemotePreview(
    private val camera: CameraManager,
    settings: SettingsManager,
    audio: AudioFrameProvider,
    private val onPlaybackChanged: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val frames = H264FrameProvider().apply { setQueueCapacity(3) }
    val mount = SimpleRTSPServer(settings.rtspPort, settings.previewPath, frames, audio, false,
        cameraID = SyncService.cameraID)
    private var encoder: H264Encoder? = null
    @Volatile private var sender: RTPSender? = null
    private val generation = AtomicLong()
    private var closed = false
    private var pausedUntil = 0L
    private var lastFrame = 0L
    private var lastActive = 0L
    private var reason = ""
    val playing get() = sender != null
    fun diagnostics(listener: String) = mountDiagnostics(true, listener.ifEmpty { reason },
        mount, sender, encoder?.encoding == true, frames)

    init {
        mount.setSessionCallback { addr, port, _, socket, _, rtcp, _, tcp, channel, _ ->
            val play = generation.incrementAndGet()
            val disconnect = mount.currentSessionDisconnect()
            val player = RTPSender(addr, port, frames, socket, tcp, channel, rtcp,
                captureTime = mount.captureTime)
            player.setFramerate(15)
            player.onClientActivity = mount.currentSessionActivity()
            player.onTransportError = disconnect
            main.post {
                if (closed || !mount.available || !camera.isStreaming || play != generation.get()) {
                    player.stop()
                    disconnect()
                    return@post
                }
                release()
                sender = player
                lastActive = SystemClock.elapsedRealtime()
                frames.resetStats()
                frames.resetEncoder()
                frames.prepare()
                frames.keyframeRequester = { encoder?.requestSyncFrame() }
                frames.setConsumerActive(true)
                lastFrame = 0
                Thread({ player.start() }, "PreviewRTP").start()
                try {
                    val (width, height) = camera.previewSize
                    val enc = H264Encoder(width, height, 1, 15, 15, frames, preview = true,
                        imageInput = camera.previewNeedsYuv)
                    if (camera.canDecodeFinder && camera.streamManager?.recording != true)
                        enc.thumbnails = KeyframeFinder(camera.finder) { camera.streamManager?.mainPlaying == false }
                    enc.onFatalError = { main.post { if (sender === player) suspendPreview("encoder") } }
                    if (!enc.start()) {
                        suspendPreview("encoder")
                        return@post
                    }
                    encoder = enc
                    camera.addRemotePreview(enc) { if (sender === player) suspendPreview("encoder") }
                } catch (e: Exception) {
                    Log.w("RemotePreview", "Preview unavailable", e)
                    suspendPreview("encoder")
                    return@post
                }
                onPlaybackChanged()
            }
        }
        mount.setStreamingCallbacks({}, {
            generation.incrementAndGet()
            main.post { release() }
        }, {})
    }

    fun requestKeyframe() = frames.requestKeyframe()

    fun tick(pressure: String, foreground: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!camera.previewSupported) {
            suspendPreview("unsupported", 0L)
            return
        }
        if (pressure.isNotEmpty()) {
            suspendPreview(pressure)
            return
        }
        if (!closed && now >= pausedUntil) {
            mount.available = true
            reason = ""
        }
        if (!playing) return
        encoder?.thumbnails?.idleCheck()
        if (!foreground || frames.totalEncodedFrames != lastFrame) {
            lastFrame = frames.totalEncodedFrames
            lastActive = now
        } else if (now - lastActive > 4000) suspendPreview("stalled")
    }

    fun suspendPreview(cause: String, delay: Long = 15_000L) {
        reason = cause
        pausedUntil = SystemClock.elapsedRealtime() + delay
        mount.available = false
        mount.disconnectCurrentClient()
        release()
    }

    fun close() {
        closed = true
        suspendPreview("stopped")
    }

    private fun release() {
        val player = sender ?: return
        sender = null
        player.stop()
        frames.setConsumerActive(false)
        camera.removeRemotePreview()
        encoder?.let {
            val surface = it.getInputSurface()
            it.release()
            if (surface != null) camera.retire(surface)
        }
        encoder = null
        frames.trimPool()
        onPlaybackChanged()
    }
}
