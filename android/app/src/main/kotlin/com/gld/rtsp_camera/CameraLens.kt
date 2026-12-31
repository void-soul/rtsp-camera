package com.gld.rtsp_camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager as SystemCameras
import android.os.Build
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import kotlin.math.hypot

internal enum class LensKind(val label: Int, val nameZh: String, val nameEn: String) {
    AUTO(R.string.lens_auto, "自动多摄", "Auto"),
    WIDE(R.string.lens_wide, "后置主摄", "Wide"),
    ULTRA(R.string.lens_ultra, "超广角", "Ultra Wide"),
    TELE(R.string.lens_tele, "长焦", "Telephoto"),
    FRONT(R.string.camera_front, "前置摄像头", "Front"),
    OTHER(R.string.camera_label, "其他摄像头", "Other")
}

internal object LensPolicy {
    // Comparing focal lengths alone misclassifies cameras with different sensor sizes.
    fun equivalent(focal: Float?, width: Float?, height: Float?): Double? {
        if (focal == null || width == null || height == null ||
            !focal.isFinite() || !width.isFinite() || !height.isFinite() ||
            focal <= 0 || width <= 0 || height <= 0) return null
        return focal * hypot(36.0, 24.0) / hypot(width.toDouble(), height.toDouble())
    }

    fun classify(mm: Double?, reference: Double?): LensKind {
        if (mm == null) return LensKind.OTHER
        val ratio = mm / (reference?.takeIf { it in 20.0..35.0 } ?: 26.0)
        return when {
            ratio < 0.8 -> LensKind.ULTRA
            ratio > 1.35 -> LensKind.TELE
            else -> LensKind.WIDE
        }
    }
}

internal data class CameraLens(
    val logicalId: String,
    val physicalId: String?,
    val selector: CameraSelector,
    val kind: LensKind,
    val caps: CameraCapabilities,
    val mm: Double?,
    val logicalZoom: Float? = null,
    val position: String = "back",
    val focalMm: Float? = null,
    val evStep: Float? = null
) {
    val pinned get() = physicalId != null && logicalZoom == null
    val key = if (physicalId == null) logicalId else "$logicalId/$physicalId"

    fun ownsZoom(ratio: Float, options: List<CameraLens>): Boolean {
        val start = logicalZoom ?: return true
        // Allow for accumulated rounding on the 0.05x ruler.
        val value = ratio + 0.001f
        return value >= start && options.none {
            val next = it.logicalZoom
            it.logicalId == logicalId && next != null && next > start && value >= next
        }
    }

    companion object {
        @OptIn(ExperimentalCamera2Interop::class)
        fun discover(context: Context, infos: List<CameraInfo>): List<CameraLens> {
            val manager = context.getSystemService(SystemCameras::class.java)
            val result = mutableListOf<CameraLens>()
            fun equivalent(c: C?): Double? {
                val size = c?.get(C.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
                return LensPolicy.equivalent(c[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull(),
                    size.width, size.height)
            }
            for (info in infos) {
                val id = Camera2CameraInfo.from(info).cameraId
                val selector = info.cameraSelector
                val base = CameraCapabilities.fromCameraInfo(info)
                val logical = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
                val mm = runCatching { equivalent(logical) }.getOrNull()
                val back = info.lensFacing == CameraSelector.LENS_FACING_BACK
                val step = info.exposureState.exposureCompensationStep.toFloat().takeIf { it.isFinite() && it > 0 }
                fun focalMm(c: C?) = c?.get(C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                    ?.takeIf { it.isFinite() && it > 0 }
                val physical = if (back && Build.VERSION.SDK_INT >= 28 && logical != null)
                    logical.physicalCameraIds.sorted().mapNotNull { pid ->
                        runCatching {
                            val raw = manager.getCameraCharacteristics(pid)
                            val caps = CameraCapabilities.fromCameraInfo(info, raw, base)
                            if (caps.supportedFps.isEmpty()) return@runCatching null
                            val focal = equivalent(raw)
                            val role = LensPolicy.classify(focal, mm)
                            // miro drops physical result metadata on pinned Camera2 streams.
                            // Keep its logical session open and verify the actual lens via capture results.
                            val zoom = if (Build.DEVICE == "miro" && Build.VERSION.SDK_INT >= 30) {
                                when (role) {
                                    LensKind.ULTRA -> base.minZoom
                                    LensKind.WIDE -> 1f
                                    LensKind.TELE -> 2.5f
                                    else -> null
                                }?.coerceIn(base.minZoom, base.maxZoom)
                            } else null
                            val effective = if (zoom == null) caps else base.copy(
                                durations = caps.durations, supportedFps = caps.supportedFps, hlg = caps.hlg)
                            CameraLens(id, pid, selector, role, effective, focal, zoom, focalMm = focalMm(raw), evStep = step)
                        }.onFailure { Log.w("CameraLens", "Unavailable physical camera $pid", it) }.getOrNull()
                    } else emptyList()
                val kind = when {
                    info.lensFacing == CameraSelector.LENS_FACING_FRONT -> LensKind.FRONT
                    !back -> LensKind.OTHER
                    physical.isNotEmpty() || info.isLogicalMultiCameraSupported -> LensKind.AUTO
                    else -> LensPolicy.classify(mm, null)
                }
                val position = if (back) "back" else if (kind == LensKind.FRONT) "front" else "other"
                result.add(CameraLens(id, null, selector, kind, base, mm, position = position,
                    focalMm = if (kind == LensKind.AUTO) null else focalMm(logical), evStep = step))
                result.addAll(physical)
            }
            return result.sortedBy { it.kind.ordinal }.map { lens ->
                val caps = lens.caps
                if (K80Pro.uhd60(Build.DEVICE, Build.MODEL, lens.key, caps.durations["3840x2160"], caps.supportedFps))
                    lens.copy(caps = caps.copy(verifiedUhd60 = true))
                else lens
            }
        }
    }
}
