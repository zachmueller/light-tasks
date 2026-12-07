package com.zachmueller.tasks

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Completing from a circle (a row's or the detail heading's): the marks, what a tap does, and the undo-window hold. */
class CompleteFromListTest {
    private val task = TodoistTask(id = "t1", content = "Buy milk")

    private fun complete(id: String, holdUntil: Long? = null) =
        PendingAction.Complete(id = id, task = task.copy(id = "task-$id"), createdAtMillis = 0L, holdUntilMillis = holdUntil)

    @Test
    fun marksShowWhetherATaskCanBeCompletedAndWhetherItWas() {
        assertEquals("○", completionMark("Buy milk"))
        assertEquals("●", completionMark("Buy milk", completionPending = true))
        assertEquals("⊘", completionMark("* Errands"))
        // queued before it got its `* ` elsewhere: still shown as done, and still undoable
        assertEquals("●", completionMark("* Errands", completionPending = true))
    }

    @Test
    fun anEmptyCircleCompletesAFilledOneUndoesAndTheSlashedOneIsNoButton() {
        assertEquals(MarkTap.Complete, markTap("Buy milk", completionPending = false))
        assertEquals(MarkTap.Undo, markTap("Buy milk", completionPending = true))
        assertNull(markTap("* Errands", completionPending = false))
        assertEquals(MarkTap.Undo, markTap("* Errands", completionPending = true))
        assertEquals(TaskDetailResult.CompletedFromList, MarkTap.Complete.asResult())
        assertEquals(TaskDetailResult.UndoComplete, MarkTap.Undo.asResult())
    }

    @Test
    fun theDetailHeadingsCircleCompletesInPlaceAndUndoesInPlaceInsideItsWindow() {
        assertEquals(DetailMarkTap.CompleteHere, detailMarkTap("Buy milk", completionPending = false, undoWindowOpen = false))
        // ○ tapped on this screen: ● (or UNDO) takes it back and stays
        assertEquals(DetailMarkTap.UndoHere, detailMarkTap("Buy milk", completionPending = true, undoWindowOpen = true))
        // queued before the screen opened: ● is UNDO, which goes back to the list as before
        assertEquals(DetailMarkTap.UndoAndClose, detailMarkTap("Buy milk", completionPending = true, undoWindowOpen = false))
        assertEquals(DetailMarkTap.UndoAndClose, detailMarkTap("* Errands", completionPending = true, undoWindowOpen = false))
        // ⊘ is no button here either
        assertNull(detailMarkTap("* Errands", completionPending = false, undoWindowOpen = false))
    }

    @Test
    fun aCompletionIsHeldOnlyUntilItsWindowEnds() {
        val held = complete("a", holdUntil = 5_000L)
        assertTrue(held.heldAt(4_999L))
        assertFalse(held.heldAt(5_000L))
        assertFalse(complete("b").heldAt(0L))
        assertFalse(PendingAction.Add(id = "c", text = "x", createdAtMillis = 0L).heldAt(0L))
    }

    @Test
    fun flushSkipsHeldCompletionsButSendsEverythingElse() {
        var actions: List<PendingAction> = listOf(complete("held", holdUntil = 5_000L), complete("free"))
        val sent = mutableListOf<String>()
        fun flushAt(now: Long) = runBlocking {
            flushPendingActions(
                load = { actions },
                send = { sent += it.id; Result.success(Unit) },
                onSent = { done -> actions = actions.filterNot { it.id == done.id } },
                onRejected = { _, _ -> },
                now = { now },
            )
        }

        flushAt(1_000L)
        assertEquals(listOf("free"), sent)
        assertEquals(listOf("held"), actions.map { it.id })

        flushAt(5_000L)
        assertEquals(listOf("free", "held"), sent)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun theBackgroundJobWaitsForTheLastOpenWindow() {
        val actions = listOf(complete("a", holdUntil = 3_000L), complete("b", holdUntil = 6_000L), complete("c"))
        assertEquals(6_000L, holdEndsAt(actions, now = 1_000L))
        assertEquals(6_000L, holdEndsAt(actions, now = 4_000L))
        assertNull(holdEndsAt(actions, now = 6_000L))
        assertNull(holdEndsAt(emptyList(), now = 0L))
    }

    @Test
    fun theHoldSurvivesARestartAndOldQueuesStillLoad() {
        val json = Json { ignoreUnknownKeys = true }
        val queued: List<PendingAction> = listOf(complete("a", holdUntil = 5_000L))
        assertEquals(queued, json.decodeFromString<List<PendingAction>>(json.encodeToString(queued)))

        // queued by a build from before the undo window: sent straight away, as then
        val old = """[{"type":"complete","id":"x","task":{"id":"t1","content":"Buy milk"},"createdAtMillis":0}]"""
        val decoded = json.decodeFromString<List<PendingAction>>(old).single() as PendingAction.Complete
        assertNull(decoded.holdUntilMillis)
        assertFalse(decoded.heldAt(0L))
    }
}
