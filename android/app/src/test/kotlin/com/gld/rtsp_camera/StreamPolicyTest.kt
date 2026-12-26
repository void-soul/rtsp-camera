package com.gld.rtsp_camera

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamPolicyTest {
    @Test
    fun `automatic reconnects cannot postpone a stalled encoder indefinitely`() {
        for (period in 1..3) {
            val watchdog = VideoWatchdog()
            watchdog.tick(true, true, false, false)
            for (second in 1..8) {
                if ((second - 1) % period == 0) watchdog.onPlay(resumingInput = false)
                val expected = when (second) {
                    4 -> VideoWatchdog.Action.RESTART
                    8 -> VideoWatchdog.Action.STOP
                    else -> VideoWatchdog.Action.WAIT
                }
                assertEquals(expected, watchdog.tick(true, false, false, false))
            }
        }
    }

    @Test
    fun `play cancels idle countdown and a real input resume starts a fresh timeout`() {
        val watchdog = VideoWatchdog()
        watchdog.tick(true, true, false, true)
        watchdog.onPlay(resumingInput = false)
        assertEquals(VideoWatchdog.Action.WAIT, watchdog.tick(true, true, false, true))
        repeat(3) { watchdog.tick(true, false, false, false) }
        watchdog.onPlay(resumingInput = true)
        repeat(3) { assertEquals(VideoWatchdog.Action.WAIT, watchdog.tick(true, false, false, false)) }
        assertEquals(VideoWatchdog.Action.RESTART, watchdog.tick(true, false, false, false))
    }

    @Test
    fun `startup allows ten checks and one retry before failing visibly`() {
        val watchdog = VideoWatchdog()
        fun silent() = watchdog.tick(expecting = true, delivered = false, starting = true, canDetach = false)
        repeat(9) { assertEquals(VideoWatchdog.Action.WAIT, silent()) }
        assertEquals(VideoWatchdog.Action.RESTART, silent())
        repeat(9) { assertEquals(VideoWatchdog.Action.WAIT, silent()) }
        assertEquals(VideoWatchdog.Action.STOP, silent())
    }

    @Test
    fun `stalls and codec errors share one retry until output resumes`() {
        val watchdog = VideoWatchdog()
        fun tick(produced: Boolean) = watchdog.tick(true, produced, starting = false, canDetach = false)
        repeat(3) { assertEquals(VideoWatchdog.Action.WAIT, tick(false)) }
        assertEquals(VideoWatchdog.Action.RESTART, tick(false))
        watchdog.resetTimers()
        assertEquals(VideoWatchdog.Action.STOP, watchdog.failure())
        assertEquals(VideoWatchdog.Action.WAIT, tick(true))
        assertEquals(VideoWatchdog.Action.RESTART, watchdog.failure())
    }

    @Test
    fun `idle pause needs two primed checks and never triggers a stall`() {
        val watchdog = VideoWatchdog()
        fun active(idle: Boolean) = watchdog.tick(true, true, starting = false, canDetach = idle)
        repeat(5) { assertEquals(VideoWatchdog.Action.WAIT, active(false)) }
        assertEquals(VideoWatchdog.Action.WAIT, active(true))
        assertEquals(VideoWatchdog.Action.WAIT, active(false))
        assertEquals(VideoWatchdog.Action.WAIT, active(true))
        assertEquals(VideoWatchdog.Action.DETACH_INPUT, active(true))
        repeat(30) {
            assertEquals(VideoWatchdog.Action.WAIT, watchdog.tick(false, false, false, true))
        }
    }

    @Test
    fun `profile follows size, frame rate and codec`() {
        assertEquals(6, StreamProfile(1920, 1080, 30).bitrate)
        assertEquals(10, StreamProfile(1920, 1080, 60).bitrate)
        assertEquals(15, StreamProfile(3840, 2160, 30).bitrate)
        assertEquals(25, StreamProfile(3840, 2160, 60).bitrate)
        assertEquals(9, StreamProfile(1920, 1080, 30, hevc = false).bitrate)
        assertEquals("h264", StreamProfile(1920, 1080, 30, hevc = false).codec)
        assertEquals(24, StreamProfile(1280, 720, 24).gop)
        assertEquals(30, StreamProfile(1280, 720, 60).gop)
        assertEquals(5, StreamProfile(1280, 720, 30).queue)
        assertEquals(10, StreamProfile(1280, 720, 120).queue)
    }

    @Test
    fun `heat alone does not lower the bitrate, heat with missed frames does`() {
        val policy = ThermalPolicy()
        policy.update(Heat.SERIOUS, stressed = false, now = 0.0)
        policy.update(Heat.SERIOUS, stressed = false, now = 100.0)
        assertEquals(1.0, policy.factor, 0.0)
        policy.update(Heat.SERIOUS, stressed = true, now = 100.0)
        assertEquals(1.0, policy.factor, 0.0)
        policy.update(Heat.SERIOUS, stressed = true, now = 110.0)
        assertEquals(0.75, policy.factor, 0.0)
        policy.update(Heat.SERIOUS, stressed = true, now = 145.0)
        assertEquals(0.5, policy.factor, 0.0)
        policy.update(Heat.SERIOUS, stressed = false, now = 150.0)
        policy.update(Heat.SERIOUS, stressed = false, now = 180.0)
        assertEquals(0.75, policy.factor, 0.0)
        policy.update(Heat.NORMAL, stressed = false, now = 181.0)
        assertEquals(1.0, policy.factor, 0.0)
        policy.update(Heat.CRITICAL, stressed = false, now = 182.0)
        assertEquals(0.0, policy.factor, 0.0)
    }

    @Test
    fun `packet loss lowers the target and clean reports restore it`() {
        val c = BitrateController()
        c.reset(10_000_000, adaptive = true, nowMs = 0)
        c.onReport(64, 1_000)
        assertEquals(7_500_000, c.target)
        for (i in 2..15) c.onReport(0, i * 1_000L)
        assertEquals("not before 15 s", 7_500_000, c.target)
        c.onReport(0, 16_000)
        assertEquals(8_250_000, c.target)
        for (i in 1..20) c.onReport(255, 16_000L + i * 1_000)
        assertEquals("floor", 2_000_000, c.target)
    }

    @Test
    fun `cooling down does not undo a network limit`() {
        val c = BitrateController()
        c.reset(10_000_000, adaptive = true, nowMs = 0)
        c.onReport(64, 1_000)
        c.setThermal(0.5)
        assertEquals(5_000_000, c.target)
        c.setThermal(1.0)
        assertEquals(7_500_000, c.target)
    }

    @Test
    fun `target mode ignores packet loss but not heat`() {
        val c = BitrateController()
        c.reset(10_000_000, adaptive = false, nowMs = 0)
        c.onReport(255, 1_000)
        assertEquals(10_000_000, c.target)
        c.setThermal(0.75)
        assertEquals(7_500_000, c.target)
    }

    @Test
    fun `keyframe interval keeps fractions of a second`() {
        assertEquals(0.5f, EncoderTuning.keyframeSeconds(30, 60), 0f)
        assertEquals(2f, EncoderTuning.keyframeSeconds(60, 30), 0f)
    }
}
