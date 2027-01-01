package com.gld.rtsp_camera

import android.graphics.Bitmap
import android.graphics.Color
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only used on cameras with manual exposure and no native shutter priority. */
internal object SportsMeter {
    // Sample a small grid away from the black edges. The central half has more weight.
    private inline fun mean(width: Int, height: Int, luma: (Int, Int) -> Int): Int {
        var sum = 0
        var weights = 0
        for (y in 1..8) for (x in 1..14) {
            val weight = if (x in 4..11 && y in 3..6) 3 else 1
            sum += weight * luma(width * x / 15, height * y / 9)
            weights += weight
        }
        return sum / weights
    }

    fun luma(data: ByteBuffer, width: Int, height: Int, stride: Int, pixelStride: Int): Int {
        val offset = data.position()
        val value = mean(width, height) { x, y -> data.get(offset + y * stride + x * pixelStride).toInt() and 255 }
        return ((value - 16) * 255 / 219).coerceIn(0, 255)
    }

    // Limit each correction to one stop. The dead band avoids hunting near the target.
    fun next(iso: Int, brightness: Int, range: IntRange): Int {
        val target = 108
        if (abs(brightness - target) <= 9) return iso.coerceIn(range)
        val gain = (target.toDouble() / brightness.coerceAtLeast(1)).coerceIn(0.5, 2.0)
        return (iso * gain).roundToInt().coerceIn(range)
    }

    fun initial(iso: Int, exposureNs: Long, range: IntRange): Int {
        if (iso <= 0 || exposureNs <= 0) return 800.coerceIn(range)
        return (iso * (exposureNs / 2_000_000.0)).roundToInt().coerceIn(range)
    }

    fun read(image: ImageProxy): Int {
        val plane = image.planes[0]
        return luma(plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride)
    }

    // A two-output camera can have only the encoder and the local TextureView.
    // Downsample on the GPU before reading pixels, without a full-resolution bitmap.
    fun preview(view: View, bitmap: Bitmap): Int? {
        if (view is TextureView && view.isAvailable) {
            val frame = view.getBitmap(bitmap) ?: return null
            return mean(frame.width, frame.height) { x, y ->
                val rgb = frame.getPixel(x, y)
                (54 * Color.red(rgb) + 183 * Color.green(rgb) + 19 * Color.blue(rgb)) shr 8
            }
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            preview(view.getChildAt(i), bitmap)?.let { return it }
        }
        return null
    }
}
