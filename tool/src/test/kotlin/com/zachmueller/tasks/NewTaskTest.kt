package com.zachmueller.tasks

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewTaskTest {
    private val today = LocalDate.of(2026, 12, 7) // a Monday
    private val newYork = ZoneId.of("America/New_York")

    // due fields

    @Test
    fun oneOffDatesGoAsExactFields() {
        assertEquals(UpdateTaskRequest(dueDate = "2026-12-14"), DueChoice("2026-12-14").toRequest(newYork))
        // 5 PM in New York (UTC-5 in December) is 22:00 UTC
        assertEquals(
            UpdateTaskRequest(dueDatetime = "2026-12-14T22:00:00Z"),
            DueChoice("2026-12-14", time = "17:00").toRequest(newYork),
        )
    }

    @Test
    fun repeatsGoAsAnEnglishDueStringWithTheTimeThenTheStartDate() {
        fun phrase(repeat: Repeat, date: String = "2026-12-14", time: String? = "17:00") =
            DueChoice(date, time, repeat).toRequest(newYork).dueString
        assertEquals("every day at 17:00 starting on Dec 14 2026", phrase(Repeat.Daily))
        assertEquals("every workday starting on Dec 14 2026", phrase(Repeat.Weekdays, time = null))
        assertEquals("every mon at 17:00 starting on Dec 14 2026", phrase(Repeat.Weekly))
        assertEquals("every 14th at 17:00 starting on Dec 14 2026", phrase(Repeat.Monthly))
        assertEquals("every 1st starting on Jan 1 2027", phrase(Repeat.Monthly, "2027-01-01", null))
        assertEquals("every 22nd starting on Dec 22 2026", phrase(Repeat.Monthly, "2026-12-22", null))
        assertEquals("every 11th starting on Dec 11 2026", phrase(Repeat.Monthly, "2026-12-11", null))
        assertEquals("every Dec 14 at 17:00 starting on Dec 14 2026", phrase(Repeat.Yearly))
        assertEquals("en", DueChoice("2026-12-14", repeat = Repeat.Daily).toRequest(newYork).dueLang)
    }

    @Test
    fun updateCarriesOnlyWhatWasPicked() {
        val draft = TaskDraft(title = "Call mom")
        assertTrue(draft.updateRequest(parsedLabels = listOf("phone"), zone = newYork).isEmpty)
        assertNull(draft.moveRequest())
    }

    @Test
    fun pickedLabelsAreAddedToTheParsedOnes() {
        val draft = TaskDraft(title = "x", labels = listOf("Errands", "phone"))
        assertEquals(listOf("phone", "Errands"), draft.updateRequest(listOf("phone"), newYork).labels)
    }

    @Test
    fun aSectionMoveWinsOverItsProject() {
        assertEquals(MoveTaskRequest(sectionId = "s1"), TaskDraft(projectId = "p1", sectionId = "s1").moveRequest())
        assertEquals(MoveTaskRequest(projectId = "p1"), TaskDraft(projectId = "p1").moveRequest())
    }

    @Test
    fun unsetUpdateFieldsAreLeftOutOfTheJson() {
        val json = Json { explicitNulls = false }
        assertEquals("""{"due_date":"2026-12-14"}""", json.encodeToString(UpdateTaskRequest(dueDate = "2026-12-14")))
    }

    @Test
    fun numericAssigneeIdsGoAsNumbers() {
        val json = Json { explicitNulls = false }
        val update = TaskDraft(assigneeId = "2671362").updateRequest(emptyList(), newYork)
        assertEquals("""{"assignee_id":2671362}""", json.encodeToString(update))
    }

    // display

    @Test
    fun dueChoiceReadsLikeTheList() {
        assertEquals("Today", formatDueChoice(DueChoice("2026-12-07"), today))
        assertEquals("Tomorrow, 9:30 AM", formatDueChoice(DueChoice("2026-12-08", "09:30"), today))
        assertEquals(
            "Mon, Dec 14, 5:00 PM · Every week on Monday",
            formatDueChoice(DueChoice("2026-12-14", "17:00", Repeat.Weekly), today),
        )
        assertEquals("Fri, Jan 15, 2027", formatDueChoice(DueChoice("2027-01-15"), today))
    }

    @Test
    fun repeatLabelsFollowTheDate() {
        val date = LocalDate.of(2026, 12, 3)
        assertEquals("Every month on the 3rd", repeatLabel(Repeat.Monthly, date))
        assertEquals("Every year on Dec 3", repeatLabel(Repeat.Yearly, date))
        assertEquals("Every week on Thursday", repeatLabel(Repeat.Weekly, date))
    }

    // pickers

    @Test
    fun nextWeekIsNextMonday() {
        assertEquals(LocalDate.of(2026, 12, 14), quickDates(today).last().second)
        assertEquals(LocalDate.of(2026, 12, 14), quickDates(LocalDate.of(2026, 12, 13)).last().second)
    }

    @Test
    fun monthGridStartsOnSundayAndPadsBothEnds() {
        val grid = monthGrid(YearMonth.of(2026, 12)) // Dec 1 2026 is a Tuesday
        assertEquals(5, grid.size)
        assertTrue(grid.all { it.size == 7 })
        assertEquals(listOf(null, null), grid[0].take(2))
        assertEquals(LocalDate.of(2026, 12, 1), grid[0][2])
        assertEquals(LocalDate.of(2026, 12, 31), grid[4][4])
        assertNull(grid[4][5])
    }

    @Test
    fun twelveHourTimesRoundTrip() {
        assertEquals(LocalTime.MIDNIGHT, timeOf(12, 0, pm = false))
        assertEquals(LocalTime.NOON, timeOf(12, 0, pm = true))
        assertEquals(LocalTime.of(17, 7), timeOf(5, 7, pm = true))
        assertEquals(Triple(12, 0, false), twelveHourOf(LocalTime.MIDNIGHT))
        assertEquals(Triple(12, 30, true), twelveHourOf(LocalTime.of(12, 30)))
        assertEquals(Triple(11, 59, true), twelveHourOf(LocalTime.of(23, 59)))
    }

    // sending

    private class FakeOps(
        val fail: Map<String, Throwable> = emptyMap(),
        val parsedLabels: List<String> = emptyList(),
    ) : AddTaskOps {
        val calls = mutableListOf<String>()
        var lastUpdate: UpdateTaskRequest? = null

        private fun result(step: String): Result<Unit> {
            calls += step
            return fail[step]?.let { Result.failure(it) } ?: Result.success(Unit)
        }

        override suspend fun quickAdd(text: String, requestId: String) =
            result("quick").map { TodoistTask(id = "t1", content = text, labels = parsedLabels) }

        override suspend fun createLabel(name: String, requestId: String) = result("label:$name")
        override suspend fun move(taskId: String, move: MoveTaskRequest, requestId: String) = result("move")
        override suspend fun update(taskId: String, update: UpdateTaskRequest, requestId: String): Result<Unit> {
            lastUpdate = update
            return result("update")
        }
    }

    private val fullDraft = TaskDraft(
        title = "Call mom",
        projectId = "p1",
        due = DueChoice("2026-12-14"),
        labels = listOf("phone", "family"),
        newLabels = listOf("family"),
    )

    private fun queued(draft: TaskDraft?, progress: AddProgress? = null) =
        PendingAction.Add(id = "a1", text = "Call mom", createdAtMillis = 0, draft = draft, progress = progress)

    private fun send(add: PendingAction.Add, ops: FakeOps, saved: MutableList<AddProgress> = mutableListOf()) =
        runBlocking { sendAdd(add, ops, newYork) { saved += it } }

    @Test
    fun aPlainAddIsOneQuickAdd() {
        val ops = FakeOps()
        val saved = mutableListOf<AddProgress>()
        assertTrue(send(queued(null), ops, saved).isSuccess)
        assertEquals(listOf("quick"), ops.calls)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun picksAreAppliedInOrderAfterTheQuickAdd() {
        val ops = FakeOps(parsedLabels = listOf("urgent"))
        assertTrue(send(queued(fullDraft), ops).isSuccess)
        assertEquals(listOf("quick", "label:family", "move", "update"), ops.calls)
        assertEquals(listOf("urgent", "phone", "family"), ops.lastUpdate?.labels)
        assertEquals("2026-12-14", ops.lastUpdate?.dueDate)
    }

    @Test
    fun anInterruptedAddResumesWithoutCreatingTheTaskAgain() {
        val saved = mutableListOf<AddProgress>()
        val first = FakeOps(fail = mapOf("move" to IOException("dropped")))
        assertTrue(send(queued(fullDraft), first, saved).isFailure)
        val progress = saved.last()
        assertEquals(AddProgress(taskId = "t1", labelsCreated = true), progress)

        val second = FakeOps()
        assertTrue(send(queued(fullDraft, progress), second).isSuccess)
        assertEquals(listOf("move", "update"), second.calls)
    }

    @Test
    fun aRefusedLabelCreateIsIgnored() {
        val ops = FakeOps(fail = mapOf("label:family" to TodoistHttpException(400, "exists")))
        assertTrue(send(queued(fullDraft), ops).isSuccess)
        assertEquals(listOf("quick", "label:family", "move", "update"), ops.calls)
    }

    @Test
    fun aLabelCreateThatCantReachTodoistStopsTheSend() {
        val ops = FakeOps(fail = mapOf("label:family" to IOException("offline")))
        assertTrue(send(queued(fullDraft), ops).isFailure)
        assertEquals(listOf("quick", "label:family"), ops.calls)
    }

    @Test
    fun aRefusedPickIsReportedAsAddedButIncomplete() {
        val error = TodoistHttpException(400, "bad assignee")
        val ops = FakeOps(fail = mapOf("update" to error))
        val result = send(queued(fullDraft), ops)
        assertEquals(SendFailure.Rejected, classifySendFailure(result.exceptionOrNull()!!))
        assertTrue(rejectionMessage(error, created = true).startsWith("Added to Todoist, but"))
    }

    @Test
    fun stepRequestIdsAreStableAndUuidShaped() {
        assertEquals(stepRequestId("a1", "move"), stepRequestId("a1", "move"))
        assertEquals(36, stepRequestId("a1", "move").length)
        assertTrue(stepRequestId("a1", "move") != stepRequestId("a1", "update"))
    }

    @Test
    fun queuedAddsFromBeforeTheFormStillDecode() {
        val json = Json { ignoreUnknownKeys = true }
        val old = """[{"type":"add","id":"a1","text":"Buy milk","createdAtMillis":5}]"""
        val decoded = json.decodeFromString<List<PendingAction>>(old).single() as PendingAction.Add
        assertNull(decoded.draft)
        assertNull(decoded.progress)
    }
}
