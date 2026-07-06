package com.thelightphone.todoist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class TodoistModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    // A trimmed version of a real /api/v1/tasks/filter response page, including
    // the many extra fields the tool ignores.
    @Test
    fun deserializesFilterPageIgnoringUnknownFields() {
        val payload = """
            {
              "results": [
                {
                  "user_id": "20293836",
                  "id": "67VJ2q6V4XX2PJwx",
                  "project_id": "6X589gvj6QrgX2f5",
                  "labels": ["GoodFor"],
                  "checked": false,
                  "content": "Charge Garmin watch",
                  "priority": 1,
                  "due": {
                    "date": "2026-07-09T08:05:00",
                    "timezone": null,
                    "string": "every thu at 08:05",
                    "lang": "en",
                    "is_recurring": true
                  }
                },
                {
                  "id": "abc123",
                  "content": "Pay rent",
                  "due": { "date": "2026-07-10", "string": "Jul 10", "is_recurring": false }
                },
                {
                  "id": "no-due",
                  "content": "Someday task",
                  "due": null
                }
              ],
              "next_cursor": null
            }
        """.trimIndent()

        val page = json.decodeFromString<TaskPage>(payload)

        assertEquals(3, page.results.size)
        assertNull(page.nextCursor)

        val timed = page.results[0]
        assertEquals("Charge Garmin watch", timed.content)
        assertEquals("2026-07-09T08:05:00", timed.due?.date)
        assertTrue(timed.due!!.isRecurring)

        val allDay = page.results[1]
        assertEquals("2026-07-10", allDay.due?.date)
        assertFalse(allDay.due!!.isRecurring)

        assertNull(page.results[2].due)
    }

    @Test
    fun deserializesNextCursorForPagination() {
        val payload = """{ "results": [], "next_cursor": "abc.def" }"""
        val page = json.decodeFromString<TaskPage>(payload)
        assertEquals("abc.def", page.nextCursor)
    }
}
