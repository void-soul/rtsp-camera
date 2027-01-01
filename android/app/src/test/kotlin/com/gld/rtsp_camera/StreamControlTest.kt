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

    @Test fun modeIsAnExclusiveCommand() {
        for (mode in StreamMode.entries) {
            val name = mode.name.lowercase()
            val patch = parse(""" { "mode" : "$name" } """)
            assertEquals(StreamUpdate(mode = mode), patch)
            assertTrue(patch!!.valid())
        }
        for (bad in listOf("""{"mode":"auto"}""", """{"mode":"SPORTS"}""", """{"mode":true}""",
                """{"mode":1}""", """{"mode":null}""", """{"mode":"1920x1080"}""", """{"resolution":"sports"}""",
                """{"mode":"sports","mode":"manual"}""", """{"mode":"manual","fps":30}""",
                """{"streaming":false,"mode":"sports"}""", """{"mode":"balanced","previewEnabled":true}""",
                """{"modeWritable":true}""")) assertNull(bad, parse(bad))
    }

    @Test fun independentRecordingRate() {
        val file = parse("""{"resolution":"3840x2160","fps":60,"recordingBitrate":100}""")!!
        assertEquals(100, file.recordingBitrate)
        assertNull(file.bitrate)
        assertFalse(file.manual)
        for (rate in listOf(1, 80, 100, 120, 150, 200))
            assertTrue(parse("""{"recordingBitrate":$rate}""")!!.valid())
        for (rate in listOf(-1, 0, 201))
            assertFalse(parse("""{"recordingBitrate":$rate}""")!!.valid())
        for (bad in listOf("""{"recordingBitrate":true}""", """{"recordingBitrate":"100"}""",
                """{"recordingBitrate":100,"recordingBitrate":50}""", """{"recordingBitrate":100,"streaming":true}"""))
            assertNull(parse(bad))
    }

    @Test fun recordingLimitsAndThermalProtection() {
        assertEquals(200, RecordingRate.ceiling(3840, 2160, 60, true, 250))
        assertEquals(150, RecordingRate.ceiling(3840, 2160, 60, false, 200))
        assertEquals(92, RecordingRate.ceiling(1920, 1080, 60, true, 92))
        assertEquals(100, RecordingRate.ceiling(1920, 1080, 30, true, 200))
        assertEquals(60, RecordingRate.ceiling(1280, 720, 60, true, 200))
        assertEquals(listOf(80, 92), RecordingRate.options(92, 150).filter { it > 60 })
        val controller = BitrateController()
        controller.reset(200_000_000, false, 0L, tcp = true, slowBand = true)
        assertEquals(200_000_000, controller.target)
        controller.setThermal(0.75)
        assertEquals(150_000_000, controller.target)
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
