package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioEncoderTest {
    @Test fun pcmPeakMeasuresDbfsDecaysAndExpires() {
        val peak = AudioPeak()
        val pcm = ByteBuffer.allocate(4).order(ByteOrder.nativeOrder())
        assertNull(peak.read(0))
        pcm.putShort(0, 16_384).putShort(2, Short.MIN_VALUE)
        peak.accept(pcm, 2, 0)
        assertEquals(-6.02, peak.read(0)!!, 0.01)
        peak.accept(pcm, 4, 1)
        assertEquals(0.0, peak.read(1)!!, 0.01)
        pcm.putInt(0, 0)
        peak.accept(pcm, 4, 250_000_001L)
        assertEquals(-6.0, peak.read(250_000_001L)!!, 0.01)
        assertNull(peak.read(1_250_000_001L))
        peak.accept(pcm, 4, 1_250_000_001L)
        assertEquals(-96.0, peak.read(1_250_000_001L)!!, 0.01)
    }
}
