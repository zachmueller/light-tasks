package com.zachmueller.tasks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RescheduleTest {
    private val newYork = ZoneId.of("America/New_York")
    private val friday = LocalDate.of(2026, 12, 11)

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `an all-day date moves to the new day`() {
        assertEquals("2026-12-11", movedDueDate("2026-12-07", null, friday, newYork))
    }

    @Test
    fun `a floating time keeps its time of day`() {
        assertEquals("2026-12-11T17:00:00", movedDueDate("2026-12-07T17:00:00", null, friday, newYork))
        // Todoist's microseconds are kept as sent
        assertEquals("2026-12-11T09:30:00.000000", movedDueDate("2026-12-07T09:30:00.000000", null, friday, newYork))
    }

    @Test
    fun `a fixed time keeps its local time in the task's timezone`() {
        // 9:00 PM Dec 10 in New York is 02:00 UTC on the 11th; moved to the 12th it's 02:00 UTC on the 13th
        assertEquals(
            "2026-12-13T02:00:00Z",
            movedDueDate("2026-12-11T02:00:00Z", "America/New_York", LocalDate.of(2026, 12, 12), ZoneId.of("UTC")),
        )
    }

    @Test
    fun `a fixed time keeps 5 PM across a daylight-saving change`() {
        // 5:00 PM EDT on Oct 30 (21:00 UTC) → 5:00 PM EST on Nov 6 (22:00 UTC)
        assertEquals(
            "2026-11-06T22:00:00Z",
            movedDueDate("2026-10-30T21:00:00.000000Z", "America/New_York", LocalDate.of(2026, 11, 6), newYork),
        )
    }

    @Test
    fun `a fixed time with no timezone uses the phone's`() {
        assertEquals("2026-12-11T22:00:00Z", movedDueDate("2026-12-07T22:00:00Z", null, friday, newYork))
    }

    @Test
    fun `Todoist's GMT offset timezones are understood`() {
        assertEquals(java.time.ZoneOffset.ofHoursMinutes(5, 30), todoistZone("GMT +5:30"))
        assertEquals(java.time.ZoneOffset.ofHours(-8), todoistZone("GMT -8:00"))
        assertEquals(ZoneId.of("Europe/Madrid"), todoistZone("Europe/Madrid"))
        assertNull(todoistZone("Mars/Olympus"))
    }

    @Test
    fun `a recurring due keeps its repeat, timezone and language`() {
        val due = TodoistDue(date = "2026-12-07", string = "every mon", isRecurring = true, lang = "en")
        assertEquals(due.copy(date = "2026-12-11"), rescheduledDue(due, friday, newYork))
    }

    @Test
    fun `a task with no date gets an all-day date`() {
        assertEquals(TodoistDue(date = "2026-12-11"), rescheduledDue(null, friday, newYork))
    }

    @Test
    fun `the command sends the repeat phrase only for a recurring task`() {
        val recurring = TodoistDue(date = "2026-12-11T17:00:00", string = "every mon at 5pm", isRecurring = true, lang = "en")
        assertEquals(
            json("""{"id":"t1","due":{"date":"2026-12-11T17:00:00","string":"every mon at 5pm","is_recurring":true,"lang":"en"}}"""),
            rescheduleArgs("t1", recurring),
        )
        // a one-off's phrase ("tomorrow") would be re-read instead of the date
        val oneOff = TodoistDue(date = "2026-12-11", string = "tomorrow", isRecurring = false)
        assertEquals(json("""{"id":"t1","due":{"date":"2026-12-11","is_recurring":false}}"""), rescheduleArgs("t1", oneOff))
    }

    @Test
    fun `a fixed timezone goes along with the date`() {
        val due = TodoistDue(date = "2026-12-11T22:00:00Z", string = "every fri 5pm", isRecurring = true, timezone = "America/New_York")
        assertEquals("America/New_York", rescheduleArgs("t1", due)["due"]!!.jsonObject["timezone"].toString().trim('"'))
    }

    @Test
    fun `no date sends an explicit null due`() {
        assertEquals(JsonNull, rescheduleArgs("t1", null)["due"])
    }

    @Test
    fun `an ok status is success`() {
        assertNull(syncCommandError(json("""{"sync_status":{"u1":"ok"}}"""), "u1"))
    }

    @Test
    fun `a refused command is a Todoist error with its http code`() {
        val error = syncCommandError(
            json("""{"sync_status":{"u1":{"error":"Item not found","error_code":22,"http_code":404}}}"""),
            "u1",
        )
        assertIs<TodoistHttpException>(error)
        assertEquals(404, error.status)
        assertEquals(SendFailure.Rejected, classifySendFailure(error))
    }

    @Test
    fun `a rate-limited command is retried later`() {
        val error = syncCommandError(
            json("""{"sync_status":{"u1":{"error":"Too many requests","error_code":35,"http_code":429}}}"""),
            "u1",
        )!!
        assertEquals(SendFailure.Transient, classifySendFailure(error))
    }

    @Test
    fun `an error with no http code counts as refused`() {
        val error = syncCommandError(json("""{"sync_status":{"u1":{"error":"Invalid argument","error_code":20}}}"""), "u1")!!
        assertEquals(SendFailure.Rejected, classifySendFailure(error))
    }

    @Test
    fun `a missing status is retried`() {
        val error = syncCommandError(json("""{"sync_status":{}}"""), "u1")!!
        assertEquals(SendFailure.Transient, classifySendFailure(error))
    }

    private fun task(id: String, date: String?) =
        TodoistTask(id = id, content = "Task $id", due = date?.let { TodoistDue(date = it) })

    private fun reschedule(id: String, task: TodoistTask, date: String?, at: Long = 0) =
        PendingAction.Reschedule(id = id, task = task, due = date?.let { TodoistDue(date = it) }, createdAtMillis = at)

    @Test
    fun `queued reschedules show at their new date, the latest winning`() {
        val t1 = task("t1", "2026-12-07")
        val pending = listOf(
            reschedule("b", t1, "2026-12-12", at = 2),
            reschedule("a", t1, "2026-12-11", at = 1),
        )
        val shown = withPendingReschedules(listOf(t1, task("t2", "2026-12-08")), pending, newYork)
        assertEquals(listOf("2026-12-12", "2026-12-08"), shown.map { it.due?.date })
    }

    @Test
    fun `no date leaves the task undated`() {
        val t1 = task("t1", "2026-12-07")
        val shown = withPendingReschedules(listOf(t1), listOf(reschedule("a", t1, null)), newYork)
        assertNull(shown.single().due)
        // and so off Upcoming
        assertTrue(buildUpcomingSections(shown, LocalDate.of(2026, 12, 7), newYork).isEmpty())
    }

    @Test
    fun `a task missing from the list is added only when its new date is in range`() {
        val undated = task("t9", null)
        val soon = withPendingReschedules(emptyList(), listOf(reschedule("a", undated, "2026-12-11")), newYork, addMissingUntil = friday)
        assertEquals(listOf("t9"), soon.map { it.id })
        val later = withPendingReschedules(emptyList(), listOf(reschedule("a", undated, "2026-12-12")), newYork, addMissingUntil = friday)
        assertTrue(later.isEmpty())
        val never = withPendingReschedules(emptyList(), listOf(reschedule("a", undated, "2026-12-11")), newYork)
        assertTrue(never.isEmpty())
    }

    @Test
    fun `the calendar opens on the task's due day`() {
        assertEquals(LocalDate.of(2026, 12, 7), currentDueDay(TodoistDue(date = "2026-12-07T17:00:00"), newYork))
        assertNull(currentDueDay(null, newYork))
    }

    @Test
    fun `a queued reschedule survives a round trip through the queue's JSON`() {
        val action: PendingAction = reschedule("a", task("t1", "2026-12-07"), null)
        val codec = Json { ignoreUnknownKeys = true }
        assertEquals(action, codec.decodeFromString<PendingAction>(codec.encodeToString(action)))
    }
}
