package com.gld.rtsp_camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FinderCameraTest {
    @Test fun reserveDirectRecordingPreviewOnlyWhenRequested() {
        fun reserve(enabled: Boolean) = reserveFinderSurface(
            encoderBound = true, screen = true, recording = true, uhd60 = true,
            wanted = false, width = 3840, directRecordingPreview = enabled)
        assertFalse(reserve(false))
        assertTrue(reserve(true))
    }

    @Test fun standbyWithoutLocalPreviewOnlyOpensForActualDemand() {
        fun reserve(screen: Boolean, wanted: Boolean) = reserveFinderSurface(
            encoderBound = false, screen = screen, recording = false, uhd60 = false,
            wanted = wanted, width = 3840)

        assertFalse(reserve(screen = false, wanted = false))
        assertTrue(reserve(screen = false, wanted = true))
        // Keep the same set of camera outputs throughout an on-screen preview.
        assertTrue(reserve(screen = true, wanted = false))
        assertTrue(reserve(screen = true, wanted = true))
    }

    @Test fun rtspAndUhd60NeverAddAnAnalysisSurface() {
        for (wanted in listOf(false, true)) {
            for (screen in listOf(false, true)) {
                assertFalse(reserveFinderSurface(encoderBound = true, screen = screen,
                    recording = false, uhd60 = false, wanted = wanted, width = 1280))
                assertFalse(reserveFinderSurface(encoderBound = true, screen = screen,
                    recording = true, uhd60 = true, wanted = wanted, width = 3840))
            }
        }
    }

    @Test fun onlyOrdinaryRecordingReservesAnUnusedAnalysisSurfaceForLateViewers() {
        fun reserve(width: Int, wanted: Boolean) = reserveFinderSurface(
            encoderBound = true, screen = true, recording = true, uhd60 = false,
            wanted = wanted, width = width)

        assertTrue(reserve(width = 1920, wanted = false))
        assertTrue(reserve(width = 1920, wanted = true))
        assertFalse(reserve(width = 2560, wanted = false))
        assertFalse(reserve(width = 3840, wanted = false))
        assertTrue(reserve(width = 3840, wanted = true))
    }

    @Test fun aSpareAnalysisSurfaceNeverDisplacesTheLocalRecordingMonitor() {
        val candidates = cameraOutputOptions("encoder", "screen", "remote", preferRemote = false)
        assertEquals(listOf(listOf("screen", "encoder", "remote"),
            listOf("screen", "encoder"), listOf("encoder")), candidates)
    }
}
