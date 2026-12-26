package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CapturePolicyTest {
    @Test fun presetsMatchIos() {
        fun profile(mode: StreamMode, hdr: Boolean = false) = StreamProfile(3840, 2160, 60, true, mode, hdr)
        for ((mode, rate, key) in listOf(
            Triple(StreamMode.ENDURANCE, 20, 60), Triple(StreamMode.BALANCED, 25, 30),
            Triple(StreamMode.SPORTS, 40, 5)
        )) {
            val p = profile(mode)
            assertEquals(rate, p.bitrate)
            assertEquals(key, p.gop)
            assertEquals(10, p.queue)
            assertEquals("h265", p.codec)
        }
        assertEquals(45, profile(StreamMode.SPORTS, true).bitrate)
        assertEquals(24, profile(StreamMode.ENDURANCE, true).bitrate)
        assertEquals(30, profile(StreamMode.BALANCED, true).bitrate)
        assertEquals(500, profile(StreamMode.SPORTS).shutter)
        assertEquals(1000, StreamProfile(1920,1080,120,true,StreamMode.SPORTS).shutter)
        assertEquals(60, StreamProfile(3840,2160,120,true,StreamMode.SPORTS).bitrate)
    }

    @Test fun fractionalGopDoesNotRoundIntoAnotherFrame() {
        assertEquals(166666L, GopPolicy(5, 30, true).intervalMicros())
        assertEquals(83333L, GopPolicy(5, 60, true).intervalMicros())
        assertEquals(1000000L, GopPolicy(30, 30, true).intervalMicros())
    }

    @Test fun preservesLegacySelection() {
        assertEquals(StreamMode.BALANCED, StreamMode.saved(null, true))
        assertEquals(StreamMode.MANUAL, StreamMode.saved(null, false))
        assertEquals(StreamMode.SPORTS, StreamMode.saved("SPORTS", false))
        assertEquals(StreamMode.MANUAL, StreamMode.saved("UNKNOWN", true))
    }

    @Test fun filtersPerResolution() {
        val advertised = listOf(15,24,30,60,120)
        assertEquals(listOf(15,24,30), CapturePolicy.rates(advertised,33_333_333))
        assertEquals(listOf(15,24,30,60), CapturePolicy.rates(advertised,16_683_334))
        assertEquals(listOf(15,24,30), CapturePolicy.rates(advertised,0))
        assertTrue(CapturePolicy.rates(advertised,-1).isEmpty())
        assertEquals(30, CapturePolicy.fallback(listOf(15,30,60),55))
        assertEquals(15, CapturePolicy.fallback(listOf(15,30,60),10))
        assertNull(CapturePolicy.fallback(emptyList(),60))
    }

    @Test fun manualExposureFitsFrameAndSensor() {
        assertFalse(CapturePolicy.validShutter(50,60,10,100_000_000))
        assertTrue(CapturePolicy.validShutter(500,60,10,100_000_000))
        assertFalse(CapturePolicy.validShutter(500,60,3_000_000,100_000_000))
        assertFalse(CapturePolicy.validShutter(0,60,10,100_000_000))
    }

    @Test fun acceptsDistinctPathsOnly() {
        assertEquals("/cam/live",StreamPaths.normalize(" cam/live/ "))
        for (bad in listOf("/", "test track", "a/../b", "/cam?auth", "live\r\nCSeq: 4"))
            assertNull(StreamPaths.normalize(bad))
        assertTrue(StreamPaths.distinct("/live","/preview"))
        assertFalse(StreamPaths.distinct("/live","/live/track1"))
        assertFalse(StreamPaths.distinct("/live","/live"))
    }
}
