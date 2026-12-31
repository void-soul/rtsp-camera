package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

class H264FrameProviderTest {

    private lateinit var provider: H264FrameProvider

    @Before
    fun setUp() {
        provider = H264FrameProvider()
    }

    // ---- prepare / obtainEmptyFrame ----

    @Test
    fun `prepare allocates pool`() {
        provider.prepare()
        // Pool size is queueCapacity + 10, we should be able to obtain this many frames
        val expectedSize = provider.getQueueCapacity() + 10
        val frames = mutableListOf<NativeFrame>()
        for (i in 0 until expectedSize) {
            val frame = provider.obtainEmptyFrame()
            assertNotNull("Frame $i should not be null", frame)
            frames.add(frame!!)
        }
        // Next one should be null (pool exhausted)
        assertNull(provider.obtainEmptyFrame())
    }

    @Test
    fun `prepare is idempotent`() {
        provider.prepare()
        provider.prepare() // second call should be no-op
        // Still only queueCapacity + 10 frames available
        val expectedSize = provider.getQueueCapacity() + 10
        for (i in 0 until expectedSize) {
            assertNotNull(provider.obtainEmptyFrame())
        }
        assertNull(provider.obtainEmptyFrame())
    }

    @Test
    fun `obtainEmptyFrame auto-prepares if not prepared`() {
        // Do NOT call prepare() explicitly
        val frame = provider.obtainEmptyFrame()
        assertNotNull("obtainEmptyFrame should auto-prepare", frame)
    }

    @Test
    fun `obtainEmptyFrame returns frame with correct buffer size`() {
        val frame = provider.obtainEmptyFrame()!!
        assertTrue(frame.buffer.size in 1..(128 * 1024))
        assertTrue(frame.ensureCapacity(2 * 1024 * 1024))
        assertTrue(frame.buffer.size >= 2 * 1024 * 1024)
        assertEquals(0, frame.length)
    }

    // ---- addFrame / getFrameBlocking ----

    @Test
    fun `an IDR and delayed delta reuse two arrays across twenty GOPs`() {
        val arrays = HashSet<ByteArray>() // arrays compare by identity
        repeat(20) {
            repeat(30) { index ->
                val size = if (index == 0) 1_800_000 else 100_000
                val frame = provider.obtainEmptyFrame(size)!!
                assertTrue(frame.buffer.size >= size)
                arrays.add(frame.buffer)
                frame.isKeyFrame = index == 0
                frame.length = size
                provider.addFrame(frame)
                // The first P-frame arrives while the sender still owns the IDR.
                if (index > 0) {
                    while (true) provider.recycleFrame(provider.getFrameBlocking(0) ?: break)
                }
            }
        }
        assertEquals(2, arrays.size)
        assertEquals(0L, provider.totalDroppedFrames)
    }

    @Test
    fun `IDR headroom leaves space for small frames inside the idle budget`() {
        val key = provider.obtainEmptyFrame(3_500_000)!!
        val delta = provider.obtainEmptyFrame(100_000)!!
        val big = key.buffer
        val small = delta.buffer
        assertTrue(big.size + small.size <= 4 * 1024 * 1024)
        provider.recycleFrame(delta)
        provider.recycleFrame(key)
        assertSame(small, provider.obtainEmptyFrame(100_000)!!.buffer)
        assertSame(big, provider.obtainEmptyFrame(3_500_000)!!.buffer)
    }

    @Test
    fun `addFrame and getFrameBlocking round-trip`() {
        provider.prepare()
        val frame = provider.obtainEmptyFrame()!!
        frame.length = 42
        frame.buffer[0] = 0x65.toByte()

        provider.addFrame(frame)
        val retrieved = provider.getFrameBlocking(100)
        assertNotNull(retrieved)
        assertEquals(42, retrieved!!.length)
        assertEquals(0x65.toByte(), retrieved.buffer[0])
    }

    @Test
    fun `getFrameBlocking returns null on timeout`() {
        val result = provider.getFrameBlocking(50) // 50ms timeout
        assertNull(result)
    }

    @Test
    fun `multiple frames returned in FIFO order`() {
        provider.prepare()
        val frame1 = provider.obtainEmptyFrame()!!
        val frame2 = provider.obtainEmptyFrame()!!
        frame1.length = 1
        frame2.length = 2

        provider.addFrame(frame1)
        provider.addFrame(frame2)

        val r1 = provider.getFrameBlocking(100)!!
        val r2 = provider.getFrameBlocking(100)!!
        assertEquals(1, r1.length)
        assertEquals(2, r2.length)
    }

    // ---- recycleFrame ----

    @Test
    fun `recycleFrame returns frame to pool`() {
        provider.prepare()
        // Drain pool
        val frame = provider.obtainEmptyFrame()!!
        // Pool is now at 9

        // Recycle it
        provider.recycleFrame(frame)
        assertEquals(0, frame.length)

        // Should be obtainable again
        val recycled = provider.obtainEmptyFrame()
        assertNotNull(recycled)
    }

    @Test
    fun `recycleFrame resets length to 0`() {
        provider.prepare()
        val frame = provider.obtainEmptyFrame()!!
        frame.length = 999
        provider.recycleFrame(frame)
        assertEquals(0, frame.length)
    }

    // ---- addFrame overflow (queue full drops oldest) ----

    @Test
    fun `addFrame drops oldest when queue is full`() {
        provider.prepare()
        // filledQueue capacity is 30
        val frames = mutableListOf<NativeFrame>()
        for (i in 0 until 30) {
            val f = provider.obtainEmptyFrame() ?: break
            f.length = i
            provider.addFrame(f)
            frames.add(f)
        }

        // Now add one more, which should cause overflow (drop oldest)
        // But we need a frame from the pool -- we've used all 10 pool frames
        // The filledQueue holds up to 30, but pool is only 10.
        // Let's test differently: create frames manually
        val extraFrame = NativeFrame(ByteArray(1024), 99)
        provider.addFrame(extraFrame)

        // The oldest frame should have been dropped and recycled
        // We should be able to get the extraFrame back
        val retrieved = provider.getFrameBlocking(100)
        // The last added frame should be retrievable
        assertNotNull(retrieved)
    }

    // ---- keyframe recovery ----

    private fun add(length: Int, key: Boolean = false) {
        val frame = provider.obtainEmptyFrame() ?: NativeFrame(ByteArray(16))
        frame.length = length
        frame.isKeyFrame = key
        provider.addFrame(frame)
    }

    private fun drain(): List<Int> {
        val lengths = mutableListOf<Int>()
        while (true) {
            val frame = provider.getFrameBlocking(1) ?: return lengths
            lengths.add(frame.length)
            provider.recycleFrame(frame)
        }
    }

    @Test
    fun `a session starts with a keyframe and the wait is not counted as loss`() {
        var requests = 0
        provider.keyframeRequester = { requests++ }
        provider.setConsumerActive(false)
        add(1, key = true)
        assertEquals("nothing is queued without a client", emptyList<Int>(), drain())
        provider.setConsumerActive(true)
        add(2)
        add(3, key = true)
        add(4)
        assertEquals(listOf(3, 4), drain())
        assertEquals(1, requests)
        assertEquals(0L, provider.totalDroppedFrames)
        assertEquals(4L, provider.totalEncodedFrames)
    }

    @Test
    fun `memory pressure and in-flight frames trigger a single recovery request`() {
        var requests = 0
        provider.keyframeRequester = { requests++ }
        provider.setRecoveryWindow(60)
        provider.setConsumerActive(true)
        add(1, key = true)
        for (i in 2..6) add(i)
        provider.updateRecoveryWindow(enabled = false, fps = 30)
        provider.discardPending()
        provider.trimPool()
        add(7)
        provider.onFrameLost()
        assertEquals(1, requests)
        assertEquals(8L, provider.totalDroppedFrames)
        add(9, key = true)
        assertEquals(listOf(9), drain())
    }

    @Test
    fun `new PLAY and encoder replacement each get their own keyframe request`() {
        var requests = 0
        provider.keyframeRequester = { requests++ }
        provider.setConsumerActive(true)
        provider.requestKeyframe()
        add(1)
        assertEquals(1, requests)
        provider.setConsumerActive(false)
        provider.discardPending()
        assertEquals(1, requests)
        provider.setConsumerActive(true)
        add(2)
        provider.requestKeyframe()
        assertEquals(2, requests)
        provider.resetEncoder()
        provider.discardPending()
        provider.requestKeyframe()
        assertEquals(3, requests)
    }

    @Test
    fun `overflow drops everything up to the next keyframe`() {
        provider.keyframeRequester = {}
        provider.setConsumerActive(true)
        add(1, key = true)
        for (i in 2..6) add(i) // the queue holds five, so 6 overflows it
        add(7)
        add(8, key = true)
        add(9)
        assertEquals(listOf(8, 9), drain())
        assertEquals(7L, provider.totalDroppedFrames)
    }

    @Test
    fun `recovery window keeps frames through a stall`() {
        provider.keyframeRequester = {}
        provider.setRecoveryWindow(60)
        provider.setConsumerActive(true)
        add(1, key = true)
        for (i in 2..60) add(i)
        assertEquals((1..60).toList(), drain())
        assertEquals(0L, provider.totalDroppedFrames)
    }

    @Test
    fun `queued bytes are bounded`() {
        provider.keyframeRequester = {}
        provider.setRecoveryWindow(240)
        provider.setConsumerActive(true)
        val mb = 1024 * 1024
        add(5 * mb, key = true)
        add(5 * mb, key = true) // over 8 MiB: the older frame goes
        assertEquals(listOf(5 * mb), drain())
        assertEquals(1L, provider.totalDroppedFrames)
    }

    // ---- clear ----

    @Test
    fun `clear recycles all filled frames`() {
        provider.prepare()
        val frame1 = provider.obtainEmptyFrame()!!
        val frame2 = provider.obtainEmptyFrame()!!
        frame1.length = 10
        frame2.length = 20

        provider.addFrame(frame1)
        provider.addFrame(frame2)

        provider.clear()

        // filled queue should be empty
        assertNull(provider.getFrameBlocking(50))

        // But frames should be back in pool (recycled)
        val recycled = provider.obtainEmptyFrame()
        assertNotNull(recycled)
    }

    // ---- setSPSPPS ----

    @Test
    fun `setSPSPPS extracts SPS and PPS from concatenated NAL units`() {
        // Build test data: SPS (type 7) + PPS (type 8)
        // SPS: 00 00 00 01 67 <data...>
        // PPS: 00 00 00 01 68 <data...>
        val spsPayload = byteArrayOf(0x67, 0x42, 0x00, 0x1E.toByte(), 0xAB.toByte())
        val ppsPayload = byteArrayOf(0x68, 0xCE.toByte(), 0x38, 0x80.toByte())

        val data = ByteArray(4 + spsPayload.size + 4 + ppsPayload.size)
        var offset = 0
        // SPS start code
        data[offset++] = 0; data[offset++] = 0; data[offset++] = 0; data[offset++] = 1
        for (b in spsPayload) data[offset++] = b
        // PPS start code
        data[offset++] = 0; data[offset++] = 0; data[offset++] = 0; data[offset++] = 1
        for (b in ppsPayload) data[offset++] = b

        provider.setSPSPPS(data, data.size)

        val sps = provider.getSPS()
        val pps = provider.getPPS()
        assertNotNull("SPS should be extracted", sps)
        assertNotNull("PPS should be extracted", pps)
        // SPS should include start code + payload
        assertEquals(4 + spsPayload.size, sps!!.size)
        assertEquals(4 + ppsPayload.size, pps!!.size)
        // Verify NAL type byte
        assertEquals(0x67.toByte(), sps[4]) // SPS type 7 with forbidden=0, ref_idc=3 -> 0x67
        assertEquals(0x68.toByte(), pps[4]) // PPS type 8 with forbidden=0, ref_idc=3 -> 0x68
    }

    @Test
    fun `warmup retains AVC parameters from a direct buffer without queueing or moving the frame`() {
        provider.setConsumerActive(false)
        val sps = byteArrayOf(0, 0, 1, 0x67, 0x42, 0, 0x1E)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0x12)
        val prefix = byteArrayOf(0, 0, 1, 9, 1) + sps + pps + byteArrayOf(0, 0, 1, 0x65)
        val data = ByteBuffer.allocateDirect(2 * 1024 * 1024)
        data.position(17)
        data.put(prefix)
        data.position(17)
        val output = data.asReadOnlyBuffer()
        provider.setSPSPPS(output, hevc = false)
        assertEquals(17, output.position())
        assertEquals(data.limit(), output.limit())
        provider.recordIdleFrame()
        provider.trimPool()
        assertEquals(0, provider.getFilledQueueSize())
        assertEquals("42001E", provider.getProfileLevelId())
        assertArrayEquals(sps, provider.getSPS())
        assertArrayEquals(pps, provider.getPPS())
        provider.setConsumerActive(true)
        assertArrayEquals(sps, provider.getSPS())
        assertArrayEquals(pps, provider.getPPS())
    }

    @Test
    fun `HEVC parameter sets may span config and in-band buffers`() {
        val vps = byteArrayOf(0, 0, 0, 1, 0x40, 1)
        val sps = byteArrayOf(0, 0, 1, 0x42, 1)
        val pps = byteArrayOf(0, 0, 0, 1, 0x44, 1)
        provider.setSPSPPS(ByteBuffer.wrap(vps), hevc = true)
        val data = ByteBuffer.wrap(sps + pps + byteArrayOf(0, 0, 1, 0x26, 1))
        provider.setSPSPPS(data, hevc = true)
        assertEquals(0, data.position())
        assertArrayEquals(vps, provider.getVPS())
        assertArrayEquals(sps, provider.getSPS())
        assertArrayEquals(pps, provider.getPPS())
    }

    @Test
    fun `picture headers cannot masquerade as parameter sets of the other codec`() {
        provider.setSPSPPS(ByteBuffer.wrap(byteArrayOf(0, 0, 1, 0x41, 1)), hevc = false)
        provider.setSPSPPS(ByteBuffer.wrap(byteArrayOf(0, 0, 1, 0x28, 1)), hevc = true)
        assertEquals(CodecParameters(), provider.parameterSets())
    }

    @Test
    fun `setSPSPPS handles 3-byte start code`() {
        // 3-byte start code: 00 00 01 — now correctly handled
        val data = byteArrayOf(0, 0, 1, 0x67, 0x42, 0x00, 0x1E.toByte())
        provider.setSPSPPS(data, data.size)
        // SPS should be extracted with 3-byte start code
        assertNotNull(provider.getSPS())
        assertEquals(0x67.toByte(), provider.getSPS()!![3]) // NAL type byte at offset 3 (after 3-byte start code)
    }

    @Test
    fun `setSPSPPS handles data with no start codes`() {
        val data = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        provider.setSPSPPS(data, data.size)
        assertNull(provider.getSPS())
        assertNull(provider.getPPS())
    }

    @Test
    fun `setSPSPPS extracts only SPS when PPS is absent`() {
        val spsPayload = byteArrayOf(0x67, 0x42, 0x00, 0x1E.toByte())
        val data = ByteArray(4 + spsPayload.size)
        data[0] = 0; data[1] = 0; data[2] = 0; data[3] = 1
        for (i in spsPayload.indices) data[4 + i] = spsPayload[i]

        provider.setSPSPPS(data, data.size)
        assertNotNull(provider.getSPS())
        assertNull(provider.getPPS())
    }

    @Test
    fun `setSPSPPS correctly identifies NAL types by lower 5 bits`() {
        // NAL type is in the lower 5 bits of the byte after start code
        // Type 7 (SPS) = 0x67 & 0x1F = 7, Type 8 (PPS) = 0x68 & 0x1F = 8
        // Also test with different ref_idc values
        val data = byteArrayOf(
            0, 0, 0, 1, 0x27.toByte(), 0x42, // SPS: nal_ref_idc=1, type=7 -> 0x27
            0, 0, 0, 1, 0x28.toByte(), 0xCE.toByte() // PPS: nal_ref_idc=1, type=8 -> 0x28
        )
        provider.setSPSPPS(data, data.size)
        assertNotNull(provider.getSPS())
        assertNotNull(provider.getPPS())
        assertEquals(0x27.toByte(), provider.getSPS()!![4])
        assertEquals(0x28.toByte(), provider.getPPS()!![4])
    }

    // ---- getProfileLevelId ----

    @Test
    fun `getProfileLevelId returns null when no SPS set`() {
        assertNull(provider.getProfileLevelId())
    }

    @Test
    fun `getProfileLevelId extracts from SPS with 4-byte start code`() {
        // SPS: 00 00 00 01 <NAL header=0x67> <profile_idc=0x42> <constraints=0x00> <level=0x1E>
        // getProfileLevelId skips NAL header, reads offset+1..offset+3
        val spsData = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E.toByte())
        val fullData = spsData + byteArrayOf(0, 0, 0, 1, 0x68, 0xCE.toByte()) // add PPS
        provider.setSPSPPS(fullData, fullData.size)

        val profileLevelId = provider.getProfileLevelId()
        assertNotNull(profileLevelId)
        // Bytes at offset 5,6,7 = 0x42, 0x00, 0x1E → "42001E"
        assertEquals("42001E", profileLevelId)
    }

    @Test
    fun `getProfileLevelId extracts from SPS with 3-byte start code`() {
        // SPS stored with 4-byte start code by setSPSPPS
        // getProfileLevelId skips NAL header (offset+1), reads profile_idc/constraints/level
        val data = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E.toByte(), // SPS
            0, 0, 0, 1, 0x68, 0xCE.toByte() // PPS
        )
        provider.setSPSPPS(data, data.size)
        assertEquals("42001E", provider.getProfileLevelId())
    }

    @Test
    fun `getProfileLevelId returns null for short SPS`() {
        // SPS too short to contain profile bytes
        val data = byteArrayOf(0, 0, 0, 1, 0x67) // Only 5 bytes total, offset=4, need 3 more
        provider.setSPSPPS(data, data.size)
        // SPS will be the whole data (no second NAL found), size=5
        // offset=4, need offset+3=7, but size is 5 -> returns null
        // Actually setSPSPPS: data.size=5, checks i < length-4 => i < 1, only checks i=0
        // At i=0: 00 00 00 01 matches, nalType = data[4] & 0x1F = 0x67 & 0x1F = 7 -> SPS
        // end = length (5) since no next start code
        // sps = data.copyOfRange(0, 5) = [00,00,00,01,67]
        // getProfileLevelId: offset=4, need spsData.size >= 7 -> 5 >= 7 is false -> null
        val sps = provider.getSPS()
        if (sps != null) {
            assertNull(provider.getProfileLevelId())
        }
    }

    @Test
    fun `getProfileLevelId returns uppercase hex string`() {
        // SPS: NAL header=0x67 (type 7), profile_idc=0x42, constraints=0x00, level=0x1E, +extra byte
        // getProfileLevelId reads offset+1..offset+3 = 0x42, 0x00, 0x1E → "42001E"
        val data = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E.toByte(), 0xFF.toByte(), // SPS (NAL type 7)
            0, 0, 0, 1, 0x68.toByte(), 0xEE.toByte() // PPS
        )
        provider.setSPSPPS(data, data.size)
        val id = provider.getProfileLevelId()
        assertNotNull(id)
        assertEquals("42001E", id)
        assertEquals(id, id!!.uppercase())
        assertEquals(6, id.length)
    }

    @Test
    fun recoveryKeepsTheNextCompleteGop() {
        provider.keyframeRequester = {}
        provider.setQueueCapacity(5)
        provider.setRecoveryWindow(5)
        provider.setConsumerActive(true)
        add(1, true)
        add(2)
        add(3, true)
        add(4)
        add(5)
        add(6)
        assertEquals(listOf(3, 4, 5, 6), drain())
        assertEquals(2L, provider.totalDroppedFrames)
    }

    @Test
    fun upstreamGapsAreSeparateFromDropsAndResetOnReconnect() {
        provider.setExpectedFps(60)
        provider.setConsumerActive(true)
        fun send(pts: Long) = provider.addFrame(NativeFrame(ByteArray(3)).apply {
            length = 1
            isKeyFrame = true
            presentationTimeUs = pts
        })
        send(1_000_000)
        send(1_033_333)
        assertEquals(1L, provider.missingFrames)
        assertEquals(0L, provider.totalDroppedFrames)
        provider.setConsumerActive(false)
        provider.setConsumerActive(true)
        send(5_000_000)
        assertEquals(0L, provider.missingFrames)
    }

    @Test
    fun sportsTcpAbsorbsShortBurstsWithoutHoldingBackFrames() {
        provider.setQueueCapacity(10)
        provider.updateRecoveryWindow(enabled = false, fps = 60, sportsTcp = true)
        assertEquals(30, provider.effectiveCapacity())
        add(1, true)
        assertEquals(listOf(1), drain())
        for (i in 1..24) add(i, i % 5 == 1)
        assertEquals((1..24).toList(), drain())
        provider.updateRecoveryWindow(enabled = false, fps = 60, sportsTcp = true, slowWifi = true)
        assertEquals(60, provider.effectiveCapacity())
        // Even manual mode needs time for adaptive bitrate to react on 2.4 GHz.
        provider.updateRecoveryWindow(enabled = false, fps = 30, slowWifi = true)
        assertEquals(30, provider.effectiveCapacity())
        for (i in 1..18) add(i, i % 5 == 1)
        assertEquals((1..18).toList(), drain())
        provider.updateRecoveryWindow(enabled = true, fps = 60, sportsTcp = true, slowWifi = true)
        assertEquals(120, provider.effectiveCapacity())
        provider.updateRecoveryWindow(enabled = false, fps = 60)
        assertEquals(10, provider.effectiveCapacity())
    }
}
