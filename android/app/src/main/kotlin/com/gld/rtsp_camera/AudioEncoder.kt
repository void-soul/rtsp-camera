package com.gld.rtsp_camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10

/** PCM16 peak with a short release so UI polling can still see transients. */
internal class AudioPeak {
    @Volatile private var level = -96.0
    @Volatile private var last = Long.MIN_VALUE

    fun accept(samples: ByteBuffer, count: Int, now: Long) {
        if (count < 2) return
        samples.order(ByteOrder.nativeOrder())
        var peak = 0
        for (i in 0 until count - 1 step 2) peak = maxOf(peak, abs(samples.getShort(i).toInt()))
        val current = if (peak == 0) -96.0 else 20.0 * log10(peak / 32768.0)
        val previous = last
        level = if (previous == Long.MIN_VALUE || now - previous >= 1_000_000_000L) current
            else maxOf(current, level - (now - previous) * 24.0 / 1e9)
        last = now
    }

    fun read(now: Long): Double? {
        val stamp = last
        return if (stamp != Long.MIN_VALUE && now - stamp < 1_000_000_000L) level else null
    }
}

class AudioEncoder(private val frameProvider: AudioFrameProvider) {
    private val peak = AudioPeak()
    internal val peakDbfs get() = if (running.get()) peak.read(System.nanoTime()) else null
    internal var movie: MovieRecorder? = null
    private val tag = "AudioEncoder"
    private var encoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private val timestamp = android.media.AudioTimestamp()
    var onError: (() -> Unit)? = null

    fun start(context: Context): Boolean {
        if (running.get()) return true
        // PLAY can arrive long after the server advertised the audio track.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError?.invoke()
            return false
        }
        running.set(true)
        
        val sampleRate = 44100
        try {
            val bufferSize = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2
            check(bufferSize > 0) { "Invalid recording buffer size" }
            audioRecord = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize)
            
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 64000)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
            format.setInteger("aac-encoding-adts-enabled", 0)

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder?.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder?.start()
            audioRecord?.startRecording()
            check(audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: Exception) {
            Log.e(tag, "Failed to start audio encoder", e)
            stop()
            onError?.invoke()
            return false
        }

        thread = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            var movieFormat: MediaFormat? = null
            var framesRead = 0L
            var lastPtsUs = 0L
            while (running.get()) {
                try {
                    val enc = encoder ?: break
                    val inputIndex = enc.dequeueInputBuffer(10000)
                    if (inputIndex >= 0) {
                        val inputBuffer = checkNotNull(enc.getInputBuffer(inputIndex))
                        inputBuffer.clear()
                        val ar = audioRecord
                        val read = if (ar != null && ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            ar.read(inputBuffer, inputBuffer.remaining())
                        } else -1
                        if (!running.get()) break
                        check(read >= 0) { "AudioRecord read failed ($read)" }
                        val count = read
                        peak.accept(inputBuffer, count, System.nanoTime())
                        val samples = count / 2 // 16-bit mono
                        val ptsUs = maxOf(lastPtsUs + 1, captureTimeUs(ar, framesRead, samples, sampleRate))
                        lastPtsUs = ptsUs
                        framesRead += samples
                        enc.queueInputBuffer(inputIndex, 0, count, ptsUs, 0)
                    }

                    var outputIndex = enc.dequeueOutputBuffer(bufferInfo, 10000)
                    while (outputIndex >= 0) {
                        try {
                            if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val outputBuffer = checkNotNull(enc.getOutputBuffer(outputIndex))
                                val writer = movie
                                if (writer != null) {
                                    val format = movieFormat ?: enc.outputFormat.also { movieFormat = it }
                                    outputBuffer.position(bufferInfo.offset)
                                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                    writer.offer(false, format, outputBuffer, bufferInfo.presentationTimeUs, false)
                                }
                                val frame = if (writer == null) frameProvider.obtainEmptyFrame() else null
                                if (frame != null) {
                                    try {
                                        check(bufferInfo.size <= frame.buffer.size) { "Oversized AAC packet" }
                                        outputBuffer.get(frame.buffer, 0, bufferInfo.size)
                                        frame.length = bufferInfo.size
                                        frame.presentationTimeUs = bufferInfo.presentationTimeUs
                                    } catch (e: Exception) {
                                        frameProvider.recycleFrame(frame)
                                        throw e
                                    }
                                    frameProvider.addFrame(frame, running)
                                }
                            }
                        } finally {
                            enc.releaseOutputBuffer(outputIndex, false)
                        }
                        outputIndex = enc.dequeueOutputBuffer(bufferInfo, 0)
                    }
                } catch (e: Exception) {
                    if (running.getAndSet(false)) {
                        Log.e(tag, "Encoding error", e)
                        onError?.invoke()
                    }
                    break
                }
            }
        }
        thread?.start()
        Log.d(tag, "Audio encoder started")
        return true
    }

    /**
     * When the first of [samples] just-read samples was recorded, on the same clock as the video
     * frames (System.nanoTime). elapsedRealtime also counts time asleep, which put audio and video
     * hours apart on a phone that had slept.
     */
    private fun captureTimeUs(record: AudioRecord?, firstFrame: Long, samples: Int, rate: Int): Long {
        val fallback = System.nanoTime() / 1000 - samples * 1_000_000L / rate
        if (record == null || samples == 0) return fallback
        val at = timestamp
        if (record.getTimestamp(at, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) != AudioRecord.SUCCESS) return fallback
        val measured = at.nanoTime / 1000 + (firstFrame - at.framePosition) * 1_000_000L / rate
        // Some devices report nonsense here; the recorder never holds more than a moment of audio
        return if (kotlin.math.abs(measured - fallback) < 500_000) measured else fallback
    }

    fun stop() {
        running.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { thread?.join(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        try { audioRecord?.release() } catch (_: Exception) {}
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        audioRecord = null
        encoder = null
        Log.d(tag, "Audio encoder stopped")
    }
}
