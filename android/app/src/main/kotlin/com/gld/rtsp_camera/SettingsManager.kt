package com.gld.rtsp_camera

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager

class SettingsManager(context: Context) {
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    var cameraName: String
        get() = prefs.getString("camera_name", null) ?: SyncService.cameraID
        set(value) = prefs.edit().putString("camera_name", RecordingNames.parse(value)).apply()

    init {
        if (!prefs.contains("recording_bitrate")) {
            prefs.edit().putInt("recording_bitrate", savedBitrate().coerceIn(1, 60)).apply()
        }
    }

    // Keep the stored sensor selection stable. Codec limits use the actual raster.
    @Volatile internal var portraitOutput = false
    internal fun encodedSize(size: String) = if (portraitOutput) transposeSize(size) else size
    internal fun recordingLimit(size: String, fps: Int, hevc: Boolean): Int {
        val raster = encodedSize(size)
        return EncoderTuning.maxRecordingBitrate(raster.substringBefore('x').toInt(), raster.substringAfter('x').toInt(),
            fps, hevc, hdr)
    }
    val maxRecordingBitrate: Int get() = recordingLimit(resolution, fps, videoCodec == "h265")
    private val savedRecordingBitrate get() = prefs.getInt("recording_bitrate", 10)
    var recordingBitrate: Int
        get() = savedRecordingBitrate.coerceIn(1, maxRecordingBitrate)
        set(value) = prefs.edit().putInt("recording_bitrate", value).apply()
    val outputBitrate: Int get() = if (recordToDisk) recordingBitrate else bitrate

    // A preset may switch codecs. Preview the target format without changing preferences.
    fun profileBitrate(profile: StreamProfile, local: Boolean): Int {
        val limit = recordingLimit(resolution, fps, profile.codec == "h265")
        return if (local) savedRecordingBitrate.coerceIn(1, limit) else minOf(profile.bitrate, limit)
    }

    var recordToDisk: Boolean
        get() = prefs.getBoolean("record_to_disk", false)
        set(value) = prefs.edit().putBoolean("record_to_disk", value).apply()
    internal var movieSegment: MovieSegment
        get() = MovieSegment.parse(prefs.getString("movie_segment", null)) ?: MovieSegment.GB2
        set(value) = prefs.edit().putString("movie_segment", value.code).apply()
    var movieTree: String
        get() = prefs.getString("movie_tree", "") ?: ""
        set(value) = prefs.edit().putString("movie_tree", value).apply()

    var selectedLens: String
        get() = prefs.getString("selected_lens", "") ?: ""
        set(value) = prefs.edit().putString("selected_lens", value).apply()

    internal var shootingOrientation: ShootingOrientation
        get() = ShootingOrientation.parse(prefs.getString("shooting_orientation", null)) ?: ShootingOrientation.LANDSCAPE
        set(value) = prefs.edit().putString("shooting_orientation", value.key).apply()

    var resolution: String
        get() = prefs.getString("resolution", "1280x720") ?: "1280x720"
        set(value) { prefs.edit().putString("resolution", value).apply(); cachedWidth = -1; cachedHeight = -1 }

    @Volatile private var cachedWidth = -1
    @Volatile private var cachedHeight = -1
    fun getWidth(): Int {
        if (cachedWidth <= 0) { val parts = resolution.split("x"); cachedWidth = try { parts[0].toInt() } catch (e: Exception) { 1280 }; cachedHeight = try { parts[1].toInt() } catch (e: Exception) { 720 } }
        return cachedWidth
    }
    fun getHeight(): Int {
        if (cachedHeight <= 0) { val parts = resolution.split("x"); cachedWidth = try { parts[0].toInt() } catch (e: Exception) { 1280 }; cachedHeight = try { parts[1].toInt() } catch (e: Exception) { 720 } }
        return cachedHeight
    }

    var fps: Int
        get() = prefs.getString("fps", "30")?.toIntOrNull() ?: 30
        set(value) = prefs.edit().putString("fps", value.toString()).apply()

    var language: String
        get() = prefs.getString("language", "auto") ?: "auto"
        set(value) = prefs.edit().putString("language", value).apply()

    val maxBitrate: Int get() = minOf(60, maxRecordingBitrate)
    internal fun savedBitrate() = try { bitrateMbps(prefs.getString("bitrate", null)) }
        catch (_: ClassCastException) { bitrateMbps(prefs.getInt("bitrate", 10)) }

    var bitrate: Int
        get() = savedBitrate().coerceIn(1, maxBitrate)
        set(value) = prefs.edit().putString("bitrate", value.toString()).apply()

    var gop: Int
        get() = try {
            val value = prefs.getString("gop", "30")?.toIntOrNull() ?: 30
            gopFrames(value, prefs.getBoolean("gop_frames", false))
        } catch (e: Exception) {
            prefs.getInt("gop", 30)
        }
        set(value) = prefs.edit().putString("gop", value.toString()).putBoolean("gop_frames", true).apply()

    var queueCapacity: Int
        get() = try {
            prefs.getString("queue_capacity", "5")?.toInt() ?: 5
        } catch (e: Exception) {
            prefs.getInt("queue_capacity", 5)
        }
        set(value) = prefs.edit().putString("queue_capacity", value.toString()).apply()

    var rtspPort: Int
        get() = try {
            prefs.getString("rtsp_port", "9527")?.toInt() ?: 9527
        } catch (e: Exception) {
            prefs.getInt("rtsp_port", 9527)
        }
        set(value) = prefs.edit().putString("rtsp_port", value.toString()).apply()

    var rtspPath: String
        get() = prefs.getString("rtsp_path", "/live") ?: "/live"
        set(value) = prefs.edit().putString("rtsp_path", value).apply()

    // 编码器类型: h264 / h265 (h265为不稳定实验特性，默认h264)
    var videoCodec: String
        get() = prefs.getString("video_codec", "h264") ?: "h264"
        set(value) = prefs.edit().putString("video_codec", value).apply()

    // 声音与渲染开关
    var audioEnabled: Boolean
        get() = prefs.getBoolean("audio_enabled", true)
        set(value) = prefs.edit().putBoolean("audio_enabled", value).apply()

    var previewEnabled: Boolean
        get() = prefs.getBoolean("preview_enabled", true)
        set(value) = prefs.edit().putBoolean("preview_enabled", value).apply()

    var remotePreview: Boolean
        get() = prefs.getBoolean("remote_preview", false)
        set(value) = prefs.edit().putBoolean("remote_preview", value).apply()

    val previewStreamEnabled: Boolean get() = android.os.Build.VERSION.SDK_INT >= 29 &&
        remotePreview && !hdr && StreamPaths.distinct(rtspPath, previewPath)

    var previewPath: String
        get() = prefs.getString("preview_path", "/preview") ?: "/preview"
        set(value) = prefs.edit().putString("preview_path", value).apply()

    var perfMonitorEnabled: Boolean
        get() = prefs.getBoolean("perf_monitor_enabled", false)
        set(value) = prefs.edit().putBoolean("perf_monitor_enabled", value).apply()

    /** Lower the bitrate on packet loss. Off: always aim for the set bitrate. */
    var adaptiveBitrate: Boolean
        get() = prefs.getBoolean("adaptive_bitrate", true)
        set(value) = prefs.edit().putBoolean("adaptive_bitrate", value).apply()

    /** Pick codec, bitrate, GOP and queue from [StreamProfile] whenever size or frame rate change. */
    var streamMode: StreamMode
        get() = StreamMode.saved(prefs.getString("stream_mode", null), prefs.getBoolean("auto_profile", false))
        set(value) = prefs.edit().putString("stream_mode", value.name)
            .putBoolean("auto_profile", value != StreamMode.MANUAL).apply()

    val autoProfile get() = streamMode != StreamMode.MANUAL

    // The candidate lens owns its settings even before its first frame confirms the switch.
    private var imageLensId: String? = null
    private var imageCaps: CameraCapabilities? = null

    internal fun useImageLens(lens: CameraLens) {
        imageLensId = lens.key
        imageCaps = lens.caps
    }

    private fun imageKey(name: String) = LensSettings.key(imageLensId ?: selectedLens, name)

    internal fun loadControls(lens: CameraLens) = LensSettings.restore(
        prefs.getString(LensSettings.key(lens.key, "controls"), null), lens.caps, lens.logicalZoom ?: 1f)

    internal fun saveControls(id: String, settings: LensSettings) {
        prefs.edit().putString(LensSettings.key(id, "controls"), settings.encode()).apply()
    }

    // A remote switch to manual keeps this lens's effective exposure and stabilization.
    internal fun saveProfileImageSettings(currentIso: Int) {
        prefs.edit().putInt(imageKey("shutter"), shutter)
            .putInt(imageKey("sensor_iso"), currentIso)
            .putBoolean(imageKey("manual_iso"), shutter != 0 && imageCaps?.priority != true)
            .putBoolean(imageKey("low_light"), lowLight)
            .putBoolean(imageKey("stabilization"), stabilization).apply()
    }

    // Old global preferences seed each lens until the user customizes it.
    // Profile and format constraints only affect the effective value.
    var shutter: Int
        get() {
            val caps = imageCaps ?: return 0
            val speed = if (autoProfile) {
                streamMode.shutter
            } else prefs.getInt(imageKey("shutter"), prefs.getInt("shutter", 0))
            return if (caps.shutterAllowed(speed, fps)) speed else 0
        }
        set(value) = prefs.edit().putInt(imageKey("shutter"), value).apply()

    internal val sportsAutoIso get() = streamMode == StreamMode.SPORTS && shutter != 0
    internal val meterIso get() = sportsAutoIso && imageCaps?.priority == false

    var manualIso: Boolean
        get() = prefs.getBoolean(imageKey("manual_iso"), false)
        set(value) = prefs.edit().putBoolean(imageKey("manual_iso"),value).apply()

    var sensorIso: Int
        get() = prefs.getInt(imageKey("sensor_iso"), prefs.getInt("sensor_iso", 800))
        set(value) = prefs.edit().putInt(imageKey("sensor_iso"), value).apply()

    var antiBanding: Int
        get() = prefs.getInt(imageKey("anti_banding"), prefs.getInt("anti_banding",
            android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO))
        set(value) = prefs.edit().putInt(imageKey("anti_banding"), value).apply()

    var lowLight: Boolean
        get() = !autoProfile && imageCaps?.boost == true && fps <= 30 && !hdr && shutter == 0 &&
            prefs.getBoolean(imageKey("low_light"), prefs.getBoolean("low_light", false))
        set(value) = prefs.edit().putBoolean(imageKey("low_light"), value).apply()

    var hdr: Boolean
        get() = prefs.getBoolean("hlg10", false)
        set(value) = prefs.edit().putBoolean("hlg10", value).apply()

    var horizon: Boolean
        get() = prefs.getBoolean("horizon", false)
        set(value) = prefs.edit().putBoolean("horizon", value).apply()

    /** Master switch for optical and electronic stabilization. */
    var stabilization: Boolean
        get() = !autoProfile && prefs.getBoolean(imageKey("stabilization"), prefs.getBoolean("stabilization", true))
        set(value) = prefs.edit().putBoolean(imageKey("stabilization"), value).apply()

    /** Local IPv4 address the RTSP server listens on; empty = all interfaces. */
    var bindAddress: String
        get() = prefs.getString("bind_address", "") ?: ""
        set(value) = prefs.edit().putString("bind_address", value).apply()

    val useOIS: Boolean get() = prefs.getBoolean("use_ois", true)
    val useEIS: Boolean get() = prefs.getBoolean("use_eis", true)
    val useDistortionCorrection: Boolean get() = prefs.getBoolean("use_distortion", true)
    val edgeEnhancement: Int get() = try {
        prefs.getString("edge_mode", "1")?.toInt() ?: 1
    } catch(e: Exception) { 1 }

    companion object {
        // Legacy builds stored short intervals in seconds. New writes explicitly
        // use frames so an API value such as 3 survives a restart unchanged.
        internal fun gopFrames(value: Int, inFrames: Boolean) =
            if (!inFrames && value in 2..9 && value != 5) value * 30 else value

        internal fun bitrateMbps(saved: Any?, fallback: Int = 10): Int {
            val rate = saved?.toString()?.toIntOrNull() ?: return fallback
            return when {
                rate >= 1_000_000 -> rate / 1_000_000
                rate >= 1_000 -> rate / 1_000
                rate > 0 -> rate
                else -> fallback
            }
        }

        @Volatile
        private var instance: SettingsManager? = null
        fun getInstance(context: Context): SettingsManager {
            return instance ?: synchronized(this) {
                instance ?: SettingsManager(context.applicationContext).also { instance = it }
            }
        }
    }
}
