package com.gld.rtsp_camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class FinderPlaneTest {
    @Test fun recordingPreviewCropsAndWritesRotatedPixelsToPaddedCodecPlanes() {
        assertEquals(VideoSize(640, 360), VideoSize(640, 480).cropTo(VideoSize(360, 640).rotated(90)))
        val source = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4))
        val target = ByteBuffer.allocate(10).apply { position(1) }
        FinderPlane(source, 2, 1).copyTo(FinderPlane(target, 5, 2), 1,
            VideoSize(4, 4), VideoSize(4, 4), 0, 0, 90)
        assertArrayEquals(byteArrayOf(0, 3, 0, 1, 0, 0, 4, 0, 2, 0), target.array())
        assertEquals(1, target.position())
    }

    @Test fun cropAndRotateLumaAndInterleavedChromaTogether() {
        val input = VideoSize(4, 2)
        // Crop starts at (2, 2). Both buffers have a nonzero position and row padding.
        val y = ByteBuffer.allocate(40).apply {
            position(1)
            for (i in 0..7) put(1 + (2 + i / 4) * 10 + 2 + i % 4, (1 + i).toByte())
        }
        val uv = ByteBuffer.allocate(20).apply {
            position(13)
            put(byteArrayOf(10, 20, 11, 21))
            position(1)
        }
        val planes = listOf(FinderPlane(y, 10, 1), FinderPlane(uv, 10, 2),
            FinderPlane(uv.duplicate().apply { position(2) }, 10, 2))
        fun sample(degrees: Int): ByteArray {
            val dst = ByteArray(12)
            planes.forEachIndexed { index, plane ->
                plane.copyTo(dst, index, input, input.oriented(degrees % 180 != 0), 2, 2, degrees)
            }
            return dst
        }
        assertArrayEquals(byteArrayOf(1,2,3,4,5,6,7,8, 20,10,21,11), sample(0))
        assertArrayEquals(byteArrayOf(5,1,6,2,7,3,8,4, 20,10,21,11), sample(90))
        assertArrayEquals(byteArrayOf(8,7,6,5,4,3,2,1, 21,11,20,10), sample(180))
        assertArrayEquals(byteArrayOf(4,8,3,7,2,6,1,5, 21,11,20,10), sample(270))
    }

    @Test fun downsamplePortraitKeyframeWithoutRotatingItAgain() {
        val input = VideoSize(4, 8)
        val dst = ByteArray(8)
        val plane = FinderPlane(ByteBuffer.wrap(ByteArray(32) { it.toByte() }), 4, 1)
        plane.copyTo(dst, 0, input, input.scaled(4), 0, 0, 0)
        assertArrayEquals(byteArrayOf(0,2,8,10,16,18,24,26), dst)
    }
}
