package com.gld.rtsp_camera

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CapturePresetsTest {
    private val sample = """{"version":1,"name":"球场","resolution":"1920x1080","fps":60,"bitrate":25,"recordingBitrate":60,"gop":5,"adaptiveBitrate":true,"shutter":500,"stabilization":true,"codec":"h265","orientation":"auto"}"""

    @Test fun roundTripsBothLanguagesAndRejectsInvalidValues() {
        for (p in CapturePreset.builtins(true) + CapturePreset.builtins(false)) {
            assertEquals(p, CapturePreset.parse(p.json()))
            val patch = StreamUpdate.parse(p.stream().toString().toByteArray())!!
            assertNull(patch.streaming)
            assertTrue(patch.valid())
        }
        val p = CapturePreset.parse(sample)!!
        assertEquals("球场",p.name)
        assertEquals(p,CapturePreset.parse(p.json()))
        for ((key,value) in listOf("fps" to "60", "adaptiveBitrate" to 1, "shutter" to 30,
            "orientation" to "tilted", "gop" to 0, "version" to 2, "name" to " ")) {
            assertNull(CapturePreset.parse(JSONObject(sample).put(key,value).toString()))
        }
    }

    @Test fun checksEachCameraBeforeWriting() {
        val p = CapturePreset.parse(sample)!!
        val s = JSONObject("""{"ready":true,"starting":false,"streaming":false,"recording":false,"stopping":false,"codec":"h265","orientation":"auto","formats":[{"resolution":"1920x1080","fps":[60,30]}],"recordingBitrate":40,"fps":30,"resolution":"1920x1080"}""")
        val d = JSONObject("""{"shutterOptions":[0,500],"stabilizationSupported":true}""")
        assertNull(p.issue(s,d))
        assertEquals("format",p.copy(fps=120).issue(s,d))
        assertEquals("shutter",p.copy(shutter=4000).issue(s,d))
        assertEquals("codec",p.copy(codec="h264").issue(s,d))
        assertEquals("orientation",p.copy(orientation="portrait").issue(s,d))
        assertEquals("stabilization",p.issue(s,d.put("stabilizationSupported",false)))
        assertEquals("bitrate",p.issue(s.put("fps",60).put("maxRecordingBitrate",30),d))
        assertEquals("busy",p.issue(s.put("recording",true),d))
    }
}
