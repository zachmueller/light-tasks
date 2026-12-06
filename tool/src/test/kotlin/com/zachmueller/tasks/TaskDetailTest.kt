package com.zachmueller.tasks

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json

class TaskDetailTest {
    private val today = LocalDate.of(2026, 7, 8)
    private val utc = ZoneId.of("UTC")
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun dueDetailNamesTheDayAndTime() {
        assertEquals("Today, 5:00 PM", formatDueDetail(TodoistDue(date = "2026-07-08T17:00:00"), today, utc))
        assertEquals("Tomorrow", formatDueDetail(TodoistDue(date = "2026-07-09"), today, utc))
        assertEquals("Fri, Jul 10", formatDueDetail(TodoistDue(date = "2026-07-10"), today, utc))
    }

    @Test
    fun dueDetailFlagsOverdue() {
        assertEquals("Overdue: Mon, Jul 6", formatDueDetail(TodoistDue(date = "2026-07-06"), today, utc))
    }

    @Test
    fun dueDetailConvertsZonedTimesToTheDeviceZone() {
        val auckland = ZoneId.of("Pacific/Auckland") // UTC+12 in July
        assertEquals(
            "Tomorrow, 2:30 AM",
            formatDueDetail(TodoistDue(date = "2026-07-08T14:30:00Z"), today, auckland),
        )
    }

    @Test
    fun dueDetailIsNullForUnparseableDates() {
        assertNull(formatDueDetail(TodoistDue(date = "not a date"), today, utc))
    }

    @Test
    fun priorityLabelMatchesTheTodoistApps() {
        assertNull(priorityLabel(1))
        assertEquals("P3", priorityLabel(2))
        assertEquals("P2", priorityLabel(3))
        assertEquals("P1", priorityLabel(4))
        assertNull(priorityLabel(0))
    }

    @Test
    fun detailLinesShowOnlyWhatTheTaskHas() {
        val bare = TodoistTask(id = "1", content = "Bare")
        assertEquals(emptyList(), detailLines(bare, projectName = null, today = today))

        val full = TodoistTask(
            id = "2",
            content = "Full",
            labels = listOf("home", "errands"),
            priority = 4,
            due = TodoistDue(date = "2026-07-09", string = "every thu", isRecurring = true),
        )
        assertEquals(
            listOf(
                "Due" to "Tomorrow",
                "Repeats" to "every thu",
                "Priority" to "P1",
                "Project" to "Inbox",
                "Labels" to "home, errands",
            ),
            detailLines(full, projectName = "Inbox", today = today),
        )
    }

    @Test
    fun oneOffTasksDontShowTheirDueString() {
        val task = TodoistTask(id = "3", content = "Once", due = TodoistDue(date = "2026-07-10", string = "Jul 10"))
        assertEquals(listOf("Due" to "Fri, Jul 10"), detailLines(task, projectName = null, today = today))
    }

    @Test
    fun decodesDetailFields() {
        val payload = """
            {
              "id": "67VJ2q6V4XX2PJwx",
              "project_id": "6X589gvj6QrgX2f5",
              "labels": ["GoodFor"],
              "content": "Charge Garmin watch",
              "description": "Before the run",
              "priority": 3,
              "child_order": 1
            }
        """.trimIndent()
        val task = json.decodeFromString<TodoistTask>(payload)
        assertEquals("Before the run", task.description)
        assertEquals("6X589gvj6QrgX2f5", task.projectId)
        assertEquals(listOf("GoodFor"), task.labels)
        assertEquals(3, task.priority)
    }

    @Test
    fun decodesProjectsFromASync() {
        val payload = """
            { "projects": [ { "id": "p1", "name": "Inbox", "color": "grey", "inbox_project": true, "child_order": 0 } ],
              "sync_token": "next", "full_sync": true }
        """.trimIndent()
        val sync = json.decodeFromString<SyncResponse>(payload)
        assertEquals(listOf(TodoistProject(id = "p1", name = "Inbox", inboxProject = true)), sync.projects)
    }
}
