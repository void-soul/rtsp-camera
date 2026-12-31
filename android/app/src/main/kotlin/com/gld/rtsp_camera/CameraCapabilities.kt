package com.gld.rtsp_camera

import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.camera.core.DynamicRange
import androidx.camera.core.CameraInfo
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop

/**
 * 当前摄像头的硬件能力信息。
 */
data class CameraCapabilities(
    /** 支持的帧率列表 */
    val supportedFps: List<Int> = listOf(15, 24, 30, 60),
    /** 是否支持闪光灯 */
    val hasFlash: Boolean = false,
    /** 变焦最小值 */
    val minZoom: Float = 1.0f,
    /** 变焦最大值 */
    val maxZoom: Float = 1.0f,
    /** 曝光补偿最小值 */
    val minEv: Int = 0,
    /** 曝光补偿最大值 */
    val maxEv: Int = 0,
    /** 支持的白平衡模式列表 */
    val supportedWb: List<Int> = listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO),
    /** 支持的效果/滤镜列表 */
    val supportedEffects: List<Int> = listOf(CaptureRequest.CONTROL_EFFECT_MODE_OFF),
    /** 是否支持手动对焦 */
    val supportsManualFocus: Boolean = false,
    val supportsAutoFocus: Boolean = false,
    val maxDiopters: Float = 0f,
    val durations: Map<String, Long> = emptyMap(),
    val antiBanding: List<Int> = emptyList(),
    val ois: Boolean = false,
    val eis: Boolean = false,
    val sportsScene: Boolean = false,
    val priority: Boolean = false,
    val iso: IntRange? = null,
    val minNs: Long = 0,
    val maxNs: Long = 0,
    val hlg: Boolean = false,
    val verifiedUhd60: Boolean = false,
    val boost: Boolean = false
) {
    fun shutterAllowed(speed: Int, fps: Int) = (priority || iso != null) &&
        CapturePolicy.validShutter(speed, fps, minNs, maxNs)

    internal fun shutterOptions(fps: Int) = shutterPresets.filter { it == 0 || shutterAllowed(it, fps) }

    // A priority-capable sensor still uses auto exposure until ISO is locked.
    internal fun autoExposure(shutter: Int, manualIso: Boolean) =
        shutter == 0 || (priority && !(manualIso && iso != null))

    fun rates(size: String): List<Int> {
        val rates = CapturePolicy.rates(supportedFps, durations[size] ?: if (durations.isEmpty()) 0L else -1L)
        return if (verifiedUhd60 && size == "3840x2160") rates + 60 else rates
    }

    fun encoderSupports(size: String, fps: Int, hevc: Boolean, hdr: Boolean = false,
                        hardwareOnly: Boolean = false): Boolean {
        if (hdr && (!hlg || !hevc || (verifiedUhd60 && size == "3840x2160" && fps == 60))) return false
        val w = size.substringBefore('x').toIntOrNull() ?: return false
        val h = size.substringAfter('x').toIntOrNull() ?: return false
        return EncoderTuning.selectEncoder(
            if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface, w, h, fps, hdr, hardwareOnly) != null
    }

    // CameraX negotiates streams and AE through the logical device even for
    // a physical output. Neither side can increase the other's frame rate.
    internal fun restrictTo(logical: CameraCapabilities): CameraCapabilities {
        val sizes = durations.filterKeys { it in logical.durations }.mapValues { (size, time) ->
            val other = logical.durations.getValue(size)
            if (time <= 0L || other <= 0L) 0L else maxOf(time, other)
        }
        return copy(
            durations = sizes,
            supportedFps = if (sizes.isEmpty()) emptyList() else supportedFps.filter { it in logical.supportedFps },
            hlg = hlg && logical.hlg
        )
    }

    companion object {
        private const val TAG = "CameraCapabilities"
        private val shutterPresets = listOf(0, 24, 25, 30, 50, 60, 100, 120, 125, 200, 250, 320, 400,
            500, 640, 800, 1000, 1250, 1600, 2000, 3200, 4000, 8000)

        @OptIn(ExperimentalCamera2Interop::class)
        fun fromCameraInfo(
            cameraInfo: CameraInfo,
            physical: CameraCharacteristics? = null,
            logical: CameraCapabilities? = null
        ): CameraCapabilities {
            val hasFlash = cameraInfo.hasFlashUnit() && physical?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != false

            val zoomState = cameraInfo.zoomState.value
            val zMin = if (physical == null) zoomState?.minZoomRatio ?: 1f else 1f
            val zMax = minOf(zoomState?.maxZoomRatio ?: 1f, physical?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: Float.MAX_VALUE)

            val evRange = cameraInfo.exposureState.exposureCompensationRange

            var fpsList = listOf(30)
            val durations = mutableMapOf<String, Long>()
            val info = Camera2CameraInfo.from(cameraInfo)
            fun <T> get(key: CameraCharacteristics.Key<T>) = runCatching {
                if (physical != null) physical[key] else info.getCameraCharacteristic(key)
            }.getOrNull()
            val map = get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map != null) {
                runCatching { map.getOutputSizes(MediaCodec::class.java) }.getOrNull()?.forEach { size ->
                    durations[size.toString()] = runCatching {
                        map.getOutputMinFrameDuration(MediaCodec::class.java, size)
                    }.getOrDefault(0L)
                }
            }
            val manual = get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
            val exposure = get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val sensitivity = get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            var wbList = listOf(CaptureRequest.CONTROL_AWB_MODE_AUTO)
            var effectList = listOf(CaptureRequest.CONTROL_EFFECT_MODE_OFF)
            var supportsManualFocus = false
            var supportsAutoFocus = false

            try {

                
                // 1. 获取支持的帧率上限列表
                val fpsRanges = get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                if (fpsRanges != null) {
                    val uppers = fpsRanges.map { it.upper }.distinct().sorted()
                    if (uppers.isNotEmpty()) {
                        fpsList = uppers
                    }
                }

                // 2. 获取支持的白平衡模式
                val awbModes = get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
                if (awbModes != null) {
                    wbList = awbModes.toList()
                }

                // 3. 获取支持的效果模式
                val effects = get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
                if (effects != null) {
                    effectList = effects.toList()
                }

                // 4. 判断是否支持手动对焦
                val minFocusDist = get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)
                val afModes = get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                supportsAutoFocus = afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true
                val hasManualAFMode = afModes?.contains(CaptureRequest.CONTROL_AF_MODE_OFF) ?: false
                // 最小焦距 > 0 (如果是0表示固定焦点镜头) 且 支持 CONTROL_AF_MODE_OFF
                supportsManualFocus = (minFocusDist != null && minFocusDist > 0.0f) && hasManualAFMode
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse Camera2 characteristics", e)
            }

            return CameraCapabilities(
                supportedFps = fpsList,
                hasFlash = hasFlash,
                minZoom = zMin,
                maxZoom = zMax,
                minEv = evRange.lower,
                maxEv = evRange.upper,
                supportedWb = wbList,
                supportedEffects = effectList,
                supportsManualFocus = supportsManualFocus,
                supportsAutoFocus = supportsAutoFocus,
                maxDiopters = get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                durations = durations,
                antiBanding = get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)?.toList().orEmpty(),
                ois = get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true,
                eis = get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                    ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true,
                sportsScene = get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                    ?.contains(CaptureRequest.CONTROL_SCENE_MODE_SPORTS) == true,
                priority = Build.VERSION.SDK_INT >= 36 && get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES)
                    ?.contains(CaptureRequest.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY) == true,
                minNs = exposure?.lower ?: 0L, maxNs = exposure?.upper ?: 0L,
                iso = if (manual && sensitivity != null) sensitivity.lower..sensitivity.upper else null,
                hlg = Build.VERSION.SDK_INT >= 33 && runCatching {
                    DynamicRange.HLG_10_BIT in cameraInfo.querySupportedDynamicRanges(setOf(DynamicRange.HLG_10_BIT)) &&
                        (physical == null || physical[CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES]
                            ?.supportedProfiles?.contains(android.hardware.camera2.params.DynamicRangeProfiles.HLG10) == true)
                }.getOrDefault(false),
                boost = Build.VERSION.SDK_INT >= 35 && cameraInfo.isLowLightBoostSupported
            ).let { if (logical == null) it else it.restrictTo(logical) }
        }
    }
}

