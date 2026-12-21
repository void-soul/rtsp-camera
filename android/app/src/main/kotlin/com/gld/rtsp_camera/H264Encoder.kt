package com.gld.rtsp_camera

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private var framerate: Int,
    private val gop: Int,
    val frameProvider: H264FrameProvider
) {
    private val tag = "H264Encoder"
    private var encoder: MediaCodec? = null
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private val encoderLock = Any() // protects encoder lifecycle (start/restart/release vs requestSyncFrame/updateBitrate)
    
    private var inputSurface: android.view.Surface? = null
    private var selectedColorFormat = 0

    fun getInputSurface(): android.view.Surface? = inputSurface

    fun start(persistentSurface: android.view.Surface? = null): Boolean {
        if (running.get()) return true
        running.set(true)
        initEncoder(persistentSurface)
        if (encoder != null) {
            startDrainThread()
            return true
        } else {
            running.set(false)
            return false
        }
    }

    private fun buildFormat(caps: android.media.MediaCodecInfo.CodecCapabilities?, tuned: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate * 1000000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, framerate)
        val iInterval = if (gop > 0) (gop.toFloat() / framerate).coerceAtLeast(1f).toInt() else 1
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iInterval)
        if (!tuned) return format

        EncoderTuning.applyLowLatency(format, caps, framerate)
        // Declare the level this stream needs (a fixed 4.1 is out of spec for 4K or 1080p60).
        // Only when the codec advertises it; otherwise the encoder picks profile and level.
        val high = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        val level = EncoderTuning.avcLevelFor(width, height, framerate, bitrate * 1_000_000L)
        if (EncoderTuning.supportsProfileLevel(caps, high, level)) {
            format.setInteger(MediaFormat.KEY_PROFILE, high)
            format.setInteger(MediaFormat.KEY_LEVEL, level)
        }
        Log.d(tag, "Encoder config: ${width}x${height}, ${bitrate}Mbps, ${framerate}fps, GOP=$gop, I-interval=$iInterval, level=$level")
        return format
    }

    private fun initEncoder(persistentSurface: android.view.Surface?) {
        selectedColorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        val selected = EncoderTuning.selectEncoder(MediaFormat.MIMETYPE_VIDEO_AVC, selectedColorFormat)
        // First with the low-latency settings, then plain, for encoders that reject a key
        for (tuned in listOf(true, false)) {
            try {
                val codec = if (selected != null) MediaCodec.createByCodecName(selected.first)
                            else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                encoder = codec
                Log.d(tag, "Using encoder: ${codec.name} (tuned=$tuned)")
                codec.configure(buildFormat(selected?.second, tuned), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                if (persistentSurface != null) {
                    codec.setInputSurface(persistentSurface)
                    inputSurface = persistentSurface
                } else {
                    inputSurface = codec.createInputSurface()
                }
                codec.start()
                Log.d(tag, "H264 encoder started: ${width}x${height}")
                return
            } catch (e: Exception) {
                // The camera feeds the encoder only through its input Surface, so a buffer-mode
                // fallback would produce no video. Fail cleanly and let StreamManager report it.
                Log.e(tag, "Failed to start encoder (tuned=$tuned)", e)
                try { encoder?.release() } catch (_: Exception) {}
                encoder = null
                inputSurface = null
            }
        }
        running.set(false)
    }

    /**
     * 查询最优的 Buffer 输入颜色格式。
     * 优先级: YUV420SemiPlanar(NV12) > YUV420Planar(I420) > YUV420Flexible
     * 注意：COLOR_FormatYUV420Flexible 仅适用于 Surface 模式，Buffer 模式需用具体格式。
     */
    private fun selectBestColorFormat(): Int {
        val candidates = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,  // NV12 = 21
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,       // I420 = 19
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible      // 兜底
        )
        for (candidate in candidates) {
            if (encoderSupportsColorFormat(candidate)) {
                Log.d(tag, "Selected color format: $candidate")
                return candidate
            }
        }
        Log.w(tag, "No specific YUV format found, using YUV420Flexible as fallback")
        return MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }

    private fun encoderSupportsColorFormat(targetFormat: Int): Boolean {
        return try {
            val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            for (info in codecs) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.contains(MediaFormat.MIMETYPE_VIDEO_AVC)) continue
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                if (caps.colorFormats.contains(targetFormat)) return true
            }
            false
        } catch (e: Exception) {
            Log.w(tag, "Error querying codec capabilities", e)
            false
        }
    }

    /**
     * 选择支持指定颜色格式的最优编码器。
     * 优先选择硬件编码器，回退到软件编码器。
     */
    private fun selectBestEncoder(colorFormat: Int): String? {
        return try {
            val codecs = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            var hwCodec: String? = null
            var swCodec: String? = null
            for (info in codecs) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.contains(MediaFormat.MIMETYPE_VIDEO_AVC)) continue
                val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                if (!caps.colorFormats.contains(colorFormat)) continue
                val name = info.name.lowercase()
                if (name.contains("omx.google") || name.contains("sw") || name.contains("c2.android")) {
                    if (swCodec == null) swCodec = info.name
                } else {
                    if (hwCodec == null) hwCodec = info.name
                }
            }
            hwCodec ?: swCodec
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 无锁编码。MediaCodec 内部线程安全，dequeueInputBuffer 和 dequeueOutputBuffer
     * 可在不同线程并行，无需外部锁。消除了 encoderLock 导致的 500ms~1.2s 阻塞。
     */
    fun encode(data: ByteArray, presentationTimeUs: Long) {
        val enc = encoder ?: return
        if (!running.get()) return
        try {
            val inputBufferIndex = enc.dequeueInputBuffer(5000)
            if (inputBufferIndex >= 0) {
                val inputBuffer = enc.getInputBuffer(inputBufferIndex)
                if (inputBuffer != null) {
                    inputBuffer.clear()
                    if (selectedColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                        putI420(data, inputBuffer, width, height)
                    } else {
                        inputBuffer.put(data)
                    }
                    enc.queueInputBuffer(inputBufferIndex, 0, inputBuffer.position(), presentationTimeUs, 0)
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Encode error: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * 将 NV12 数据转为 I420 格式写入 ByteBuffer。
     * NV12: Y plane + interleaved UV plane
     * I420: Y plane + U plane + V plane (separate)
     */
    private fun putI420(nv12: ByteArray, buf: java.nio.ByteBuffer, w: Int, h: Int) {
        val ySize = w * h
        val uvSize = ySize / 4
        // Y plane — bulk copy
        buf.put(nv12, 0, ySize)

        // UV de-interleave: use direct array access when possible (eliminates JNI overhead)
        if (buf.hasArray()) {
            val arr = buf.array()
            val base = buf.arrayOffset() + ySize
            for (i in 0 until uvSize) {
                arr[base + i] = nv12[ySize + i * 2]           // U
                arr[base + uvSize + i] = nv12[ySize + i * 2 + 1] // V
            }
            buf.position(ySize + uvSize * 2)
        } else {
            // Fallback: batch de-interleave via staging buffer
            val staging = ByteArray(minOf(uvSize, 8192))
            var srcOff = ySize
            var remaining = uvSize
            // U plane
            while (remaining > 0) {
                val chunk = minOf(remaining, staging.size)
                for (j in 0 until chunk) { staging[j] = nv12[srcOff]; srcOff += 2 }
                buf.put(staging, 0, chunk)
                remaining -= chunk
            }
            // V plane
            srcOff = ySize + 1; remaining = uvSize
            while (remaining > 0) {
                val chunk = minOf(remaining, staging.size)
                for (j in 0 until chunk) { staging[j] = nv12[srcOff]; srcOff += 2 }
                buf.put(staging, 0, chunk)
                remaining -= chunk
            }
        }
    }

    private fun startDrainThread() {
        drainThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
            drainEncoder()
        }, "H264Drain")
        drainThread?.start()
    }

    private fun drainEncoder() {
        val bufferInfo = MediaCodec.BufferInfo()
        var frameCount = 0
        var timeoutCount = 0
        var lastHeartbeat = 0L

        while (running.get()) {
            try {
                val enc = encoder ?: return
                val outputBufferIndex = enc.dequeueOutputBuffer(bufferInfo, 20000)

                if (outputBufferIndex >= 0) {
                  try {
                    val outputBuffer = enc.getOutputBuffer(outputBufferIndex)
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        val frame = frameProvider.obtainEmptyFrame()
                        if (frame != null && !frame.ensureCapacity(bufferInfo.size)) {
                            // Larger than any sane access unit: drop it and ask for a fresh keyframe
                            Log.w(tag, "Encoded frame ${bufferInfo.size}B exceeds the ${NativeFrame.MAX_FRAME_BYTES}B limit, dropping")
                            frameProvider.recycleFrame(frame)
                            requestSyncFrame()
                        } else if (frame != null) {
                            outputBuffer.position(bufferInfo.offset)
                            outputBuffer.get(frame.buffer, 0, bufferInfo.size)
                            frame.length = bufferInfo.size
                            frame.presentationTimeUs = bufferInfo.presentationTimeUs

                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                frameProvider.setSPSPPS(frame.buffer, frame.length)
                                frameProvider.recycleFrame(frame)
                            } else {
                                frameProvider.addFrame(frame)
                            }
                            frameCount++
                            timeoutCount = 0
                            if (frameCount <= 3 || frameCount % 300 == 0) {
                                Log.d(tag, "Frame #$frameCount: flags=${bufferInfo.flags}, size=${bufferInfo.size}, pts=${frame.presentationTimeUs}")
                            }
                        } else {
                            if (frameCount % 60 == 0) Log.w(tag, "Frame pool exhausted at drain count $frameCount")
                        }
                    }
                  } finally {
                    // Always hand the buffer back, otherwise the codec stalls once its output buffers run out
                    try { enc.releaseOutputBuffer(outputBufferIndex, false) } catch (_: Exception) {}
                  }
                } else {
                    timeoutCount++
                    if (timeoutCount % 100 == 0) {
                        Log.w(tag, "dequeueOutputBuffer result=$outputBufferIndex (timeout #$timeoutCount, drainFrames=$frameCount)")
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastHeartbeat > 5000) {
                    Log.d(tag, "Drain alive: frames=$frameCount, timeouts=$timeoutCount")
                    lastHeartbeat = now
                }
            } catch (e: Exception) {
                if (running.get()) Log.w(tag, "Drain loop error: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }
        Log.d(tag, "Drain thread exiting (sent $frameCount frames)")
    }

    fun updateBitrate(newBitrateMbps: Int) {
        synchronized(encoderLock) {
            val enc = encoder ?: return
            if (!running.get()) return
            try {
                val params = android.os.Bundle()
                params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrateMbps * 1000000)
                enc.setParameters(params)
                Log.d(tag, "Dynamically updated bitrate to ${newBitrateMbps} Mbps")
            } catch (e: Exception) {
                Log.e(tag, "Failed to update bitrate dynamically", e)
            }
        }
    }

    fun requestSyncFrame() {
        synchronized(encoderLock) {
            val enc = encoder ?: return
            if (!running.get()) return
            try {
                val params = android.os.Bundle()
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                enc.setParameters(params)
                Log.d(tag, "Requested dynamic I-Frame sync")
            } catch (e: Exception) {
                Log.e(tag, "Failed to request sync frame", e)
            }
        }
    }

    fun release() {
        running.set(false) 
        try { drainThread?.join(500) } catch (_: Exception) {}
        
        try {
            encoder?.stop()
            encoder?.release()
        } catch (e: Exception) {
            Log.w(tag, "Error stopping encoder: ${e.message}")
        }
        encoder = null
        inputSurface = null
        frameProvider.clear()
    }
}
