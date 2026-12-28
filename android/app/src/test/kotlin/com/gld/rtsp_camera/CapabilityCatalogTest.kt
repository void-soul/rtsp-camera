package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CapabilityCatalogTest {
    private val rates = FormatRates("3840x2160", listOf(24, 30, 60, 120),
        listOf(24, 30), listOf(30, 60), listOf(30))

    @Test fun noCrossProductBetweenFormatsCodecsAndDynamicRanges() {
        assertEquals(listOf(24, 30, 60), rates.fps)
        assertEquals(listOf(30), rates.available("h265", true, false))
        assertEquals(emptyList<Int>(), rates.available("h264", true, false))
        assertEquals(listOf(24, 30), rates.available("h264", false, false))
        assertEquals(listOf(30, 60), rates.available("h265", false, false))
        assertEquals(listOf(24, 30, 60), rates.available("h264", false, true))
        assertEquals(listOf(30), rates.available("h264", true, true))
    }

    @Test fun capabilitiesRemainStableWhenChangingConfiguration() {
        val state = CapabilityState("0", true, true, "3840x2160", 30, "h265", true, false)
        val hdr = rates.json(state)
        val sdr = rates.json(state.copy(hdr = false))
        assertEquals("[24,30,60,120]", hdr.getJSONArray("captureFps").toString())
        assertEquals("[24,30,60]", hdr.getJSONArray("fps").toString())
        assertEquals("[30]", hdr.getJSONArray("availableFps").toString())
        assertEquals("[30,60]", sdr.getJSONArray("availableFps").toString())
        assertEquals(hdr.toString(), rates.json(state).toString())
    }

    @Test fun getRequiresNoBody() {
        val line = "GET /v1/capabilities HTTP/1.1"
        val bytes = (line + "\r\nHost: camera\r\n\r\n").toByteArray()
        assertEquals(line, ControlRequest.parse(bytes, bytes.size)?.line)
    }

    @Test fun repeatedQueriesValidateOnlyTheCurrentSnapshot() {
        val response = CapabilityResponse("主摄", false)
        val full = response.packet(emptyList())
        assertTrue(String(full).contains("Content-Length: 6\r\n"))
        val bytes = "GET /v1/capabilities HTTP/1.1\r\nif-none-match: \"old\", W/${response.tag}\r\n\r\n".toByteArray()
        val fields = ControlRequest.parse(bytes, bytes.size)!!.validators
        val hit = String(response.packet(fields))
        assertTrue(hit.startsWith("HTTP/1.1 304 "))
        assertEquals("", hit.substringAfter("\r\n\r\n"))
        assertSame(full, response.packet(listOf("\"old\"")))
        assertTrue(String(CapabilityResponse("长焦", true).packet(fields)).startsWith("HTTP/1.1 200 "))
    }

    @Test fun onlyFullLiveSnapshotsConsumeTheBurstBudget() {
        val live = CapabilityResponse("{}", true)
        val idle = CapabilityResponse("{}", false)
        repeat(12) { assertTrue(String(idle.packet(emptyList(), 0)).contains("200 OK")) }
        repeat(3) { assertTrue(String(live.packet(emptyList(), 0)).contains("200 OK")) }
        assertTrue(String(live.packet(emptyList(), 99_999_999)).contains("429 Too Many Requests"))
        assertTrue(String(live.packet(listOf(live.tag), 99_999_999)).contains("304 Not Modified"))
        assertTrue(String(live.packet(emptyList(), 100_000_000)).contains("200 OK"))
    }
}
