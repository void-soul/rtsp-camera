package com.gld.rtsp_camera

import android.media.MediaCodecInfo.CodecProfileLevel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderTuningTest {

    @Test
    fun avcLevel_matchesResolutionAndFrameRate() {
        assertEquals(CodecProfileLevel.AVCLevel31, EncoderTuning.avcLevelFor(1280, 720, 30, 4_000_000))
        assertEquals(CodecProfileLevel.AVCLevel4, EncoderTuning.avcLevelFor(1920, 1080, 30, 8_000_000))
        assertEquals(CodecProfileLevel.AVCLevel42, EncoderTuning.avcLevelFor(1920, 1080, 60, 8_000_000))
        assertEquals(CodecProfileLevel.AVCLevel51, EncoderTuning.avcLevelFor(3840, 2160, 30, 40_000_000))
        assertEquals(CodecProfileLevel.AVCLevel52, EncoderTuning.avcLevelFor(3840, 2160, 60, 60_000_000))
    }

    @Test
    fun avcLevel_risesForHighBitrate() {
        // 1080p30 fits level 4 by picture rate, but 40 Mbps exceeds its 25 Mbps High-profile cap
        assertEquals(CodecProfileLevel.AVCLevel41, EncoderTuning.avcLevelFor(1920, 1080, 30, 40_000_000))
    }

    @Test
    fun avcLevel_capsAtHighestKnownLevel() {
        assertEquals(CodecProfileLevel.AVCLevel52, EncoderTuning.avcLevelFor(7680, 4320, 60, 100_000_000))
    }

    @Test
    fun hevcLevel_matchesResolutionAndFrameRate() {
        assertEquals(CodecProfileLevel.HEVCHighTierLevel4, EncoderTuning.hevcLevelFor(1920, 1080, 30))
        assertEquals(CodecProfileLevel.HEVCHighTierLevel41, EncoderTuning.hevcLevelFor(1920, 1080, 60))
        assertEquals(CodecProfileLevel.HEVCHighTierLevel5, EncoderTuning.hevcLevelFor(3840, 2160, 30))
        assertEquals(CodecProfileLevel.HEVCHighTierLevel51, EncoderTuning.hevcLevelFor(3840, 2160, 60))
    }

    @Test
    fun nativeFrame_growsForLargeFrames() {
        val frame = NativeFrame(ByteArray(1024))
        assertTrue(frame.ensureCapacity(512))
        assertEquals(1024, frame.buffer.size)

        assertTrue(frame.ensureCapacity(4000))
        assertTrue(frame.buffer.size >= 4000)
    }

    @Test
    fun nativeFrame_rejectsAboveLimit() {
        val original = ByteArray(1024) { 7 }
        val frame = NativeFrame(original)
        assertFalse(frame.ensureCapacity(NativeFrame.MAX_FRAME_BYTES + 1))
        assertArrayEquals(original, frame.buffer)
    }
}
