package com.gld.rtsp_camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sample independent access units after MP4 write or RTP enqueue. No extra
 * camera surface, encoder or connection. At most one sample is retained.
 */
internal class KeyframeFinder(private val finder: DirectorFinder, private val selected: () -> Boolean = { true }) {
    private val worker = lazy { Executors.newSingleThreadExecutor() }
    private val busy = AtomicBoolean()
    private var decoder: MediaCodec? = null
    @Volatile private var disabled = false
    @Volatile private var active = false

    // MovieRecorder owns immutable bytes. RTP buffers are recycled by a separate
    // sender and must never be retained or read once queued.
    fun offer(format: MediaFormat, data: ByteArray, pts: Long) = submit(format, pts) { data }

    fun offer(format: MediaFormat, data: ByteBuffer, pts: Long) {
        if (data.remaining() !in 1..4_194_304) return
        submit(format, pts) { ByteArray(data.remaining()).also { data.duplicate().get(it) } }
    }

    private inline fun submit(format: MediaFormat, pts: Long, bytes: () -> ByteArray) {
        val now = ConsoleClock.now()
        if (disabled) return
        if (!selected() || !finder.wanted(now)) return pause()
        if (!finder.due(now)) return
        if (!busy.compareAndSet(false, true)) return
        val data = bytes()
        worker.value.execute {
            try {
                if (disabled || !selected() || !finder.wanted(ConsoleClock.now())) release()
                else decode(format, data, pts)
            } catch (e: Exception) {
                Log.w("Director", "Keyframe preview unavailable", e)
                disabled = true
                release()
            } finally {
                busy.set(false)
            }
        }
    }

    // Release an unused decoder even during a long recording GOP or a detached RTSP input.
    fun idleCheck() {
        if (active && (!selected() || !finder.wanted(ConsoleClock.now()))) pause()
    }

    private fun pause() {
        if (active && busy.compareAndSet(false, true)) worker.value.execute {
            try { release() } finally { busy.set(false) }
        }
    }

    private fun open(source: MediaFormat): MediaCodec {
        check(Build.VERSION.SDK_INT >= 29)
        val mime = checkNotNull(source.getString(MediaFormat.KEY_MIME))
        val format = MediaFormat.createVideoFormat(mime, source.getInteger(MediaFormat.KEY_WIDTH),
            source.getInteger(MediaFormat.KEY_HEIGHT))
        for (key in listOf("csd-0", "csd-1")) source.getByteBuffer(key)?.let { format.setByteBuffer(key, it.duplicate()) }
        val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first {
            !it.isEncoder && it.isHardwareAccelerated && it.supportedTypes.contains(mime) &&
                it.getCapabilitiesForType(mime).isFormatSupported(format)
        }
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        if (Build.VERSION.SDK_INT >= 30 && info.getCapabilitiesForType(mime)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        return MediaCodec.createByCodecName(info.name).also {
            decoder = it
            it.configure(format, null, null, 0)
            it.start()
            active = true
        }
    }

    private fun decode(format: MediaFormat, data: ByteArray, pts: Long) {
        val codec = decoder ?: open(format)
        val input = codec.dequeueInputBuffer(2000)
        if (input >= 0) {
            val buffer = checkNotNull(codec.getInputBuffer(input))
            if (data.size > buffer.remaining()) {
                release() // Return the slot without queuing an incomplete access unit.
                return
            }
            buffer.put(data)
            codec.queueInputBuffer(input, 0, data.size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        }
        // An output can belong to an earlier input after a timeout. Preserve its
        // capture PTS and drain only a bounded number of delayed buffers.
        val info = MediaCodec.BufferInfo()
        var waitUs = 60_000L
        repeat(4) {
            val out = codec.dequeueOutputBuffer(info, waitUs)
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return@repeat
            if (out < 0) return
            waitUs = 0L
            try {
                val stamp = info.presentationTimeUs / 1000.0
                if (!disabled && finder.isCurrent(stamp) && ConsoleClock.now() - stamp in 0.0..1000.0)
                    codec.getOutputImage(out)?.use { finder.decoded(it, stamp) }
            } finally {
                codec.releaseOutputBuffer(out, false)
            }
        }
    }

    private fun release() {
        active = false
        runCatching { decoder?.release() }
        decoder = null
    }

    fun close() {
        disabled = true
        if (worker.isInitialized()) {
            worker.value.execute { release() }
            worker.value.shutdown()
        }
    }
}
