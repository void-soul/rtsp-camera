package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CameraLensTest {
    @Test fun rearRolesUseFieldOfViewRatherThanRawFocalLengths() {
        val wide = LensPolicy.equivalent(5.85f, 8.258f, 6.193f)
        val ultra = LensPolicy.equivalent(1.86f, 4.198f, 3.154f)
        val tele = LensPolicy.equivalent(9f, 5.243f, 3.932f)
        assertEquals(LensKind.WIDE, LensPolicy.classify(wide, wide))
        assertEquals(LensKind.ULTRA, LensPolicy.classify(ultra, wide))
        assertEquals(LensKind.TELE, LensPolicy.classify(tele, wide))
        assertEquals(LensKind.WIDE, LensPolicy.classify(25.0, 14.0))
        assertEquals(LensKind.OTHER, LensPolicy.classify(null, wide))
        assertNull(LensPolicy.equivalent(1f, 0f, null))
        assertNull(LensPolicy.equivalent(Float.NaN, 2f, 1f))
    }

    @Test fun physicalLensCantAddFormatsOrExceedTheLogicalCameraRate() {
        val logical = CameraCapabilities(supportedFps = listOf(15, 30, 60),
            durations = mapOf("3840x2160" to 33333333L, "1920x1080" to 16666666L, "1280x720" to 16666666L))
        val physical = CameraCapabilities(supportedFps = listOf(24, 30, 60), hlg = true,
            durations = mapOf("3840x2160" to 16666666L, "1920x1080" to 33333333L, "640x480" to 16666666L))
        val caps = physical.restrictTo(logical)
        assertEquals(listOf(30), caps.rates("3840x2160"))
        assertEquals(listOf(30), caps.rates("1920x1080"))
        assertTrue(caps.rates("1280x720").isEmpty())
        assertTrue(caps.rates("640x480").isEmpty())
        assertFalse(caps.hlg)
    }

    @Test fun missingPhysicalMetadataDoesNotSilentlyEnableEverySize() {
        val base = CameraCapabilities(durations = mapOf("1920x1080" to 16666666L))
        val missing = CameraCapabilities().restrictTo(base)
        assertTrue(missing.rates("3840x2160").isEmpty())
        val unknownDuration = CameraCapabilities(durations = mapOf("1920x1080" to 0L)).restrictTo(base)
        assertEquals(listOf(15, 24, 30), unknownDuration.rates("1920x1080"))
    }
}
