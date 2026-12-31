package com.gld.rtsp_camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.view.Surface
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch

/** Once CameraX releases its last input surface, drain any pending output then sleep.
 * Resume and shutdown both release the wait, even if they race with the last dequeue. */
internal class EncoderInputGate {
    @Volatile private var paused: CountDownLatch? = null

    @Synchronized
    fun setPaused(value: Boolean) {
        if (value) {
            if (paused == null) paused = CountDownLatch(1)
        } else {
            paused?.countDown()
            paused = null
        }
    }

    fun awaitInput() { paused?.await() }
}

class H264Encoder(
    width: Int, height: Int, bitrate: Int, framerate: Int, gop: Int, frameProvider: H264FrameProvider,
    preview: Boolean = false, imageInput: Boolean = false
) : SurfaceVideoEncoder(MediaFormat.MIMETYPE_VIDEO_AVC, width, height, bitrate, framerate, gop,
    frameProvider, preview = preview, imageInput = imageInput)

/** Main encoders take camera surfaces. A recording can feed a separate, low-rate YUV preview. */
abstract class SurfaceVideoEncoder internal constructor(
    private val mime: String,
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val framerate: Int,
    private val gop: Int,
    val frameProvider: H264FrameProvider,
    private val hdr: Boolean = false,
    private val preview: Boolean = false,
    internal val imageInput: Boolean = false
) {
    private val colorFormat = if (imageInput) MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        else MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    private var nextPreviewNs = 0L
    private val hevc = mime == MediaFormat.MIMETYPE_VIDEO_HEVC
    private val tag = if (hevc) "H265Encoder" else "H264Encoder"

    /** Called on the drain thread. The owner posts any lifecycle changes to the main thread. */
    @Volatile var onFatalError: (() -> Unit)? = null
    internal var movie: MovieRecorder? = null
    internal var thumbnails: KeyframeFinder? = null
    private var outputFormat: MediaFormat? = null
    @Volatile var onConfigured: (() -> Unit)? = null
    @Volatile private var lastFrameNs = 0L
    internal val encoding: Boolean get() = session?.stopped == false && lastFrameNs != 0L &&
        System.nanoTime() - lastFrameNs < 1_500_000_000L

    private class Session(val codec: MediaCodec, val surface: Surface?, val policy: GopPolicy) {
        val inputGate = EncoderInputGate()
        @Volatile var stopped = false
        var configured = false
    }

    // Detach under this lock before joining the worker. Even a late dequeue from a
    // timed-out worker must never publish frames or codec data to a subsequent session.
    private val codecLock = Any()
    @Volatile private var session: Session? = null
    private var drainThread: Thread? = null
    val hardwareGop: Int get() = session?.policy?.hardwareGop ?: gop

    fun getInputSurface(): Surface? = session?.surface

    fun setInputPaused(paused: Boolean) {
        synchronized(codecLock) { session?.inputGate?.setPaused(paused) }
    }

    @Synchronized
    fun start(persistentSurface: Surface? = null): Boolean {
        session?.let { return !it.stopped }
        val selected = EncoderTuning.selectEncoder(mime, colorFormat,
            width, height, framerate, hdr, hardwareOnly = preview)
        // Do not let createEncoderByType bypass the rotated size/rate check
        // (including when HEVC startup falls back to AVC).
        if ((preview || width < height) && selected == null) return false
        if (hdr && (!hevc || selected == null)) return false
        // Retry without optional keys for devices that reject the tuned format.
        for (tuned in listOf(true, false)) {
            var codec: MediaCodec? = null
            var createdSurface: Surface? = null
            try {
                codec = if (selected != null) MediaCodec.createByCodecName(selected.first)
                        else MediaCodec.createEncoderByType(mime)
                val policy = GopPolicy(gop, framerate, tuned && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1)
                codec.configure(buildFormat(selected?.second, tuned, policy), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = if (imageInput) null else if (persistentSurface != null) {
                    codec.setInputSurface(persistentSurface)
                    persistentSurface
                } else {
                    codec.createInputSurface().also { createdSurface = it }
                }
                codec.start()
                val active = Session(codec, surface, policy)
                val worker = Thread({ drain(active) }, if (hevc) "H265Drain" else "H264Drain")
                synchronized(codecLock) {
                    session = active
                    drainThread = worker
                    worker.start()
                }
                return true
            } catch (e: Exception) {
                Log.e(tag, "Failed to start encoder (tuned=$tuned)", e)
                synchronized(codecLock) {
                    session = null
                    drainThread = null
                }
                try { codec?.release() } catch (failure: Exception) { Log.w(tag, "Codec release failed", failure) }
                createdSurface?.release()
            }
        }
        return false
    }

    private fun buildFormat(caps: MediaCodecInfo.CodecCapabilities?, tuned: Boolean, policy: GopPolicy): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate * 1_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, framerate)
        policy.applyTo(format)
        // Never remove the bit depth and transfer function on the compatibility retry.
        if (hdr) {
            format.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        if (tuned) EncoderTuning.applyLowLatency(format, caps, framerate)
        // Leave real-time codec priority to the recording or primary stream.
        if (preview) format.setInteger(MediaFormat.KEY_PRIORITY, 1)
        if (!tuned) return format
        val profile = if (hdr) CodecProfileLevel.HEVCProfileMain10 else if (hevc) CodecProfileLevel.HEVCProfileMain else CodecProfileLevel.AVCProfileHigh
        val level = if (hevc) EncoderTuning.hevcLevelFor(width, height, framerate)
                    else EncoderTuning.avcLevelFor(width, height, framerate, bitrate * 1_000_000L)
        // The frame-rate-only HEVC level can be too low for high-bitrate files.
        // Let MediaCodec choose the level in that case, keeping Main10 for HDR.
        if (hevc && bitrate > 60) {
            format.setInteger(MediaFormat.KEY_PROFILE, profile)
        } else if (EncoderTuning.supportsProfileLevel(caps, profile, level)) {
            format.setInteger(MediaFormat.KEY_PROFILE, profile)
            format.setInteger(MediaFormat.KEY_LEVEL, level)
        }
        return format
    }

    /** Called on the analysis executor. Never wait for the optional encoder to free a slot. */
    internal fun offerPreview(image: ImageProxy) {
        synchronized(codecLock) {
            val active = session ?: return
            if (active.stopped || !imageInput) return
            try {
                val time = image.imageInfo.timestamp
                if (time + 2_000_000L < nextPreviewNs) return
                val index = active.codec.dequeueInputBuffer(0)
                if (index < 0) return
                val destination = checkNotNull(active.codec.getInputImage(index))
                val crop = image.cropRect
                val rotation = image.imageInfo.rotationDegrees
                val output = VideoSize(width, height)
                val source = VideoSize(crop.width(), crop.height())
                val region = source.cropTo(output.rotated(rotation))
                val left = crop.left + (((source.width - region.width) / 2) and -2)
                val top = crop.top + (((source.height - region.height) / 2) and -2)
                val input = image.planes
                val planes = destination.planes
                for (i in 0..2) {
                    val src = input[i]
                    val dst = planes[i]
                    FinderPlane(src.buffer, src.rowStride, src.pixelStride).copyTo(
                        FinderPlane(dst.buffer, dst.rowStride, dst.pixelStride), i, region, output, left, top, rotation)
                }
                active.codec.queueInputBuffer(index, 0, width * height * 3 / 2, time / 1000, 0)
                nextPreviewNs = time + 1_000_000_000L / framerate
            } catch (e: Exception) {
                Log.w(tag, "Recording preview input unavailable", e)
                active.stopped = true
                onFatalError?.invoke()
            }
        }
    }

    private fun drain(active: Session) {
        val codec = active.codec
        val info = MediaCodec.BufferInfo()
        var retries = 0
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            while (!active.stopped) {
                try {
                    val index = codec.dequeueOutputBuffer(info, 20_000)
                    if (index >= 0) {
                        try {
                            if (info.size > 0 && !active.stopped) readOutput(active, index, info)
                        } finally {
                            codec.releaseOutputBuffer(index, false)
                        }
                        check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) { "Unexpected end of stream" }
                    } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        active.inputGate.awaitInput()
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val format = codec.outputFormat
                        outputFormat = format
                        for (i in 0..2) {
                            val csd = format.getByteBuffer("csd-$i") ?: continue
                            readConfig(active, csd)
                        }
                    }
                    retries = 0
                } catch (e: MediaCodec.CodecException) {
                    if (!e.isTransient || retries >= 3) throw e
                    Thread.sleep(25L shl retries)
                    retries++
                }
            }
        } catch (e: Exception) {
            synchronized(codecLock) {
                if (active.stopped) return
                active.stopped = true
            }
            Log.e(tag, "Video encoder stopped producing output", e)
            onFatalError?.invoke()
        }
    }

    private fun readConfig(active: Session, data: ByteBuffer) {
        synchronized(codecLock) {
            if (active.stopped || !data.hasRemaining()) return
            frameProvider.setSPSPPS(data, hevc)
            if (active.configured || frameProvider.getSPS() == null || frameProvider.getPPS() == null ||
                (hevc && frameProvider.getVPS() == null)) return
            active.configured = true
        }
        onConfigured?.invoke()
    }

    private fun readOutput(active: Session, index: Int, info: MediaCodec.BufferInfo) {
        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        if (!config) lastFrameNs = System.nanoTime()
        val writer = movie
        if (!config && writer != null) {
            val buffer = checkNotNull(active.codec.getOutputBuffer(index))
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val pts = frameProvider.normalizeVideoPts(info.presentationTimeUs)
            writer.offer(true, outputFormat ?: active.codec.outputFormat, buffer, pts, key)
            frameProvider.recordIdleFrame()
            val startKey = writer.requestStartKeyframe(pts, key)
            if (active.policy.shouldRequestSync(key) || startKey) requestSyncFrame()
            return
        }
        // Some codecs only prepend parameter sets to the first access unit. Read
        // its prefix even during warmup, before discarding unrequested frames.
        val readParameters = config || !active.configured
        val data = if (readParameters || frameProvider.wantsVideo()) {
            checkNotNull(active.codec.getOutputBuffer(index)) { "Missing encoded output buffer" }.apply {
                position(info.offset)
                limit(info.offset + info.size)
            }
        } else null
        if (data != null && readParameters) {
            readConfig(active, data)
            if (config) return
        }
        if (data == null || !frameProvider.wantsVideo()) {
            synchronized(codecLock) {
                if (!active.stopped) frameProvider.recordIdleFrame()
            }
            return
        }

        synchronized(codecLock) {
            if (active.stopped) return
            val frame = frameProvider.obtainEmptyFrame(info.size)
            if (frame == null) {
                frameProvider.onFrameLost()
                return
            }
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            try {
                data.get(frame.buffer, 0, info.size)
                frame.length = info.size
                frame.presentationTimeUs = frameProvider.normalizeVideoPts(info.presentationTimeUs)
                frame.isKeyFrame = key
            } catch (e: Exception) {
                frameProvider.recycleFrame(frame)
                throw e
            }
            val pts = frame.presentationTimeUs
            frameProvider.addFrame(frame)

            if (active.policy.shouldRequestSync(key)) requestSyncFrame()
            // Read the original codec buffer only while we own it. Taking a
            // thumbnail never changes the stream GOP or the queued RTP frame.
            if (key) thumbnails?.let { finder ->
                outputFormat?.let { format ->
                    data.position(info.offset)
                    finder.offer(format, data, pts)
                }
            }
        }
    }

    fun updateGop(frames: Int) {
        synchronized(codecLock) { session?.policy?.updateGop(frames) }
    }

    fun updateBitrate(bitsPerSecond: Int) = setParameter(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond)

    fun requestSyncFrame() = setParameter(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)

    private fun setParameter(key: String, value: Int) {
        synchronized(codecLock) {
            val active = session ?: return
            if (active.stopped) return
            try {
                active.codec.setParameters(Bundle().apply { putInt(key, value) })
            } catch (e: Exception) {
                Log.w(tag, "Failed to set $key: ${e.message}")
            }
        }
    }

    @Synchronized
    fun release() {
        val active = synchronized(codecLock) {
            val current = session ?: return
            current.stopped = true
            current.inputGate.setPaused(false)
            session = null
            current
        }
        val worker = drainThread
        drainThread = null
        thumbnails?.close()
        thumbnails = null
        outputFormat = null
        if (worker != null && worker !== Thread.currentThread()) {
            worker.interrupt()
            try { worker.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        // CameraManager owns the surface after a successful start. CameraX may
        // still have it in use when this codec stops.
        try {
            active.codec.stop()
        } catch (e: Exception) {
            Log.w(tag, "Codec stop failed", e)
        } finally {
            try { active.codec.release() } catch (e: Exception) { Log.w(tag, "Codec release failed", e) }
        }
    }
}
