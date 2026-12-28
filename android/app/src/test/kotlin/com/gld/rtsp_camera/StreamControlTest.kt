package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class StreamControlTest {
    private fun parse(json: String) = StreamUpdate.parse(json.toByteArray())

    @Test fun startStopAndBatch() {
        assertEquals(StreamUpdate(streaming = true), parse("""{"streaming":true}"""))
        assertEquals(StreamUpdate(streaming = false), parse("""{"streaming":false}"""))
        assertEquals(StreamUpdate(resolution = "1920x1080", fps = 60, bitrate = 25, gop = 3, adaptiveBitrate = false),
            parse(""" { "gop" : 3, "fps":60, "resolution":"1920x1080", "adaptiveBitrate":false,"bitrate":25 } """))
        assertFalse(parse("""{"fps":30}""")!!.manual)
        assertTrue(parse("""{"adaptiveBitrate":true}""")!!.manual)
    }

    @Test fun malformedOrAmbiguous() {
        for (s in listOf("{}", "[]", """{"fps":30,}""", """{"fps":"30"}""", """{"fps":1e2}""",
                """{"fps":30,"fps":60}""", """{"streaming":true,"gop":1}""", """{"unknown":1}""",
                """{"streaming":1}""", """{"bitrate":01}""", """{"resolution":"4K"}""",
                """{"fps":true}""", """{"gop":null}""", """{"gop":2147483648}"""))
            assertNull(s, parse(s))
    }

    @Test fun gopFramesAreNotMigratedAgain() {
        for (gop in 1..120) assertEquals(gop, SettingsManager.gopFrames(gop, true))
        assertEquals(90, SettingsManager.gopFrames(3, false))
        assertEquals(5, SettingsManager.gopFrames(5, false))
    }

    @Test fun ranges() {
        for (s in listOf("""{"bitrate":1,"gop":120}""", """{"bitrate":60,"gop":1}"""))
            assertTrue(parse(s)!!.valid())
        for (s in listOf("""{"bitrate":0}""", """{"bitrate":61}""", """{"gop":0}""",
                """{"fps":-1}""", """{"bitrate":26,"gop":121}"""))
            assertFalse(parse(s)!!.valid())
    }

    @Test fun streamUsesBoundedParser() {
        val json = """{"streaming":true}"""
        val header = ControlRequest.PUT_STREAM + "\r\nContent-Length: " + json.length
        val req = (header + "\r\n\r\n" + json).toByteArray()
        assertNull(ControlRequest.parse(req, req.size - 1))
        assertArrayEquals(json.toByteArray(), ControlRequest.parse(req, req.size)!!.body)
        for (extra in listOf("Content-Length: 1", "Transfer-Encoding: chunked")) {
            val bad = (header + "\r\n" + extra + "\r\n\r\n" + json).toByteArray()
            assertNull(ControlRequest.parse(bad, bad.size)!!.body)
        }
    }
}
