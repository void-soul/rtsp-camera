package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CameraControlTest {
    private fun parse(body: String) = CameraCommand.parse(body.toByteArray())

    @Test fun controls() {
        assertEquals(CameraCommand.Lens("0/2"), parse("""{"lens":"0/2"}"""))
        assertEquals(CameraCommand.Zoom(2.5), parse("""{"zoom":2.5}"""))
        assertEquals(CameraCommand.Focus(0.0), parse("""{"focus":0}"""))
        assertEquals(CameraCommand.Focus(1.0), parse("""{"focus":1}"""))
        assertEquals(CameraCommand.Focus(null), parse("""{"focus":"auto"}"""))
        assertEquals(CameraCommand.WhiteBalance("AUTO"), parse("""{"whiteBalance":"AUTO"}"""))
        assertEquals(CameraCommand.Rotated180(false), parse("""{"rotated180":false}"""))
    }

    @Test fun checkRanges() {
        assertTrue(parse("""{"zoom":0.6}""")!!.inRange(0.6f, 10f))
        assertFalse(parse("""{"zoom":0.599}""")!!.inRange(0.6f, 10f))
        assertTrue(CameraCommand.Zoom(0.5).inRange(0.5f, 5.0f))
        assertFalse(CameraCommand.Zoom(5.01).inRange(0.5f, 5.0f))
        assertFalse(CameraCommand.Focus(-0.01).inRange(0.5f, 5.0f))
        assertFalse(CameraCommand.Focus(1.01).inRange(0.5f, 5.0f))
    }

    @Test fun rejectInvalidCommands() {
        for (body in listOf("""{"zoom":1,"zoom":2}""", """{zoom:2}""", """{"zoom":2,}""",
            "{}", "[]", """{"lens":1}""", """{"lens":""}""",
            """{"zoom":"2"}""", """{"zoom":true}""", """{"focus":false}""",
            """{"focus":null}""", """{"focus":"manual"}""", """{"rotated180":1}""",
            """{"lens":"0","zoom":2}""", """{"zoom":1,"other":2}""",
            """{"zoom":2} garbage""", """{"other":true}""")) {
            assertNull(body, parse(body))
        }
    }

    @Test fun cameraUsesBoundedBodyParser() {
        val json = """{"zoom":1.75}"""
        val headers = ControlRequest.PUT_CAMERA + "\r\nContent-Length: " + json.length
        val request = (headers + "\r\n\r\n" + json).toByteArray()
        assertNull(ControlRequest.parse(request, request.size - 1))
        assertArrayEquals(json.toByteArray(), ControlRequest.parse(request, request.size)!!.body)
        for (header in listOf("Content-Length: 0", "Content-Length: 513", "Transfer-Encoding: chunked")) {
            val invalid = (headers + "\r\n" + header + "\r\n\r\n" + json).toByteArray()
            assertNull(ControlRequest.parse(invalid, invalid.size)!!.body)
        }
    }
}
