package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class MovieRecorderTest {
    @Test fun interleavesBothArrivalOrdersAtSegmentBoundaries() {
        fun frame(video: Boolean, pts: Long) = MovieSample(video, pts, byteArrayOf(), video)
        val late = frame(false, 9_990_000)
        val cut = frame(true, 10_000_000)
        val tied = frame(false, 10_000_000)
        val early = frame(false, 10_010_000)
        for (arrival in listOf(listOf(cut, late, tied, early), listOf(late, tied, early, cut))) {
            val written = mutableListOf<MovieSample>()
            val mux = MovieInterleaver { written.add(it) }
            arrival.forEach(mux::add)
            mux.finish()
            assertEquals(listOf(late, cut, tied, early), written)
        }
    }

    @Test fun stalledAudioDoesNotBlockVideoForever() {
        val written = mutableListOf<Long>()
        val mux = MovieInterleaver { written.add(it.pts) }
        for (pts in listOf(0L, 100_000L, 250_000L)) mux.add(MovieSample(true, pts, byteArrayOf(), pts == 0L))
        assertEquals(listOf(0L), written)
        mux.finish()
        assertEquals(listOf(0L, 100_000L, 250_000L), written)
    }

    @Test fun validateRecordingCommands() {
        for (value in listOf(true, false)) {
            val payload = """ { "recording" : $value } """.toByteArray()
            val msg = "PUT /v1/recording HTTP/1.1\r\nContent-Length: ${payload.size}\r\n\r\n".toByteArray() + payload
            assertNull(ControlRequest.parse(msg, msg.size - 1))
            val request = ControlRequest.parse(msg, msg.size)!!
            assertEquals(ControlRequest.PUT_RECORDING, request.line)
            assertEquals(value, CameraCommand.Recording.parse(request.body!!)!!.enabled)
        }
        for (invalid in listOf("{}", """{"recording":1}""", """{"recording":"false"}""",
            """{"recording":true,"recording":false}""", """{"recording":true,"path":"/"}""")) {
            assertNull(CameraCommand.Recording.parse(invalid.toByteArray()))
        }
    }

    @Test fun segmentSettingsAreExclusiveAndStrict() {
        for (mode in MovieSegment.entries) {
            val body = """{"segment":"${mode.code}"}"""
            assertEquals(CameraCommand.Recording(segment = mode), CameraCommand.Recording.parse(body.toByteArray()))
        }
        for (bad in listOf("""{"segment":"off","recording":true}""", """{"segment":"5GB"}""",
            """{"segment":0}""", """{"segment":"off","segment":"2GB"}""")) {
            assertNull(CameraCommand.Recording.parse(bad.toByteArray()))
        }
    }

    @Test fun sourceTimeOrEncodedBytesTriggerSplits() {
        for ((mode, seconds) in mapOf(MovieSegment.S10 to 10, MovieSegment.M10 to 600,
            MovieSegment.M30 to 1800, MovieSegment.M60 to 3600)) {
            assertFalse(mode.shouldSplit(seconds * 1_000_000L - 1, Long.MAX_VALUE))
            assertTrue(mode.shouldSplit(seconds * 1_000_000L, 0))
        }
        for ((mode, bytes) in mapOf(MovieSegment.MB100 to 100_000_000L,
            MovieSegment.GB2 to 2_000_000_000L, MovieSegment.GB4 to 4_000_000_000L)) {
            assertFalse(mode.shouldSplit(Long.MAX_VALUE, bytes - 1))
            assertTrue(mode.shouldSplit(0, bytes))
        }
        assertFalse(MovieSegment.OFF.shouldSplit(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test fun backpressureLimitsBothSmallAudioBuffersAndLargeKeyframes() {
        val budget = MovieBudget()
        repeat(180) { assertTrue(budget.take(1)) }
        assertFalse(budget.take(1))
        repeat(180) { budget.release(1) }
        assertTrue(budget.take(12 * 1024 * 1024))
        assertFalse(budget.take(1))
        budget.release(12 * 1024 * 1024)
        assertFalse(budget.take(Int.MAX_VALUE))
        assertTrue(budget.take(1024))
    }
}
