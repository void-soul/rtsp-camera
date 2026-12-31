package com.gld.rtsp_camera

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Independent video-only mount. CameraX and codec lifetime changes run on the main looper. */
internal class RemotePreview(
    private val camera: CameraManager,
    settings: SettingsManager,
    audio: AudioFrameProvider,
    private val onPlaybackChanged: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val frames = H264FrameProvider().apply { setQueueCapacity(3) }
    val mount = SimpleRTSPServer(settings.rtspPort, settings.previewPath, frames, audio, false)
    private var encoder: H264Encoder? = null
    private var sender: RTPSender? = null
    private var closed = false
    private var pausedUntil = 0L
    private var lastFrame = 0L
    private var lastActive = 0L
    val playing get() = sender != null

    init {
        mount.setSessionCallback { addr, port, _, socket, _, rtcp, _, tcp, channel, _ ->
            val disconnect = mount.currentSessionDisconnect()
            val player = RTPSender(addr, port, frames, socket, tcp, channel, rtcp)
            player.setFramerate(15)
            player.onClientActivity = mount.currentSessionActivity()
            player.onTransportError = disconnect
            main.post {
                if (closed || !mount.available || !camera.isStreaming) {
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
                camera.addRemotePreview({ width, height ->
                    if (sender !== player || encoder != null) null else {
                        val enc = H264Encoder(width, height, 1, 15, 15, frames, preview = true)
                        // VideoRelay stops feeding the main encoder during preview-only PLAY.
                        if (DirectorAccess.peer.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= 29)
                            enc.thumbnails = KeyframeFinder(camera.finder) { camera.streamManager?.mainPlaying == false }
                        enc.onFatalError = { main.post { if (sender === player) suspendPreview() } }
                        if (enc.start()) {
                            encoder = enc
                            enc.getInputSurface()
                        } else null
                    }
                }, { if (sender === player) suspendPreview() })
                onPlaybackChanged()
            }
        }
        mount.setStreamingCallbacks({}, { main.post { release() } }, {})
    }

    fun requestKeyframe() = frames.requestKeyframe()

    fun tick(stressed: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (stressed) {
            suspendPreview()
            return
        }
        if (!closed && now >= pausedUntil) mount.available = true
        if (!playing) return
        encoder?.thumbnails?.idleCheck()
        if (frames.totalEncodedFrames != lastFrame) {
            lastFrame = frames.totalEncodedFrames
            lastActive = now
        } else if (now - lastActive > 4000) suspendPreview()
    }

    fun suspendPreview() {
        pausedUntil = SystemClock.elapsedRealtime() + 15_000L
        mount.available = false
        mount.disconnectCurrentClient()
        release()
    }

    fun close() {
        closed = true
        suspendPreview()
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
