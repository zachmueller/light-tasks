package com.thelightphone.todoist

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TodoistUpcomingTest {
    private val today = LocalDate.of(2026, 7, 8)
    private val utc = ZoneId.of("UTC")

    private fun task(id: String, content: String, dueDate: String?, recurring: Boolean = false) =
        TodoistTask(
            id = id,
            content = content,
            due = dueDate?.let { TodoistDue(date = it, isRecurring = recurring) },
        )

    @Test
    fun groupsOverdueFirstThenChronologicalDays() {
        val tasks = listOf(
            task("1", "Pay rent", "2026-07-10"),
            task("2", "Overdue thing", "2026-07-05"),
            task("3", "Today thing", "2026-07-08"),
            task("4", "Tomorrow thing", "2026-07-09"),
        )

        val sections = buildUpcomingSections(tasks, today, utc)

        assertEquals(
            listOf("Overdue", "Today", "Tomorrow", "Fri, Jul 10"),
            sections.map { it.header },
        )
        assertEquals("Overdue thing", sections[0].rows.single().content)
        assertEquals("Today thing", sections[1].rows.single().content)
    }

    @Test
    fun excludesTasksWithNoDueDate() {
        val tasks = listOf(
            task("1", "No date", null),
            task("2", "Has date", "2026-07-08"),
        )

        val sections = buildUpcomingSections(tasks, today, utc)

        assertEquals(1, sections.size)
        assertEquals("Today", sections.single().header)
        assertEquals("Has date", sections.single().rows.single().content)
    }

    @Test
    fun noOverdueSectionWhenNothingOverdue() {
        val tasks = listOf(task("1", "Future", "2026-07-09"))
        val sections = buildUpcomingSections(tasks, today, utc)
        assertTrue(sections.none { it.header == "Overdue" })
    }

    @Test
    fun sortsWithinDayAllDayBeforeTimedThenByTime() {
        val tasks = listOf(
            task("1", "Evening", "2026-07-08T18:00:00Z"),
            task("2", "Morning", "2026-07-08T09:00:00Z"),
            task("3", "All day", "2026-07-08"),
        )

        val rows = buildUpcomingSections(tasks, today, utc).single().rows

        assertEquals(listOf("All day", "Morning", "Evening"), rows.map { it.content })
        assertNull(rows[0].timeLabel)
        assertEquals("9:00 AM", rows[1].timeLabel)
        assertEquals("6:00 PM", rows[2].timeLabel)
    }

    @Test
    fun convertsZonedInstantIntoTargetZone() {
        // 23:30 UTC on Jul 8 is 19:30 on Jul 8 in New York (EDT, UTC-4).
        val tasks = listOf(task("1", "Late meeting", "2026-07-08T23:30:00Z"))
        val ny = ZoneId.of("America/New_York")

        val sections = buildUpcomingSections(tasks, today, ny)

        val row = sections.single().rows.single()
        assertEquals("Today", sections.single().header)
        assertEquals("7:30 PM", row.timeLabel)
    }

    @Test
    fun floatingLocalTimeUsedAsIs() {
        val tasks = listOf(task("1", "Floating", "2026-07-08T08:05:00", recurring = true))
        val row = buildUpcomingSections(tasks, today, utc).single().rows.single()
        assertEquals("8:05 AM", row.timeLabel)
        assertTrue(row.isRecurring)
    }
}
