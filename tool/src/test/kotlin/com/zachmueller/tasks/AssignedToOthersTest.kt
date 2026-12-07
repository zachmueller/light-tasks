package com.zachmueller.tasks

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssignedToOthersTest {
    private val me = "111"

    private fun task(id: String, assignee: String? = null) =
        TodoistTask(id = id, content = "Task $id", assigneeId = assignee)

    @Test
    fun taskAssignedToSomeoneElseIsHidden() {
        assertTrue(isAssignedToOthers(task("1", assignee = "222"), me))
    }

    @Test
    fun taskAssignedToMeShows() {
        assertFalse(isAssignedToOthers(task("1", assignee = me), me))
    }

    @Test
    fun unassignedTaskShows() {
        assertFalse(isAssignedToOthers(task("1"), me))
        assertFalse(isAssignedToOthers(task("1", assignee = ""), me))
    }

    @Test
    fun everythingShowsWhileMyIdIsUnknown() {
        assertFalse(isAssignedToOthers(task("1", assignee = "222"), null))
        assertFalse(isAssignedToOthers(task("1", assignee = "222"), ""))
    }

    @Test
    fun pinsUseTheLatestCopyOfTheTask() {
        val pins = listOf(
            // pinned while it was mine; since reassigned
            Pin("a", task("a", assignee = me), firedAtMillis = 1),
            // pinned while someone else's; since reassigned to me
            Pin("b", task("b", assignee = "222"), firedAtMillis = 2),
            // not in the latest fetch: the snapshot decides
            Pin("c", task("c", assignee = "222"), firedAtMillis = 3),
            Pin("d", task("d"), firedAtMillis = 4),
        )
        val latest = mapOf("a" to task("a", assignee = "222"), "b" to task("b", assignee = me))

        assertEquals(listOf("b", "d"), pinsShownInUpcoming(pins, latest, me).map { it.taskId })
    }

    @Test
    fun allPinsShowWhileMyIdIsUnknown() {
        val pins = listOf(Pin("a", task("a", assignee = "222"), firedAtMillis = 1))

        assertEquals(pins, pinsShownInUpcoming(pins, emptyMap(), null))
    }

    @Test
    fun queuedReassignmentHidesTheTask() {
        val original = task("1", assignee = me)
        val edit = PendingAction.Edit(
            id = "e1",
            createdAtMillis = 1,
            task = original,
            edit = TaskEdit(assignee = AssigneeEdit("222")),
        )

        val shown = withPendingChanges(listOf(original), listOf(edit), java.time.ZoneId.of("UTC"))

        assertTrue(isAssignedToOthers(shown.single(), me))
    }
}
