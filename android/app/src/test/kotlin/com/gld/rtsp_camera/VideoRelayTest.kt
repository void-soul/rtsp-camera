package com.gld.rtsp_camera

import android.view.Surface
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class VideoRelayTest {
    // What the vertex shader samples at bottom-left, bottom-right, top-left and top-right.
    private fun corners(m: FloatArray, rotation: Int): FloatArray {
        alignCameraTexture(m, rotation)
        return floatArrayOf(
            m[12], m[13],
            m[12] + m[0], m[13] + m[1],
            m[12] + m[4], m[13] + m[5],
            m[12] + m[0] + m[4], m[13] + m[1] + m[5]
        )
    }

    @Test fun bothLandscapeRotationsRestoreUprightCameraPixels() {
        val upright = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        val clockwise = floatArrayOf(
            0f,-1f,0f,0f, -1f,0f,0f,0f, 0f,0f,1f,0f, 1f,1f,0f,1f
        )
        val counterClockwise = floatArrayOf(
            0f,1f,0f,0f, 1f,0f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f
        )
        assertArrayEquals(upright, corners(clockwise, Surface.ROTATION_90), 0f)
        assertArrayEquals(upright, corners(counterClockwise, Surface.ROTATION_270), 0f)
    }

    @Test fun preservesAsymmetricProducerCropAndFrontCameraMirror() {
        val mirrored = floatArrayOf(
            0f,-.5f,0f,0f, .75f,0f,0f,0f, 0f,0f,1f,0f, .125f,.875f,0f,1f
        )
        assertArrayEquals(
            floatArrayOf(.875f,.875f, .125f,.875f, .875f,.375f, .125f,.375f),
            corners(mirrored, Surface.ROTATION_90), 0f
        )
    }

    @Test fun alignedTextureDoesNotGetRotatedTwice() {
        val original = floatArrayOf(
            .8f,0f,0f,0f, 0f,-.9f,0f,0f, 0f,0f,1f,0f, .1f,.95f,0f,1f
        )
        for (rotation in listOf(Surface.ROTATION_0, Surface.ROTATION_90, Surface.ROTATION_270)) {
            val m = original.copyOf()
            alignCameraTexture(m, rotation)
            assertArrayEquals(original, m, 0f)
        }
    }
}
