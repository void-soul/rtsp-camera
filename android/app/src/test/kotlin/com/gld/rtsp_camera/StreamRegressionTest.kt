package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Real sender loops and a synthetic pair of clocks for deterministic playback tests. */
class StreamRegressionTest {
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun keyframe() = NativeFrame(
        byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3), 8, System.nanoTime() / 1000
    ).also { it.isKeyFrame = true }

    private fun waitForReader(worker: Thread) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline && worker.isAlive) {
            if (worker.state == Thread.State.TIMED_WAITING &&
                worker.stackTrace.any { it.methodName == "getFrameBlocking" }) return
            Thread.sleep(1)
        }
        fail("Sender did not reach its frame wait")
    }

    @Test fun firstKeyframeSurvivesPreviousSenderStop() {
        val frames = H264FrameProvider()
        frames.keyframeRequester = {}
        frames.setConsumerActive(true)
        val previous = RTPSender(loopback, 0, frames, tcpOutputStream = ByteArrayOutputStream())
        val worker = thread(isDaemon = true) { previous.start() }
        try {
            waitForReader(worker)
            previous.stop()
            frames.setConsumerActive(false)
            frames.setConsumerActive(true)
            // The first IDR arrives before the new sender is scheduled.
            frames.addFrame(keyframe())
            worker.join(1500)
            assertFalse(worker.isAlive)
            assertTrue("Stopped sender consumed the new IDR", frames.getFrameBlocking(20)?.isKeyFrame == true)
        } finally {
            previous.stop()
            worker.interrupt()
        }
    }

    @Test fun stoppedAudioSenderCannotSetNewOrigin() {
        val audio = AudioFrameProvider()
        val origin = AtomicLong(-1)
        val previous = AudioRTPSender(loopback, 0, audio, tcpOutputStream = ByteArrayOutputStream(),
            streamStartPtsUs = origin)
        val worker = thread(isDaemon = true) { previous.start() }
        try {
            waitForReader(worker)
            previous.stop()
            audio.clear()
            origin.set(-1)
            audio.addFrame(NativeFrame(byteArrayOf(1, 2), 2, 99000))
            worker.join(1500)
            assertFalse(worker.isAlive)
            assertEquals("Stopped sender set new origin", -1L, origin.get())
            assertNotNull(audio.getFrameBlocking(20))
        } finally {
            previous.stop()
            worker.interrupt()
        }
    }

    @Test fun delayedAudioProducerCannotEnqueueAfterStop() {
        val queue = AudioFrameProvider()
        val recording = AtomicBoolean(true)
        val pending = queue.obtainEmptyFrame()!!
        pending.presentationTimeUs = 1
        recording.set(false)
        queue.clear()
        queue.addFrame(pending, recording)
        queue.addFrame(NativeFrame(byteArrayOf(2), 1, 2), AtomicBoolean(true))
        assertEquals(2L, queue.getFrameBlocking(20)?.presentationTimeUs)
        assertNull(queue.getFrameBlocking(0))
    }

    @Test fun queuedBootTimeFramesKeepTheirCaptureOrder() {
        // Synthetic BOOTTIME PTS with 500 ms of accumulated sleep.
        // The first frame is fresh. The others are released in a burst after a stall.
        val mapper = VideoTimestampMapper()
        val offset = 500_000L
        val t = 5_000_000_000L
        val interval = 16_667L
        val normalized = (0..48).map { index ->
            val captured = t + interval * index
            val sent = if (index == 0) t + 20_000 else t + 48 * interval + 20_000
            mapper.normalize(captured + offset, sent, sent + offset)
        }
        val smallestStep = normalized.zipWithNext { a, b -> b - a }.min()
        assertEquals("Capture time stepped backwards in the burst", interval, smallestStep)
    }

    @Test fun slowFirstFrameDoesNotLockTheEncoderToTheWrongClock() {
        val mapper = VideoTimestampMapper()
        val offset = 100_000L
        val first = 8_000_000L
        // Both time bases are plausible while the encoder takes 150 ms to start.
        val initial = mapper.normalize(first - 150_000 + offset, first, first + offset)
        var last = initial
        repeat(300) {
            val now = first + (it + 1) * 33_333L
            val captured = now - 20_000
            val mapped = mapper.normalize(captured + offset, now, now + offset)
            assertEquals(captured, mapped)
            assertTrue(mapped > last)
            last = mapped
        }
        // A later stall must not undo the correction.
        assertEquals(last + 33_333, mapper.normalize(last + 33_333 + offset, last + 700_000, last + 800_000))
        mapper.reset()
        assertEquals(first - 20_000, mapper.normalize(first - 20_000, first, first + offset))
    }

    @Test fun oneFutureOutlierDoesNotFreezeAMonotonicStream() {
        val mapper = VideoTimestampMapper()
        val offset = 10_000_000L
        val t = 50_000_000L
        val first = mapper.normalize(t - 20_000, t, t + offset)
        val outlier = mapper.normalize(t + 38_000, t + 33_000, t + 33_000 + offset)
        assertTrue(outlier > first)
        assertEquals(t + 46_000, mapper.normalize(t + 46_000, t + 66_000, t + 66_000 + offset))
    }

    @Test fun correctionDuringStartupBurstDoesNotReverseRtpTime() {
        val mapper = VideoTimestampMapper()
        val now = 5_000_000L
        val offset = 100_000L
        var previous = 0L
        // Six frames with increasing capture PTS reach the codec drain almost together.
        repeat(6) { i ->
            val pts = now - 150_000 + i * 25_000 + offset
            val result = mapper.normalize(pts, now + i, now + i + offset)
            assertTrue(result * 90 / 1000 > previous * 90 / 1000)
            assertTrue(result <= now + i + 1_000)
            previous = result
        }
        assertEquals(now + 100_000, mapper.normalize(now + 200_000, now + 120_000, now + 220_000))
    }

    @Test fun failedTcpFrameIsNotDelivered() {
        val frames = H264FrameProvider()
        val broken = object : OutputStream() {
            override fun write(b: Int) { throw IOException("Simulated broken pipe") }
        }
        val sender = RTPSender(loopback, 0, frames, tcpOutputStream = broken)
        var failures = 0
        sender.onTransportError = { failures++ }
        frames.addFrame(keyframe())
        val worker = thread(isDaemon = true) { sender.start() }
        try {
            worker.join(2000)
            assertFalse(worker.isAlive)
            assertEquals("No bytes could be written", 0L, sender.totalSentFrames)
            assertEquals(1L, sender.failedFrames)
            assertEquals(1, failures)
        } finally {
            sender.stop()
            worker.interrupt()
        }
    }

    @Test fun reducingCapacityReclaimsIdleBuffers() {
        val frames = H264FrameProvider()
        frames.setQueueCapacity(30)
        frames.prepare()
        frames.setQueueCapacity(2)
        frames.discardPending()
        var retained = 0L
        while (true) {
            val frame = frames.obtainEmptyFrame() ?: break
            retained += frame.buffer.size
        }
        assertTrue("Idle pool retained $retained bytes", retained <= 4 * 1024 * 1024)
    }

    @Test fun replacingEncoderInvalidatesAllParameterSets() {
        val frames = H264FrameProvider()
        val config = byteArrayOf(0, 0, 1, 0x40, 1, 0, 0, 1, 0x42, 1, 0, 0, 1, 0x44, 1)
        frames.setSPSPPS(config, config.size)
        val original = frames.parameterSets()
        assertNotNull(original.sps)
        assertNotNull(original.pps)
        assertNotNull(original.vps)
        frames.resetEncoder()
        assertEquals(CodecParameters(), frames.parameterSets())
        assertNotNull(original.sps)
    }

    @Test fun oversizedIdleBuffersAreDiscardedUnderPressure() {
        val frames = H264FrameProvider()
        val frame = frames.obtainEmptyFrame()!!
        assertTrue(frame.ensureCapacity(5 * 1024 * 1024))
        frames.recycleFrame(frame)
        assertTrue(frames.obtainEmptyFrame()!!.buffer.size < 1024 * 1024)
        frames.trimPool()
        assertTrue(frames.obtainEmptyFrame()!!.buffer.size < 1024 * 1024)
    }

    @Test fun changingFrameRatePreservesTwoSecondWindow() {
        val frames = H264FrameProvider()
        frames.keyframeRequester = {}
        frames.updateRecoveryWindow(enabled = true, fps = 30)
        assertEquals(60, frames.effectiveCapacity())
        frames.updateRecoveryWindow(enabled = true, fps = 60)
        assertEquals(120, frames.effectiveCapacity())
        repeat(90) { index ->
            val frame = frames.obtainEmptyFrame(30_000)!!
            frame.length = 30_000
            frame.isKeyFrame = index == 0
            frames.addFrame(frame)
        }
        assertEquals(90, frames.getFilledQueueSize())
        assertEquals(0L, frames.totalDroppedFrames)
        frames.updateRecoveryWindow(enabled = true, fps = 24)
        assertEquals(48, frames.effectiveCapacity())
        assertEquals(0, frames.getFilledQueueSize())
        assertEquals(90L, frames.totalDroppedFrames)
        frames.updateRecoveryWindow(enabled = false, fps = 24)
        assertEquals(5, frames.effectiveCapacity())
    }
}
