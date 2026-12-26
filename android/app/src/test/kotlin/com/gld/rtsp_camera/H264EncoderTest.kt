package com.gld.rtsp_camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Camera input lifecycle and GOP policy shared by AVC and HEVC. */
class H264EncoderTest {
    @Test
    fun `detached input sleeps and can be woken repeatedly without polling`() {
        val gate = EncoderInputGate()
        repeat(3) {
            gate.setPaused(true)
            gate.setPaused(true)
            val started = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            val worker = thread(isDaemon = true) {
                started.countDown()
                gate.awaitInput()
                resumed.countDown()
            }
            try {
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertFalse(resumed.await(30, TimeUnit.MILLISECONDS))
                gate.setPaused(false)
                assertTrue(resumed.await(2, TimeUnit.SECONDS))
            } finally {
                gate.setPaused(false)
                worker.join(2000)
            }
            assertFalse(worker.isAlive)
        }
    }

    @Test
    fun `replayed camera controls supersede late callbacks even for the same value`() {
        val rear = LensControls()
        val front = LensControls()
        val previous = rear.zoom.replace(2f)
        rear.exposure.replace(-2)
        rear.torch.replace(true)
        val replay = rear.zoom.replace(rear.zoom.value)
        assertFalse(rear.zoom.isCurrent(previous))
        assertTrue(rear.zoom.isCurrent(replay))
        assertEquals(2f, rear.zoom.value, 0f)
        assertEquals(-2, rear.exposure.value)
        assertTrue(rear.torch.value)
        assertEquals(1f, front.zoom.value, 0f)
        assertEquals(0, front.exposure.value)
        assertFalse(front.torch.value)
    }

    @Test
    fun `fractional intervals preserve the requested hardware GOP`() {
        val policy = GopPolicy(45, 30, precise = true)
        assertEquals(1.5f, policy.seconds, 0f)
        assertEquals(45, policy.hardwareGop)
        repeat(90) { assertFalse(policy.shouldRequestSync(keyFrame = it % 45 == 0)) }
    }

    @Test
    fun `whole seconds round up only when needed`() {
        for ((gop, seconds) in listOf(1 to 1, 29 to 1, 30 to 1, 31 to 2, 45 to 2, 60 to 2, 61 to 3, 120 to 4)) {
            val policy = GopPolicy(gop, 30, precise = false)
            assertEquals("GOP $gop", seconds.toFloat(), policy.seconds, 0f)
            assertEquals("GOP $gop", seconds * 30, policy.hardwareGop)
        }
    }

    @Test
    fun `a 45 frame GOP on a whole second encoder requests frames 46 and 91`() {
        val policy = GopPolicy(45, 30, precise = false)
        val requests = (1..90).filter { policy.shouldRequestSync(keyFrame = it == 1 || it == 46) }
        assertEquals(listOf(45, 90), requests)
    }

    @Test
    fun `automatic profiles keep their frame count on whole second encoders`() {
        for (fps in listOf(60, 120)) {
            val profile = StreamProfile(3840, 2160, fps)
            val policy = GopPolicy(profile.gop, fps, precise = false)
            assertEquals(fps, policy.hardwareGop)
            repeat(3) {
                assertFalse(policy.shouldRequestSync(keyFrame = true))
                repeat(28) { assertFalse(policy.shouldRequestSync(keyFrame = false)) }
                assertTrue(policy.shouldRequestSync(keyFrame = false))
            }
        }
    }

    @Test
    fun `shortening a live interval counts frames already encoded`() {
        val policy = GopPolicy(60, 30, precise = true)
        repeat(9) { assertFalse(policy.shouldRequestSync(keyFrame = it == 0)) }
        policy.updateGop(10)
        assertTrue(policy.shouldRequestSync(keyFrame = false))
        policy.updateGop(60)
        repeat(120) { assertFalse(policy.shouldRequestSync(keyFrame = it % 60 == 0)) }
    }

    @Test
    fun `the fallback permits lengthening up to its hardware interval`() {
        val policy = GopPolicy(45, 30, precise = false)
        policy.updateGop(50)
        repeat(49) { assertFalse(policy.shouldRequestSync(keyFrame = it == 0)) }
        assertTrue(policy.shouldRequestSync(keyFrame = false))
        policy.updateGop(60)
        repeat(60) { assertFalse(policy.shouldRequestSync(keyFrame = it == 0)) }
    }

    @Test
    fun `early and delayed IDRs restart the count and ignored requests are rate limited`() {
        val policy = GopPolicy(30, 30, precise = true)
        policy.updateGop(4)
        val requests = (1..16).filter { policy.shouldRequestSync(keyFrame = it == 1 || it == 3 || it == 9) }
        assertEquals(listOf(6, 12, 16), requests)
    }

    @Test
    fun `all intra requests every frame only when hardware cannot do it`() {
        val fallback = GopPolicy(1, 60, precise = false)
        val precise = GopPolicy(1, 60, precise = true)
        repeat(5) {
            assertTrue(fallback.shouldRequestSync(keyFrame = true))
            assertFalse(precise.shouldRequestSync(keyFrame = true))
        }
    }
}
