package com.gld.rtsp_camera

import android.view.Surface
import org.junit.Assert.*
import org.junit.Test

class CaptureOrientationTest {
    @Test fun onlySupportedModeNamesCanBeSentToTheCamera() {
        for (mode in ShootingOrientation.entries) {
            val command = CameraCommand.parse("""{"orientation":"${mode.key}"}""".toByteArray())
            assertEquals(CameraCommand.Orientation(mode), command)
        }
        for (invalid in listOf("90", "true", "null", "\"Portrait\"", "\"vertical\"", "\"auto\",\"zoom\":2")) {
            assertNull(CameraCommand.parse("""{"orientation":$invalid}""".toByteArray()))
        }
    }

    @Test fun fixedDirectionIgnoresMotionAndSurvivesRestart() {
        var saved = ShootingOrientation.LANDSCAPE
        val framing = CaptureOrientation(saved) { saved = it }
        assertEquals(Surface.ROTATION_90, framing.rotation)
        assertTrue(framing.select(ShootingOrientation.PORTRAIT))
        framing.sample(9f, 0f, 0)
        framing.sample(9f, 0f, 500_000_000)
        assertTrue(framing.portrait)
        assertTrue(CaptureOrientation(saved).portrait)
        assertEquals("1080x1920", transposeSize("1920x1080"))
        assertEquals("3024x4032", transposeSize("4032x3024"))
    }

    @Test fun flatAndDiagonalReadingsCancelPendingTurns() {
        val framing = CaptureOrientation(ShootingOrientation.AUTO)
        framing.sample(0f, 9f, 0)
        framing.sample(0f, 0f, 400_000_000)
        framing.sample(0f, 9f, 600_000_000)
        framing.sample(7f, 7f, 900_000_000)
        framing.sample(0f, 9f, 1_000_000_000)
        assertFalse(framing.portrait)
        framing.sample(0f, 9f, 1_400_000_000)
        assertTrue(framing.portrait)
    }

    @Test fun lockRejectsSettingsAndIgnoresMotionUntilNewStableSamples() {
        val framing = CaptureOrientation(ShootingOrientation.AUTO)
        val directions = mutableListOf<Int>()
        framing.onChange = { if (it) directions.add(framing.rotation) }
        framing.sample(-9f, 0f, 0)
        framing.sample(-9f, 0f, 400_000_000)
        framing.lock()
        assertFalse(framing.select(ShootingOrientation.PORTRAIT))
        assertFalse(framing.followsGravity)
        framing.sample(0f, -9f, 500_000_000)
        framing.sample(0f, -9f, 900_000_000)
        assertEquals(Surface.ROTATION_270, framing.rotation)
        framing.unlock()
        framing.sample(0f, -9f, 1_000_000_000)
        assertFalse(framing.portrait)
        framing.sample(0f, -9f, 1_400_000_000)
        assertEquals(listOf(Surface.ROTATION_270, Surface.ROTATION_180), directions)
        assertEquals(ShootingOrientation.AUTO, framing.mode)
        assertEquals(ShootingOrientation.PORTRAIT, framing.effective)
    }
}
