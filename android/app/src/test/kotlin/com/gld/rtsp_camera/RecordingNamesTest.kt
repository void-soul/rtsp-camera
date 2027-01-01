package com.gld.rtsp_camera

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RecordingNamesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun namedStartIsOptionalAndOnlyAcceptedOnStart() {
        fun parse(json: String) = CameraCommand.Recording.parse(json.toByteArray())
        assertEquals("联赛, A", parse("""{"recording":true,"matchName":" 联赛, A "}""")?.matchName)
        assertEquals("决赛", parse("""{"matchName":"\u51b3赛","recording":true}""")?.matchName)
        assertEquals(CameraCommand.Recording(true), parse("""{"recording":true}"""))
        assertNull(parse("""{"recording":false,"matchName":"A"}"""))
        assertNull(parse("""{"recording":true,"matchName":"A","matchName":"B"}"""))
        assertNull(parse("""{"recording":true,"matchName":"..\/A"}"""))
        assertNull(parse("""{"recording":true,"matchName":null}"""))
    }

    @Test fun scheduledStartAndValidation() {
        val start = 1800000000000L
        val plan = JSONObject().put("sessionID","M1").put("startAt",start)
            .put("offsetMs",start - ConsoleClock.now() - 3500).put("uncertaintyMs",2)
        assertNotNull(TakePlan.parse(plan))
        assertEquals("决赛", TakePlan.parse(plan.put("matchName"," 决赛 "))?.matchName)
        for (bad in listOf("", " ", "..", ".hidden", "a.", "../b", "a\\b", "a:b", "a\nb", "NUL.mp4", "x".repeat(41))) {
            assertNull(bad, TakePlan.parse(plan.put("matchName",bad)))
        }
        assertNull(TakePlan.parse(plan.put("matchName",42)))
        assertEquals("é", RecordingNames.parse("e\u0301"))
    }

    @Test fun separateCamerasAndPartsDoNotOverwriteEarlierTakes() {
        val root = folder.root
        val first = RecordingNames.reserve(root,"决赛","左侧球门",1)
        assertEquals("决赛",first.parentFile?.name)
        assertEquals("左侧球门.mp4",first.name)
        first.writeText("original")
        assertEquals("左侧球门_2.mp4", RecordingNames.reserve(root,"决赛","左侧球门",2).name)
        assertEquals("左侧球门_3.mp4", RecordingNames.reserve(root,"决赛","左侧球门",1).name)
        assertEquals("右侧球门.mp4", RecordingNames.reserve(root,"决赛","右侧球门",1).name)
        assertEquals("original", first.readText())
    }
}
