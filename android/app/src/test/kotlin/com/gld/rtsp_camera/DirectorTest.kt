package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DirectorTest {
    @Test fun slowStatusDoesNotBlockViewfinderAndControlOnlySkipsIt() {
        val client = ConsoleClient("10.0.0.1")
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val preview = CountDownLatch(1)
        client.online = true
        client.preview = 0
        try {
            client.run({
                started.countDown()
                finish.await(3,TimeUnit.SECONDS)
            }, { preview.countDown() })
            assertTrue(started.await(2,TimeUnit.SECONDS))
            assertFalse(preview.await(180,TimeUnit.MILLISECONDS))
            client.preview = 1
            assertTrue(preview.await(1,TimeUnit.SECONDS))
        } finally {
            finish.countDown()
            client.close()
        }
    }

    @Test fun panelTicksRespectDeviceBoundsAndPreserveWireTypes() {
        val zoom = ConsoleScale(60,1000,100)
        assertEquals(0.6,zoom.wire(50))
        assertEquals(2.35,zoom.wire(zoom.tick(2.35)))
        assertEquals(listOf(60,100,500),zoom.presets(listOf(50,60,100,100,500,1200)))
        val gop = ConsoleScale(1,120)
        assertEquals(120,gop.wire(121))
        assertEquals(1,gop.wire(0))
        assertEquals(-3,ConsoleScale(-24,24).wire(-3))
        assertEquals(-0.3,ConsoleScale(-30,30,10).wire(-3))
    }

    @Test fun directorExposureTracksShutterPriorityAndFrameTime() {
        val caps = CameraCapabilities(minNs = 500_000, maxNs = 50_000_000, iso = 50..3200)
        val options = caps.shutterOptions(60)
        assertEquals(0, options.first())
        assertEquals(60, options[1])
        assertEquals(2000, options.last())
        assertTrue(options.drop(1).all { caps.shutterAllowed(it, 60) })
        assertEquals(listOf(0), caps.copy(iso = null).shutterOptions(60))
        assertTrue(caps.autoExposure(0, true))
        assertFalse(caps.autoExposure(500, false))
        assertTrue(caps.copy(priority = true).autoExposure(500, false))
        assertFalse(caps.copy(priority = true).autoExposure(500, true))
    }

    @Test fun consoleLensLabelsUseNamesAndKeepIdsDistinctAcrossVersions() {
        val lenses = listOf(
            ConsoleLens("com.apple.avfoundation.device:1","wide","",Double.NaN),
            ConsoleLens("0/3","tele","",75.1),
            ConsoleLens("0/4","tele","",75.0),
            ConsoleLens("other-id","custom","微距",Double.NaN)
        )
        val names = ConsoleLens.labels(lenses, true)
        assertEquals("后置主摄", names[lenses.first().id])
        assertEquals("微距", names["other-id"])
        assertEquals(4, names.values.toSet().size)
        assertEquals("Wide", ConsoleLens.labels(lenses, false)[lenses.first().id])
        assertEquals("长焦 · 75 mm", names["0/3"])
    }

    @Test fun controlOnlyNeverNeedsExtraRtspCameraSurfaces() {
        // A paired, idle listener falls back to the standby viewfinder.
        assertTrue(useAnalysisForFinder(encoderBound = false, recording = false, uhd60 = false))
        assertFalse(useAnalysisForFinder(encoderBound = true, recording = false, uhd60 = false))
        assertFalse(useAnalysisForFinder(encoderBound = true, recording = false, uhd60 = true))
        assertTrue(useAnalysisForFinder(encoderBound = true, recording = true, uhd60 = false))
        assertFalse(useAnalysisForFinder(encoderBound = true, recording = true, uhd60 = true))
    }

    @Test fun recentRequestOnlySuggestsAnAddress() {
        val path = "GET /v1/director HTTP/1.1"
        val ip = "10.0.0.31"
        assertFalse(DirectorAccess.permits(ip, path))
        assertFalse(DirectorAccess.permits("10.0.0.44", ControlRequest.PUT_DIRECTOR))
        assertFalse(DirectorAccess.permits("8.8.8.8", path))
        assertFalse(DirectorAccess.permits("10.0.0.45", "GET /v1/preview HTTP/1.1"))
        assertEquals(ip, DirectorAccess.recent)
        assertEquals("", DirectorAccess.peer)
        assertEquals("", DirectorAccess.recentAt(ConsoleClock.now() + 10_000))
    }

    @Test fun warmupOnlyRequestsNearDeadlineUntilFirstEligibleKey() {
        val sync = StartKeyframes(1000.0, 60)
        assertFalse(sync.request(900_000, false))
        assertTrue(sync.request(940_000, false))
        assertTrue(sync.request(990_000, true))
        assertTrue(sync.request(1_006_666, false))
        assertFalse(sync.request(1_023_332, true))
        assertFalse(sync.request(1_024_000, false))
        assertFalse(StartKeyframes(1000.0, 60).request(1_050_000, false))
        val limited = StartKeyframes(1000.0, 30)
        assertEquals(6, (1..30).count { limited.request(999_000, false) })
        assertNull(TakeStats().startKeys)
    }

    @Test fun recordingRetainsRemoteViewWhenTripleBindingFails() {
        assertEquals(listOf(listOf("screen","encoder","remote"), listOf("encoder","remote"), listOf("encoder")),
            cameraOutputOptions("encoder", "screen", "remote"))
        assertEquals(listOf(listOf("encoder","remote"), listOf("encoder")), cameraOutputOptions("encoder",null,"remote"))
        assertEquals(listOf(listOf("screen","encoder"), listOf("encoder")), cameraOutputOptions("encoder","screen",null))
        assertEquals(listOf(listOf("remote")), cameraOutputOptions(null,null,"remote"))
        assertEquals(listOf(listOf("screen","remote"),listOf("screen")), cameraOutputOptions(null,"screen","remote"))
        assertTrue(cameraOutputOptions<String>(null,null,null).isEmpty())
    }

    @Test fun estimateRejectsCongestionAndAnOutlier() {
        val samples = (1..5).map { ClockProbe(it*100.0, it*100.0+33, it*100.0+6) } +
            ClockProbe(0.0,10000.0,1.0) + ClockProbe(0.0,2000.0,400.0)
        val fit = ConsoleClock.estimate(samples)
        assertEquals(-30.0, fit.offset, 0.001)
        assertEquals(3.0, fit.uncertainty, 0.001)
        assertTrue(runCatching { ConsoleClock.estimate(samples.take(2)) }.isFailure)
    }

    @Test fun scheduledCaptureRequiresSafeNameAndFutureDeadline() {
        val spec = TakePlan("G1_01",1800000000000,1799999996400.0,4.0)
        assertTrue(spec.valid(100.0))
        assertFalse(spec.valid(3600.0))
        assertFalse(spec.copy(id="../../").valid(100.0))
        assertFalse(spec.copy(uncertainty=Double.NaN).valid(100.0))
    }

    @Test fun peerLimitedLiveViewAndControl() {
        val a = "10.0.0.10"
        val b = "10.0.0.11"
        val monitor = "GET /v1/preview HTTP/1.1"
        assertFalse(DirectorAccess.permits(a,monitor))
        try {
            DirectorAccess.peer = a
            assertTrue(DirectorAccess.permits(a, monitor))
            assertFalse(DirectorAccess.permits(b,monitor))
            assertFalse(DirectorAccess.permits(b,ControlRequest.PUT_RECORDING))
            assertTrue(DirectorAccess.permits(a,ControlRequest.PUT_DIRECTOR))
        } finally { DirectorAccess.peer = "" }
    }
}
