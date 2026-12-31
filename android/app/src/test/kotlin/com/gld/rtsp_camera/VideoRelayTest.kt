package com.gld.rtsp_camera

import android.view.Surface
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoRelayTest {
    // What the vertex shader samples at bottom-left, bottom-right, top-left and top-right.
    private fun corners(m: FloatArray, rotation: Int, sensorDegrees: Int = 0): FloatArray {
        alignCameraTexture(m, rotation, sensorDegrees)
        return floatArrayOf(
            m[12], m[13],
            m[12] + m[0], m[13] + m[1],
            m[12] + m[4], m[13] + m[5],
            m[12] + m[0] + m[4], m[13] + m[1] + m[5]
        )
    }

    @Test fun outputAndBothPreviewSizesRespectTheSensorAspectRatio() {
        for ((input, portraitPreview) in listOf(
            VideoSize(3840, 2160) to VideoSize(360, 640),
            VideoSize(1920, 1080) to VideoSize(360, 640),
            VideoSize(4032, 3024) to VideoSize(480, 640),
            VideoSize(640, 480) to VideoSize(480, 640)
        )) {
            assertEquals(input, input.oriented(false))
            val portrait = input.oriented(true)
            assertEquals(VideoSize(input.height, input.width), portrait)
            assertEquals(input, input.rotated(180))
            assertEquals(portrait, input.rotated(90))
            assertEquals(portrait, input.rotated(270))
            assertEquals(portraitPreview, portrait.scaled(640))
            assertEquals(VideoSize(portraitPreview.width / 2, 320), portrait.scaled(320))
            assertEquals(VideoSize(640, portraitPreview.width), input.scaled(640))
        }
    }

    @Test fun portraitAndInvertedPortraitUseExactlyOneQuarterTurn() {
        val sensorTransform = floatArrayOf(
            0f,-1f,0f,0f, -1f,0f,0f,0f, 0f,0f,1f,0f, 1f,1f,0f,1f
        )
        val raw = floatArrayOf(
            1f,0f,0f,0f, 0f,-1f,0f,0f, 0f,0f,1f,0f, 0f,1f,0f,1f
        )
        for (matrix in listOf(sensorTransform, raw)) {
            assertArrayEquals(floatArrayOf(1f,1f, 1f,0f, 0f,1f, 0f,0f),
                corners(matrix.copyOf(), Surface.ROTATION_0, 90), 0f)
            assertArrayEquals(floatArrayOf(0f,0f, 0f,1f, 1f,0f, 1f,1f),
                corners(matrix.copyOf(), Surface.ROTATION_180, 270), 0f)
            assertArrayEquals(floatArrayOf(1f,0f, 0f,0f, 1f,1f, 0f,1f),
                corners(matrix.copyOf(), Surface.ROTATION_270, 180), 0f)
        }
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
            alignCameraTexture(m, rotation, sensorDegrees = 0)
            assertArrayEquals(original, m, 0f)
        }
    }
}
