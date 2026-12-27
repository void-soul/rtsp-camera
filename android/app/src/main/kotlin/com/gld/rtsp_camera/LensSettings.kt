package com.gld.rtsp_camera

import android.hardware.camera2.CaptureRequest
import org.json.JSONObject

/** A missing focus distance means AF. Zero is a valid manual setting (infinity). */
internal data class LensSettings(
    val zoom: Float = 1f,
    val ev: Int = 0,
    val focus: Float? = null,
    val wb: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO,
    val effect: Int = CaptureRequest.CONTROL_EFFECT_MODE_OFF
) {
    fun encode(): String = JSONObject().put("zoom", zoom.toDouble()).put("ev", ev)
        .put("focus", focus?.toDouble()).put("wb", wb).put("effect", effect).toString()

    companion object {
        fun key(id: String, name: String) = "lens.$id.$name"

        fun restore(raw: String?, caps: CameraCapabilities, initialZoom: Float): LensSettings {
            val data = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            val zoom = data.optDouble("zoom").toFloat().takeIf { it.isFinite() && it > 0 } ?: initialZoom
            val focus = data.optDouble("focus").toFloat()
                .takeIf { caps.supportsManualFocus && it.isFinite() && it >= 0 }
                ?.coerceAtMost(caps.maxDiopters)
            return LensSettings(
                zoom.coerceIn(caps.minZoom, caps.maxZoom), data.optInt("ev").coerceIn(caps.minEv, caps.maxEv),
                focus, data.optInt("wb", -1).takeIf { it in caps.supportedWb } ?: CaptureRequest.CONTROL_AWB_MODE_AUTO,
                data.optInt("effect", -1).takeIf { it in caps.supportedEffects } ?: CaptureRequest.CONTROL_EFFECT_MODE_OFF
            )
        }
    }
}
