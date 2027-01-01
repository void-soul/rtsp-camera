package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CapturePolicyTest {
    @Test fun sportsKeepsTwoMillisecondsAcrossFrameRates() {
        val caps = CameraCapabilities(iso = 50..3200, minNs = 100_000, maxNs = 30_000_000)
        for (fps in listOf(24, 30, 60, 120, 240)) {
            val speed = StreamProfile(1920, 1080, fps, true, StreamMode.SPORTS).shutter
            assertEquals(500, speed)
            assertTrue(caps.shutterAllowed(speed, fps))
            assertTrue(caps.copy(iso = null, priority = true).shutterAllowed(speed, fps))
            assertFalse(caps.copy(minNs = 3_000_000).shutterAllowed(speed, fps))
            assertFalse(caps.copy(iso = null).shutterAllowed(speed, fps))
        }
    }

    @Test fun sportsGainTracksLightWithinSensorLimits() {
        val range = 50..3188
        assertEquals(2000, SportsMeter.initial(400, 10_000_000, range))
        assertEquals(3188, SportsMeter.initial(800, 16_666_667, range))
        assertEquals(800, SportsMeter.next(400, 0, range))
        assertEquals(200, SportsMeter.next(400, 255, range))
        for (luma in 99..117) assertEquals(400, SportsMeter.next(400, luma, range))
        assertEquals(50, SportsMeter.next(60, 255, range))
        assertEquals(3188, SportsMeter.next(3000, 10, range))
    }

    @Test fun sportsMeterReadsPaddedYPlaneWithoutMovingBuffer() {
        val buffer = java.nio.ByteBuffer.allocate(96 * 18 + 4)
        buffer.position(4)
        for (y in 0 until 18) for (x in 0 until 32)
            buffer.put(4 + y * 96 + x * 2, 235.toByte())
        assertEquals(255, SportsMeter.luma(buffer, 32, 18, 96, 2))
        assertEquals(4, buffer.position())
    }

    @Test fun verifiedUhdLimitsAreNotGeneralized() {
        fun supported(model: String = "24122RKC7C", lens: String = "0", ns: Long? = 33_333_333L,
                      fps: List<Int> = listOf(30,60)) = K80Pro.uhd60("miro", model, lens, ns, fps)
        assertTrue(supported())
        assertTrue(supported(lens="0/2"))
        assertFalse(supported(lens="0/4"))
        assertFalse(supported(model="other"))
        assertFalse(supported(ns=null))
        assertFalse(supported(fps=listOf(30)))
        val caps = CameraCapabilities(durations=mapOf("3840x2160" to 33_333_333L))
        assertFalse(60 in caps.rates("3840x2160"))
        assertTrue(60 in caps.copy(verifiedUhd60=true).rates("3840x2160"))
        assertFalse(caps.copy(verifiedUhd60=true).encoderSupports("3840x2160",60,true,true))
        fun limit(fps: Int=60, hdr: Boolean=false, name: String="c2.qti.hevc.encoder", upper: Int=160_000_000) =
            K80Pro.hevcLimit("miro","24122RKC7C",name,3840,2160,fps,hdr,upper)
        assertEquals(200_000_000,limit())
        assertEquals(160_000_000,limit(hdr=true))
        assertEquals(160_000_000,limit(name="other"))
        assertEquals(160_000_000,limit(fps=30))
        assertEquals(90_000_000,limit(upper=90_000_000))
    }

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
        assertEquals(500, StreamProfile(1920,1080,120,true,StreamMode.SPORTS).shutter)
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
