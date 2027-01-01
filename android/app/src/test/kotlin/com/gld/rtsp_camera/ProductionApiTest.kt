package com.gld.rtsp_camera

import org.junit.Assert.*
import org.junit.Test

class ProductionApiTest {
    private fun request(line: String, headers: String = ""): ControlRequest {
        val b = "$line HTTP/1.1\r\nHost: 192.168.1.1\r\n$headers\r\n".toByteArray()
        return checkNotNull(ControlRequest.parse(b,b.size))
    }

    @Test fun preflightAndPreviewSwitch() {
        assertEquals(CameraCommand.Preflight,request("GET /v1/preflight").cameraCommand())
        assertEquals(true, StreamUpdate.parse("""{"previewEnabled":true}""".toByteArray())?.previewEnabled)
        for (bad in listOf("""{"previewEnabled":"true"}""","""{"previewEnabled":1}""",
            """{"previewEnabled":true,"streaming":false}""","""{"previewEnabled":false,"fps":30}""")) {
            assertNull(StreamUpdate.parse(bad.toByteArray()))
        }
    }

    @Test fun stopTakeIsStrictAndOrderIndependent() {
        for (body in listOf("""{"recording":false,"takeID":"M56"}""","""{"takeID":"M56", "recording":false}"""))
            assertEquals(CameraCommand.Recording(false,takeID="M56"),CameraCommand.Recording.parse(body.toByteArray()))
        for (bad in listOf("""{"takeID":"M56","recording":true}""","""{"recording":false,"takeID":""}""",
            """{"recording":false,"takeID":"../a"}""","""{"recording":false,"takeID":"a","takeID":"b"}"""))
            assertNull(CameraCommand.Recording.parse(bad.toByteArray()))
    }

    @Test fun retiredFileRoutesDoNotAcceptRangeHeaders() {
        for (route in listOf("GET /v1/files", "GET /v1/files/abc")) {
            val q = request(route, "Range: bytes=0-1023\r\n")
            assertTrue(q.validators.isEmpty())
            assertNull(q.cameraCommand())
        }
    }

    @Test fun reverseLandscapeDoesNotAdvertiseHdr() {
        val rates = FormatRates("1920x1080",listOf(30,60),listOf(30),listOf(30),listOf(60)) { _,_,_ -> 60 }
        val unsupported = CapabilityState("0",true,false,"1920x1080",60,"h265",true,false,false,60,hlgAllowed=false)
        val json = rates.json(unsupported)
        assertEquals(0,json.getJSONArray("hlg10Fps").length())
        assertEquals(0,json.getJSONArray("availableFps").length())
        assertEquals(0,json.getJSONObject("recordingBitrateLimits").getJSONObject("hlg10").length())
        assertEquals(1,rates.json(unsupported.copy(hlgAllowed=true)).getJSONArray("hlg10Fps").length())
    }
}
