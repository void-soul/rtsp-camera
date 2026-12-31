package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class CapabilityCatalogTest {
    private val rates = FormatRates("3840x2160", listOf(24, 30, 60, 120),
        listOf(24, 30), listOf(30, 60), listOf(30)) { fps, hevc, hdr ->
        when {
            hdr -> 110
            !hevc -> 92
            fps == 60 -> 200
            else -> 160
        }
    }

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
        val state = CapabilityState("0", true, true, "3840x2160", 30, "h265", true, false, false, 110)
        val hdr = rates.json(state)
        val sdr = rates.json(state.copy(hdr = false))
        assertEquals("[24,30,60,120]", hdr.getJSONArray("captureFps").toString())
        assertEquals("[24,30,60]", hdr.getJSONArray("fps").toString())
        assertEquals("[30]", hdr.getJSONArray("availableFps").toString())
        assertEquals("[30,60]", sdr.getJSONArray("availableFps").toString())
        assertEquals(hdr.toString(), rates.json(state).toString())
    }

    @Test fun recordingLimitsContainOnlyValidCodecFpsPairs() {
        val state = CapabilityState("0", true, false, "3840x2160", 30, "h265", false, false, false, 160)
        val limits = rates.json(state).getJSONObject("recordingBitrateLimits")
        val hevc = limits.getJSONObject("h265")
        assertEquals(160, hevc.getInt("30"))
        assertEquals(200, hevc.getInt("60"))
        assertFalse(hevc.has("120"))
        assertFalse(hevc.has("24"))
        assertEquals(92, limits.getJSONObject("h264").getInt("24"))
        assertEquals(110, limits.getJSONObject("hlg10").getInt("30"))
        assertFalse(limits.getJSONObject("hlg10").has("60"))
    }

    @Test fun advertisedPresetsMatchBothMenusAndRespectOlderPeers() {
        val body = org.json.JSONObject().putBitrates(92)
        assertEquals(60, body.getInt("maxBitrate"))
        assertEquals(92, body.getInt("maxRecordingBitrate"))
        assertEquals(RecordingRate.options(92), body.getJSONArray("recordingBitrateOptions").toList())
        assertEquals(RecordingRate.options(60), body.getJSONArray("bitrateOptions").toList())
        assertEquals(37, body.putBitrates(37).getInt("maxBitrate"))
        assertEquals(listOf(40, 80, 92), RecordingRate.options(92, 150,
            listOf(listOf(40, 80, 92), listOf(40, 50, 80, 100, 200))))
        assertEquals(listOf(40, 73, 80, 92), RecordingRate.options(92, 73, listOf(listOf(40, 80))))
        assertTrue(RecordingRate.options(0, 50).isEmpty())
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
