package com.gld.rtsp_camera

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Build
import android.util.Log

/** The codec sets an upper limit. Live GOP reductions use one-shot keyframe requests. */
internal class GopPolicy(gop: Int, fps: Int, private val precise: Boolean) {
    private val rate = fps.coerceAtLeast(1)
    private var target = gop.coerceAtLeast(1)
    private var framesInGop = 0

    // A whole-second interval must round UP: a sync request can shorten it, never lengthen it.
    val hardwareGop = if (precise) target else ((target - 1) / rate + 1) * rate
    val seconds = EncoderTuning.keyframeSeconds(hardwareGop, rate)

    fun intervalMicros(): Long = hardwareGop * 1_000_000L / rate

    fun applyTo(format: MediaFormat) {
        // On miro, rounding 5/30 to 166667 us makes the driver insert an IDR
        // every SIX frames. Keep fractional requests below the next frame boundary.
        if (precise) format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL,
            if (Build.DEVICE == "miro") intervalMicros() / 1_000_000f else seconds)
        else format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, hardwareGop / rate)
    }

    /** StreamManager replaces this encoder for requests above [hardwareGop]. */
    fun updateGop(frames: Int) {
        target = frames.coerceIn(1, hardwareGop)
    }

    /** Request the next keyframe one frame ahead. Restart the count at each actual IDR,
     * and retry only once per interval if a device ignores a request. */
    fun shouldRequestSync(keyFrame: Boolean): Boolean {
        if (keyFrame) framesInGop = 0
        framesInGop++
        if (target >= hardwareGop || framesInGop < target) return false
        framesInGop = 0
        return true
    }
}

/**
 * Low-latency MediaCodec settings shared by the H.264 and H.265 encoders, and the
 * codec level each stream actually needs (a fixed level breaks 4K / 60 fps streams:
 * players reject them or buffer).
 */
object EncoderTuning {
    private const val TAG = "EncoderTuning"

    // H.264 Table A-1: level -> max macroblocks/s, max frame size (MBs), max bitrate (kbit/s, Main)
    private val AVC_LEVELS = listOf(
        Triple(CodecProfileLevel.AVCLevel31, longArrayOf(108_000, 3_600), 14_000L),
        Triple(CodecProfileLevel.AVCLevel32, longArrayOf(216_000, 5_120), 20_000L),
        Triple(CodecProfileLevel.AVCLevel4, longArrayOf(245_760, 8_192), 20_000L),
        Triple(CodecProfileLevel.AVCLevel41, longArrayOf(245_760, 8_192), 50_000L),
        Triple(CodecProfileLevel.AVCLevel42, longArrayOf(522_240, 8_704), 50_000L),
        Triple(CodecProfileLevel.AVCLevel5, longArrayOf(589_824, 22_080), 135_000L),
        Triple(CodecProfileLevel.AVCLevel51, longArrayOf(983_040, 36_864), 240_000L),
        Triple(CodecProfileLevel.AVCLevel52, longArrayOf(2_073_600, 36_864), 240_000L),
    )

    /**
     * Lowest H.264 level (High profile) that fits [width]x[height] at [fps] and [bitrateBps].
     * Returns the highest known level when nothing fits.
     */
    fun avcLevelFor(width: Int, height: Int, fps: Int, bitrateBps: Long): Int {
        val mbs = ((width + 15) / 16).toLong() * ((height + 15) / 16)
        val mbps = mbs * fps.coerceAtLeast(1)
        val kbps = bitrateBps / 1000
        for ((level, limits, maxBrMain) in AVC_LEVELS) {
            val maxBrHigh = maxBrMain * 5 / 4 // High profile allows 1.25x
            if (mbps <= limits[0] && mbs <= limits[1] && kbps <= maxBrHigh) return level
        }
        return AVC_LEVELS.last().first
    }

    // H.265 Table A-8 (High tier): level -> max luma samples/s, max luma picture size
    private val HEVC_LEVELS = listOf(
        Triple(CodecProfileLevel.HEVCHighTierLevel4, 66_846_720L, 2_228_224L),
        Triple(CodecProfileLevel.HEVCHighTierLevel41, 133_693_440L, 2_228_224L),
        Triple(CodecProfileLevel.HEVCHighTierLevel5, 267_386_880L, 8_912_896L),
        Triple(CodecProfileLevel.HEVCHighTierLevel51, 534_773_760L, 8_912_896L),
        Triple(CodecProfileLevel.HEVCHighTierLevel52, 1_069_547_520L, 8_912_896L),
    )

    /** Lowest H.265 High-tier level that fits [width]x[height] at [fps]. */
    fun hevcLevelFor(width: Int, height: Int, fps: Int): Int {
        val ps = width.toLong() * height
        val sr = ps * fps.coerceAtLeast(1)
        for ((level, maxSr, maxPs) in HEVC_LEVELS) {
            if (sr <= maxSr && ps <= maxPs) return level
        }
        return HEVC_LEVELS.last().first
    }

    /** True if the phone can encode H.265 in hardware. */
    fun hasHevcEncoder(): Boolean = try {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) } &&
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated
                else !info.name.startsWith("OMX.google") && !info.name.startsWith("c2.android")
        }
    } catch (e: Exception) { false }

    /** Seconds between keyframes for a GOP given in frames. */
    fun keyframeSeconds(gop: Int, fps: Int): Float = gop.coerceAtLeast(1).toFloat() / fps.coerceAtLeast(1)

    /** True if the codec advertises [profile] at [level] or above. */
    fun supportsProfileLevel(caps: MediaCodecInfo.CodecCapabilities?, profile: Int, level: Int): Boolean =
        caps?.profileLevels?.any { it.profile == profile && it.level >= level } ?: false

    /**
     * Rate control and low-latency keys. Each key is only set when the codec / OS supports it,
     * so an encoder that does not know a key is never handed one.
     */
    fun applyLowLatency(format: MediaFormat, caps: MediaCodecInfo.CodecCapabilities?, fps: Int) {
        // Constant bitrate keeps I-frame bursts from overflowing Wi-Fi; fall back to VBR on
        // encoders that do not offer CBR (configure() would otherwise fail or ignore it).
        val enc = caps?.encoderCapabilities
        val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        val vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        val mode = when {
            enc == null || enc.isBitrateModeSupported(cbr) -> cbr
            enc.isBitrateModeSupported(vbr) -> vbr
            else -> null
        }
        if (mode != null) format.setInteger(MediaFormat.KEY_BITRATE_MODE, mode)

        // Real-time priority: the codec schedules this session ahead of background work
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // No B-frames: each frame can be sent as soon as it is encoded
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // SPS/PPS in front of every keyframe: players joining mid-stream start at the next
            // keyframe instead of waiting for out-of-band parameter sets
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        Log.d(TAG, "Low-latency config: bitrateMode=$mode, priority=0, operatingRate=$fps")
    }

    /**
     * Picks the encoder for [mime]: a hardware codec that accepts [colorFormat] first, else a
     * software one. Returns the codec name and its capabilities, or null if none fits.
     */
    private val encoders by lazy {
        runCatching { android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
            .codecInfos.filter { it.isEncoder } }.getOrDefault(emptyList())
    }

    private data class Format(val w: Int, val h: Int, val fps: Int, val hevc: Boolean, val hdr: Boolean)
    private val limits = mutableMapOf<Format, Int>()

    @Synchronized
    fun maxRecordingBitrate(width: Int, height: Int, fps: Int, hevc: Boolean, hdr: Boolean): Int =
        limits.getOrPut(Format(width, height, fps, hevc, hdr)) {
            val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val encoder = selectEncoder(mime, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                width, height, fps, hdr, hardwareOnly = true)
            val maxBps = encoder?.second?.videoCapabilities?.bitrateRange?.upper?.let {
                K80Pro.hevcLimit(Build.DEVICE, Build.MODEL, encoder.first, width, height, fps, hdr, it)
            }
            val hardware = maxBps?.let { (it / 1_000_000).coerceAtLeast(1) } ?: 60
            RecordingRate.ceiling(width, height, fps, hevc, hardware)
        }

    fun selectEncoder(mime: String, colorFormat: Int, width: Int = 0, height: Int = 0,
                      fps: Int = 0, hdr: Boolean = false, hardwareOnly: Boolean = false):
        Pair<String, MediaCodecInfo.CodecCapabilities>? {
        return try {
            var hw: Pair<String, MediaCodecInfo.CodecCapabilities>? = null
            var sw: Pair<String, MediaCodecInfo.CodecCapabilities>? = null
            for (info in encoders) {
                if (!info.isEncoder || !info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
                val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: continue
                if (!caps.colorFormats.contains(colorFormat)) continue
                if (hdr && caps.profileLevels.none { it.profile == CodecProfileLevel.HEVCProfileMain10 }) continue
                if (width > 0 && !runCatching {
                        caps.videoCapabilities?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
                    }.getOrDefault(false)) continue
                val software = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isSoftwareOnly
                } else {
                    val n = info.name.lowercase()
                    n.startsWith("omx.google") || n.startsWith("c2.android") || n.contains(".sw.")
                }
                if (software) { if (!hardwareOnly && !hdr && sw == null) sw = info.name to caps }
                else if (hw == null) hw = info.name to caps
            }
            hw ?: sw
        } catch (e: Exception) {
            Log.w(TAG, "Encoder lookup failed for $mime", e)
            null
        }
    }
}
