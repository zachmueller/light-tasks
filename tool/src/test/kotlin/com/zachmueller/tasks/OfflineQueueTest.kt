package com.zachmueller.tasks

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineQueueTest {
    private fun add(id: String, text: String = "Buy milk tomorrow", at: Long = 0, failure: String? = null) =
        PendingAction.Add(id = id, text = text, createdAtMillis = at, failure = failure)

    private fun complete(id: String, taskId: String) =
        PendingAction.Complete(id = id, task = TodoistTask(id = taskId, content = "Task $taskId"), createdAtMillis = 0)

    /** An in-memory queue run through [flushPendingActions], applying results like OfflineSync does. */
    private class FakeQueue(initial: List<PendingAction>, val outcome: (PendingAction) -> Result<Unit>) {
        var actions = initial
        val sendOrder = mutableListOf<String>()

        fun flush() = runBlocking {
            flushPendingActions(
                load = { actions },
                send = { sendOrder += it.id; outcome(it) },
                onSent = { sent -> actions = actions.filterNot { it.id == sent.id } },
                onRejected = { action, error ->
                    actions = when (action) {
                        is PendingAction.Add -> actions.map { if (it.id == action.id) action.copy(failure = rejectionMessage(error)) else it }
                        is PendingAction.Reschedule, is PendingAction.Edit, is PendingAction.Complete -> actions.filterNot { it.id == action.id }
                    }
                },
            )
        }
    }

    @Test
    fun sendsEverythingOldestFirstWhenOnline() {
        val queue = FakeQueue(listOf(add("a"), complete("b", "t1"), add("c"))) { Result.success(Unit) }
        val result = queue.flush()
        assertEquals(listOf("a", "b", "c"), queue.sendOrder)
        assertEquals(listOf("a", "b", "c"), result.sent.map { it.id })
        assertNull(result.stoppedBy)
        assertTrue(queue.actions.isEmpty())
    }

    @Test
    fun stopsAtTheFirstNetworkErrorAndKeepsTheRest() {
        val queue = FakeQueue(listOf(add("a"), add("b"), add("c"))) {
            if (it.id == "b") Result.failure(IOException("no route")) else Result.success(Unit)
        }
        val result = queue.flush()
        assertEquals(SendFailure.Transient, result.stoppedBy)
        assertEquals(listOf("a", "b"), queue.sendOrder)
        assertEquals(listOf("b", "c"), queue.actions.map { it.id })
    }

    @Test
    fun serverErrorsAndRateLimitsAreRetriedLater() {
        listOf(500, 503, 429, 408).forEach { status ->
            val queue = FakeQueue(listOf(add("a"))) { Result.failure(TodoistHttpException(status, "")) }
            assertEquals(SendFailure.Transient, queue.flush().stoppedBy, "HTTP $status")
            assertEquals(listOf("a"), queue.actions.map { it.id })
        }
    }

    @Test
    fun aRejectedTokenStopsWithoutLosingAnything() {
        val queue = FakeQueue(listOf(add("a"), complete("b", "t1"))) { Result.failure(InvalidTokenException()) }
        val result = queue.flush()
        assertEquals(SendFailure.TokenRejected, result.stoppedBy)
        assertEquals(listOf("a", "b"), queue.actions.map { it.id })
    }

    @Test
    fun aRejectedAddIsKeptAsFailedAndTheRestStillSend() {
        val queue = FakeQueue(listOf(add("a"), add("b"))) {
            if (it.id == "a") Result.failure(TodoistHttpException(400, "bad")) else Result.success(Unit)
        }
        val result = queue.flush()
        assertNull(result.stoppedBy)
        assertEquals(listOf("a"), result.rejected.map { it.id })
        val kept = queue.actions.single() as PendingAction.Add
        assertEquals("a", kept.id)
        assertEquals("Todoist couldn't add this (error 400).", kept.failure)
        assertEquals(false, kept.sendable)
    }

    @Test
    fun aRejectedCompleteIsDropped() {
        val queue = FakeQueue(listOf(complete("a", "t1"))) { Result.failure(TodoistHttpException(400, "")) }
        queue.flush()
        assertTrue(queue.actions.isEmpty())
    }

    @Test
    fun failedAddsAreNotResentUntilRetried() {
        val queue = FakeQueue(listOf(add("a", failure = "nope"), add("b"))) { Result.success(Unit) }
        queue.flush()
        assertEquals(listOf("b"), queue.sendOrder)
        assertEquals(listOf("a"), queue.actions.map { it.id })
    }

    @Test
    fun eachActionIsTriedOnceEvenIfItCantBeRemoved() {
        // a queue whose writes are lost (e.g. storage failing) must not loop forever
        val actions = listOf(add("a"), add("b"))
        val sent = mutableListOf<String>()
        val result = runBlocking {
            flushPendingActions(
                load = { actions },
                send = { sent += it.id; Result.success(Unit) },
                onSent = {},
                onRejected = { _, _ -> },
            )
        }
        assertEquals(listOf("a", "b"), sent)
        assertEquals(2, result.sent.size)
    }

    @Test
    fun anActionRemovedMidFlushIsNotSent() {
        var actions: List<PendingAction> = listOf(add("a"), add("b"))
        val sent = mutableListOf<String>()
        runBlocking {
            flushPendingActions(
                load = { actions },
                send = {
                    sent += it.id
                    // the user REMOVEs "b" while "a" is in flight
                    actions = actions.filterNot { a -> a.id == "b" }
                    Result.success(Unit)
                },
                onSent = { s -> actions = actions.filterNot { it.id == s.id } },
                onRejected = { _, _ -> },
            )
        }
        assertEquals(listOf("a"), sent)
    }

    @Test
    fun classifiesFailures() {
        assertEquals(SendFailure.TokenRejected, classifySendFailure(InvalidTokenException()))
        assertEquals(SendFailure.Rejected, classifySendFailure(TodoistHttpException(400, "")))
        assertEquals(SendFailure.Rejected, classifySendFailure(TodoistHttpException(404, "")))
        assertEquals(SendFailure.Transient, classifySendFailure(TodoistHttpException(502, "")))
        assertEquals(SendFailure.Transient, classifySendFailure(IOException()))
        assertEquals(SendFailure.Transient, classifySendFailure(RuntimeException("timeout")))
    }

    @Test
    fun notSyncedSectionListsQueuedAddsAsTypedOldestFirst() {
        val pending = listOf(
            add("b", text = "Call mom fri", at = 2),
            complete("c", "t1"),
            add("a", text = "Buy milk tomorrow 5pm", at = 1, failure = "nope"),
        )
        val section = buildNotSyncedSection(pending)!!
        assertEquals(NOT_SYNCED_HEADER, section.header)
        assertEquals(listOf("Buy milk tomorrow 5pm", "Call mom fri"), section.rows.map { it.content })
        assertEquals(listOf(FAILED_LABEL, null), section.rows.map { it.timeLabel })
        assertEquals(listOf("a", "b"), section.rows.map { it.pendingAdd?.id })
    }

    @Test
    fun noNotSyncedSectionWithoutQueuedAdds() {
        assertNull(buildNotSyncedSection(emptyList()))
        assertNull(buildNotSyncedSection(listOf(complete("c", "t1"))))
    }

    @Test
    fun pendingCompletionsAreMarkedWhereverTheTaskShows() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 7, 8)
        val tasks = listOf(
            TodoistTask(id = "t1", content = "Pay rent", due = TodoistDue(date = "2026-07-08")),
            TodoistTask(id = "t2", content = "Standup", due = TodoistDue(date = "2026-07-08")),
        )
        val sections = markPendingCompletions(buildUpcomingSections(tasks, today, zone), listOf(complete("c", "t1")))
        val rows = sections.single().rows.associateBy { it.task.id }
        assertTrue(rows.getValue("t1").completionPending)
        assertEquals(false, rows.getValue("t2").completionPending)
    }

    @Test
    fun titleSaysOfflineThenPendingCountThenRefreshing() {
        assertEquals("Upcoming (offline)", homeTitle(HomeView.Upcoming, offline = true, toSync = 2, refreshing = true))
        assertEquals("Upcoming · 2 to sync", homeTitle(HomeView.Upcoming, offline = false, toSync = 2, refreshing = true))
        assertEquals("Upcoming…", homeTitle(HomeView.Upcoming, offline = false, toSync = 0, refreshing = true))
        assertEquals("Upcoming", homeTitle(HomeView.Upcoming, offline = false, toSync = 0, refreshing = false))
    }

    @Test
    fun queueRoundTripsThroughJson() {
        val json = Json { ignoreUnknownKeys = true }
        val queue: List<PendingAction> = listOf(add("a", failure = "nope"), complete("b", "t1"))
        assertEquals(queue, json.decodeFromString<List<PendingAction>>(json.encodeToString(queue)))
    }
}
