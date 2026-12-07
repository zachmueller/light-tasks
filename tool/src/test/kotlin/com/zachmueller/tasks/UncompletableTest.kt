package com.zachmueller.tasks

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Todoist's `* ` rule: such a task can't be completed, and the prefix isn't shown. */
class UncompletableTest {
    private val today = LocalDate.of(2026, 12, 7)
    private val utc = ZoneId.of("UTC")

    @Test
    fun onlyALeadingAsteriskAndSpaceMakesATaskUncompletable() {
        assertFalse(isCompletable("* Weekly review"))
        assertTrue(isCompletable("Weekly review"))
        assertTrue(isCompletable("*bold* is markdown, not the prefix"))
        assertTrue(isCompletable("Note * in the middle"))
        assertTrue(isCompletable(" * leading space"))
        assertTrue(isCompletable("*"))
    }

    @Test
    fun theMarkTellsTheTwoApart() {
        assertEquals(COMPLETABLE_MARK, completionMark("Buy milk"))
        assertEquals(UNCOMPLETABLE_MARK, completionMark("* Errands"))
    }

    @Test
    fun titlesHideThePrefixAndStillMakeLinksReadable() {
        assertEquals("Errands", taskTitle("* Errands"))
        assertEquals("Read the spec↗", taskTitle("* Read [the spec](https://example.com)"))
        assertEquals("Buy milk", taskTitle("Buy milk"))
        // only one prefix is Todoist's; the rest is the title
        assertEquals("* nested", taskTitle("* * nested"))
    }

    @Test
    fun upcomingRowsShowTheTitleWithoutThePrefix() {
        val task = TodoistTask(id = "1", content = "* Errands", due = TodoistDue(date = "2026-12-07"))
        val row = buildUpcomingSections(listOf(task), today, utc).single().rows.single()
        assertEquals("Errands", row.content)
        assertEquals(task, row.task)
    }

    @Test
    fun pinnedRowsShowTheTitleWithoutThePrefix() {
        val task = TodoistTask(id = "1", content = "* Errands", due = TodoistDue(date = "2026-12-07"))
        val section = buildReminderSection(listOf(Pin("1", task, 0L)), emptyMap(), today, utc)
        assertEquals("Errands", section!!.rows.single().content)
    }

    @Test
    fun uncompletableTasksGetNoComplete() {
        assertEquals(listOf(null, DetailAction.Reschedule, null), detailActions(completionPending = false, pinned = false, completable = false))
        assertEquals(
            listOf(DetailAction.Snooze, DetailAction.Reschedule, DetailAction.Dismiss),
            detailActions(completionPending = false, pinned = true, completable = false),
        )
    }

    @Test
    fun completableTasksKeepComplete() {
        assertEquals(listOf(DetailAction.Reschedule, DetailAction.Complete), detailActions(completionPending = false, pinned = false, completable = true))
        assertEquals(
            listOf(DetailAction.Snooze, DetailAction.Reschedule, DetailAction.Dismiss, DetailAction.Complete),
            detailActions(completionPending = false, pinned = true, completable = true),
        )
    }

    @Test
    fun aQueuedCompletionKeepsUndoEvenIfTheTaskBecameUncompletable() {
        listOf(true, false).forEach { completable ->
            assertEquals(listOf(null, DetailAction.Undo, null), detailActions(completionPending = true, pinned = false, completable = completable))
        }
    }
}
