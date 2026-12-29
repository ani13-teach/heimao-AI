package me.rerere.rikkahub.data.media.video

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class VideoReadRequestTest {
    private fun request(json: String = "{}") = VideoReadRequest.parse(Json.parseToJsonElement(json).jsonObject)

    @Test fun `default sheet covers full timeline with at most sixteen targets`() {
        val request = request()
        assertEquals(VideoOperation.SHEET, request.operation)
        assertEquals(360, request.edge)
        val plan = request.plan(60_000_000)
        assertEquals(16, plan.targetsUs.size)
        assertEquals(0L, plan.targetsUs.first())
        assertEquals(59_999_999L, plan.targetsUs.last())
        assertFalse(plan.truncated)
        assertNull(plan.nextStartUs)
    }

    @Test fun `frame budget returns the next unsampled target without skipping an interval`() {
        val first = request("""{"operation":"frames","start_s":1,"end_s":3,"fps":10,"limit":6}""").plan(5_000_000)
        assertEquals(listOf(1_000_000L, 1_100_000L, 1_200_000L, 1_300_000L, 1_400_000L, 1_500_000L), first.targetsUs)
        assertTrue(first.truncated)
        assertEquals(1_600_000L, first.nextStartUs)
        val second = request("""{"operation":"frames","start_s":1.6,"end_s":3,"fps":10,"limit":60}""").plan(5_000_000)
        assertEquals(first.nextStartUs, second.targetsUs.first())
        assertEquals(2_900_000L, second.targetsUs.last())
        assertFalse(second.truncated)
    }

    @Test fun `change scanning is bounded even for very long videos`() {
        val plan = request("""{"operation":"changes","fps":2}""").plan(86_400_000_000)
        assertEquals(240, plan.targetsUs.size)
        assertTrue(plan.truncated)
        assertEquals(120_000_000L, plan.nextStartUs)
    }

    @Test fun `explicit frame times are sorted and deduplicated at microsecond precision`() {
        val plan = request("""{"operation":"frames","timestamps_s":[1.5,0.2,1.5,0.20000001]}""").plan(2_000_000)
        assertEquals(listOf(200_000L, 1_500_000L), plan.targetsUs)
        assertFalse(plan.truncated)
    }

    @Test fun `invalid input fails before video decoding`() {
        listOf(
            """{"operation":"unknown"}""", """{"start_s":-1}""", """{"start_s":2,"end_s":1}""",
            """{"operation":"frames","fps":0}""", """{"operation":"frames","fps":31}""",
            """{"operation":"frames","fps":"10"}""", """{"limit":0}""", """{"limit":61}""",
            """{"count":17}""", """{"count":2.5}""", """{"edge":481}""", """{"top":21}""",
            """{"timestamps_s":[1]}""", """{"operation":"frames","timestamps_s":[]}""",
            """{"operation":"frames","timestamps_s":[null]}""", """{"operation":"frames","timestamps_s":[-1]}""",
            """{"operation":"frames","timestamps_s":[1],"start_s":0}""",
            """{"operation":"frames","timestamps_s":[1],"fps":2}""",
            """{"end_s":null}""", """{"operation":null}""", """{"fps":1e999}""",
        ).forEach { json -> assertThrows(json, IllegalArgumentException::class.java) { request(json) } }
    }

    @Test fun `out of range times and empty microsecond intervals fail against actual duration`() {
        listOf(
            """{"start_s":2}""", """{"end_s":3}""",
            """{"start_s":0,"end_s":0.00000001}""",
            """{"operation":"frames","timestamps_s":[2]}""",
        ).forEach { json -> assertThrows(json, IllegalArgumentException::class.java) { request(json).plan(2_000_000) } }
    }

    @Test fun `short timelines do not produce duplicate sample targets`() {
        val plan = request().plan(3)
        assertEquals(listOf(0L, 1L, 2L), plan.targetsUs)
    }
}
