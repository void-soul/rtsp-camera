package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class DirectorTest {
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
