package com.zachmueller.tasks

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.serialization.json.Json

class RemindersTest {
    private val utc = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 7, 8)

    private fun millis(iso: String, zone: ZoneId = utc) =
        LocalDateTime.parse(iso).atZone(zone).toInstant().toEpochMilli()

    private val now = millis("2026-07-08T12:00:00")

    private fun task(id: String, due: String?, content: String = "Task $id", checked: Boolean = false) =
        TodoistTask(id = id, content = content, due = due?.let { TodoistDue(date = it) }, checked = checked)

    private fun absolute(id: String, taskId: String, at: String) =
        TodoistReminder(id = id, taskId = taskId, type = "absolute", due = TodoistDue(date = at))

    private fun relative(id: String, taskId: String, minutes: Int) =
        TodoistReminder(id = id, taskId = taskId, type = "relative", minuteOffset = minutes)

    // ---- fire times

    @Test
    fun absoluteRemindersFireAtTheirOwnTime() {
        assertEquals(
            millis("2026-07-08T15:30:00"),
            reminderFireTime(absolute("r", "t", "2026-07-08T15:30:00"), task = null, zone = utc),
        )
    }

    @Test
    fun relativeRemindersFireBeforeTheTaskIsDue() {
        val t = task("t", "2026-07-08T17:00:00")
        assertEquals(millis("2026-07-08T16:30:00"), reminderFireTime(relative("r", "t", 30), t, utc))
        assertEquals(millis("2026-07-08T17:00:00"), reminderFireTime(relative("r", "t", 0), t, utc))
    }

    @Test
    fun relativeRemindersNeedADueTime() {
        assertNull(reminderFireTime(relative("r", "t", 30), task("t", "2026-07-08"), utc))
        assertNull(reminderFireTime(relative("r", "t", 30), task("t", due = null), utc))
        assertNull(reminderFireTime(relative("r", "t", 30), task = null, zone = utc))
    }

    @Test
    fun deletedLocationAndUnknownRemindersNeverFire() {
        val t = task("t", "2026-07-08T17:00:00")
        assertNull(reminderFireTime(relative("r", "t", 30).copy(isDeleted = true), t, utc))
        assertNull(reminderFireTime(TodoistReminder(id = "r", taskId = "t", type = "location"), t, utc))
        assertNull(reminderFireTime(absolute("r", "t", "garbage"), t, utc))
    }

    @Test
    fun zonedReminderTimesAreTheSameInstantEverywhere() {
        val auckland = ZoneId.of("Pacific/Auckland")
        val r = absolute("r", "t", "2026-07-08T03:00:00Z")
        assertEquals(reminderFireTime(r, null, utc), reminderFireTime(r, null, auckland))
        // a floating (no offset) time means wall-clock time on the phone
        val floating = absolute("r", "t", "2026-07-08T09:00:00")
        assertEquals(millis("2026-07-08T09:00:00", auckland), reminderFireTime(floating, null, auckland))
    }

    // ---- alert ids

    @Test
    fun alertIdsRoundTrip() {
        val reminder = ReminderAlert.Reminder("r1", "t1", 1234L)
        val snooze = ReminderAlert.Snooze("t1", 5678L)
        assertEquals(reminder, ReminderAlert.parse(reminder.alertId))
        assertEquals(snooze, ReminderAlert.parse(snooze.alertId))
        assertNull(ReminderAlert.parse("ui-demo"))
        assertNull(ReminderAlert.parse("r|only|three"))
        assertNull(ReminderAlert.parse("s|t1|notanumber"))
    }

    @Test
    fun alertIdsCarryTheTasksDueDateAndOlderIdsStillParse() {
        val reminder = ReminderAlert.Reminder("r1", "t1", 1234L, due = "2026-07-08T17:00:00")
        val noDue = ReminderAlert.Reminder("r1", "t1", 1234L, due = "")
        val snooze = ReminderAlert.Snooze("t1", 5678L, due = "2026-07-08")
        listOf(reminder, noDue, snooze).forEach { assertEquals(it, ReminderAlert.parse(it.alertId)) }
        assertEquals("r|r1|t1|1234|2026-07-08T17:00:00", reminder.alertId)
        // ids from before the due date was kept: unknown, not "no date"
        assertNull(ReminderAlert.parse("r|r1|t1|1234")!!.due)
        assertNull(ReminderAlert.parse("s|t1|5678")!!.due)
        // the fired key leaves the date out
        assertEquals("r|r1|t1|1234", reminder.firedKey)
        assertEquals(ReminderAlert.Reminder("r1", "t1", 1234L).firedKey, reminder.firedKey)
    }

    @Test
    fun plannedAlertsRecordTheTasksDueDate() {
        val tasks = listOf(task("a", "2026-07-08T17:00:00"), task("b", null)).associateBy { it.id }
        val planned = planReminderAlerts(
            listOf(relative("r1", "a", 60), absolute("r2", "b", "2026-07-08T15:00:00")),
            tasks, now, alreadyFired = emptySet(), zone = utc,
        )
        assertEquals(listOf("2026-07-08T17:00:00", ""), planned.map { it.alert.due })
    }

    @Test
    fun aFiredReminderDoesNotFireAgainWhenOnlyTheTasksDateChanged() {
        // an absolute reminder fired, then the task was moved: same reminder, same time
        val fired = ReminderAlert.Reminder("r1", "a", millis("2026-07-08T11:00:00"), due = "2026-07-08").alertId
        val moved = mapOf("a" to task("a", "2026-07-10"))
        val planned = planReminderAlerts(listOf(absolute("r1", "a", "2026-07-08T11:00:00")), moved, now, setOf(fired), utc)
        assertEquals(emptyList(), planned)
    }

    // ---- an occurrence moving on (completed or rescheduled elsewhere)

    @Test
    fun aRepeatingTaskCompletedElsewhereHasPassedItsOccurrence() {
        // the reminder fired for today's 5pm; Todoist now has it at tomorrow's
        val next = task("a", "2026-07-09T17:00:00").let { it.copy(due = it.due!!.copy(isRecurring = true)) }
        assertTrue(occurrencePassed("2026-07-08T17:00:00", next, utc))
        assertTrue(occurrencePassed("2026-07-08", task("a", "2026-07-09"), utc))
    }

    @Test
    fun theSameDateHasNotPassed() {
        assertFalse(occurrencePassed("2026-07-08T17:00:00", task("a", "2026-07-08T17:00:00"), utc))
        assertFalse(occurrencePassed("2026-07-08", task("a", "2026-07-08"), utc))
        assertFalse(occurrencePassed("", task("a", null), utc))
        // the same moment written differently
        assertFalse(occurrencePassed("2026-07-08T17:00", task("a", "2026-07-08T17:00:00"), utc))
    }

    @Test
    fun aNewTimeOrADateAddedOrRemovedHasPassed() {
        assertTrue(occurrencePassed("2026-07-08T17:00:00", task("a", "2026-07-08T18:00:00"), utc))
        assertTrue(occurrencePassed("", task("a", "2026-07-08"), utc))
        assertTrue(occurrencePassed("2026-07-08", task("a", null), utc))
    }

    @Test
    fun anUnknownFiredDateNeverPasses() {
        assertFalse(occurrencePassed(null, task("a", "2026-07-09"), utc))
    }

    @Test
    fun pinsSavedBeforeFiredDueExistStillLoad() {
        val old = """[{"taskId":"a","task":{"id":"a","content":"Old"},"firedAtMillis":5}]"""
        val pins = Json { ignoreUnknownKeys = true }.decodeFromString<List<Pin>>(old)
        assertNull(pins.single().firedDue)
    }

    // ---- planning

    @Test
    fun plansFutureAndRecentlyLateReminders() {
        val tasks = listOf(task("a", "2026-07-08T17:00:00"), task("b", null)).associateBy { it.id }
        val reminders = listOf(
            relative("future", "a", 60), // 16:00, ahead
            absolute("late", "b", "2026-07-08T10:00:00"), // 2h ago, inside the 3h window
            absolute("stale", "b", "2026-07-08T08:00:00"), // 4h ago, too old
        )
        val planned = planReminderAlerts(reminders, tasks, now, alreadyFired = emptySet(), zone = utc)
        assertEquals(listOf("future", "late"), planned.map { it.alert.reminderId })
        assertEquals(millis("2026-07-08T16:00:00"), planned[0].alert.fireAtMillis)
        assertEquals("a", planned[0].task.id)
    }

    @Test
    fun skipsRemindersAlreadyFiredHereUnknownTasksAndCompletedTasks() {
        val tasks = listOf(task("a", "2026-07-08T17:00:00"), task("done", "2026-07-08T17:00:00", checked = true))
            .associateBy { it.id }
        val fired = ReminderAlert.Reminder("r1", "a", millis("2026-07-08T16:00:00")).alertId
        val planned = planReminderAlerts(
            listOf(relative("r1", "a", 60), relative("r2", "missing", 60), relative("r3", "done", 60)),
            tasks, now, alreadyFired = setOf(fired), zone = utc,
        )
        assertEquals(emptyList(), planned)
    }

    @Test
    fun aRecurringTasksNextOccurrenceIsANewAlert() {
        val fired = ReminderAlert.Reminder("r1", "a", millis("2026-07-08T16:00:00")).alertId
        // the task moved on to tomorrow: same reminder, new fire time, so it plans again
        val tomorrow = mapOf("a" to task("a", "2026-07-09T17:00:00"))
        val planned = planReminderAlerts(listOf(relative("r1", "a", 60)), tomorrow, now, setOf(fired), utc)
        assertEquals(listOf(millis("2026-07-09T16:00:00")), planned.map { it.alert.fireAtMillis })
    }

    // ---- reconciling

    @Test
    fun reconcileSchedulesNewAndCancelsOnlyStaleFutureReminders() {
        val keep = ReminderAlert.Reminder("keep", "a", now + 1.hours.inWholeMilliseconds)
        val add = ReminderAlert.Reminder("add", "a", now + 2.hours.inWholeMilliseconds)
        val gone = ReminderAlert.Reminder("gone", "a", now + 3.hours.inWholeMilliseconds)
        val firedWaiting = ReminderAlert.Reminder("fired", "a", now - 1.minutes.inWholeMilliseconds)
        val snooze = ReminderAlert.Snooze("a", now + 10.minutes.inWholeMilliseconds)
        val t = task("a", null)

        val changes = reconcileAlerts(
            planned = listOf(PlannedAlert(keep, t), PlannedAlert(add, t)),
            scheduledIds = setOf(keep.alertId, gone.alertId, firedWaiting.alertId, snooze.alertId, "someone-else"),
            nowMillis = now,
        )
        assertEquals(listOf(add.alertId), changes.toSchedule.map { it.alert.alertId })
        assertEquals(listOf(gone.alertId), changes.toCancel)
    }

    @Test
    fun firedAlertsAreOursWhoseTimeHasCome() {
        val due = ReminderAlert.Reminder("r", "a", now)
        val snoozeDue = ReminderAlert.Snooze("b", now - 1)
        val later = ReminderAlert.Reminder("r2", "a", now + 1)
        val fired = firedAlerts(setOf(due.alertId, snoozeDue.alertId, later.alertId, "other"), now)
        assertEquals(setOf<ReminderAlert>(due, snoozeDue), fired.toSet())
    }

    // ---- Todoist's automatic reminder (not saved per task by current apps)

    @Test
    fun timedTasksWithNoSavedReminderGetTheAutomaticOne() {
        val saved = relative("r1", "a", 30)
        val tasks = listOf(
            task("a", "2026-07-08T15:00:00"), // has a saved reminder: only that one
            task("b", "2026-07-08T16:00:00Z"), // timed, none saved: automatic
            task("c", "2026-07-08"), // all day: none
            task("d", "2026-07-08T17:00:00", checked = true),
        )
        val all = withAutoReminders(listOf(saved), tasks, autoMinutes = 10, myUserId = "me")
        assertEquals(listOf("r1", "auto-b"), all.map { it.id })
        val auto = all.last()
        assertEquals("b", auto.taskId)
        assertEquals("relative", auto.type)
        assertEquals(10, auto.minuteOffset)
        // it fires like any relative reminder: 16:00Z minus 10 minutes
        assertEquals(millis("2026-07-08T15:50:00"), reminderFireTime(auto, tasks[1], utc))
    }

    @Test
    fun noAutomaticReminderWhenOffOrAssignedToSomeoneElse() {
        val mine = task("a", "2026-07-08T15:00:00")
        val theirs = task("b", "2026-07-08T15:00:00").copy(assigneeId = "someone")
        assertEquals(emptyList(), withAutoReminders(emptyList(), listOf(mine), autoMinutes = null, myUserId = "me"))
        assertEquals(emptyList(), withAutoReminders(emptyList(), listOf(mine), autoMinutes = -1, myUserId = "me"))
        assertEquals(listOf("auto-a"), withAutoReminders(emptyList(), listOf(mine, theirs), 0, myUserId = "me").map { it.id })
    }

    @Test
    fun aDeletedSavedReminderLeavesTheAutomaticOne() {
        val deleted = relative("r1", "a", 30).copy(isDeleted = true)
        val all = withAutoReminders(listOf(deleted), listOf(task("a", "2026-07-08T15:00:00")), 0, myUserId = "me")
        assertEquals(listOf("r1", "auto-a"), all.map { it.id })
    }

    @Test
    fun automaticReminderIdsRoundTripThroughTheSchedule() {
        val all = withAutoReminders(emptyList(), listOf(task("b", "2026-07-08T12:30:00")), 0, myUserId = null)
        val planned = planReminderAlerts(all, mapOf("b" to task("b", "2026-07-08T12:30:00")), now, emptySet(), utc)
        val id = planned.single().alert.alertId
        assertEquals(ReminderAlert.Reminder("auto-b", "b", millis("2026-07-08T12:30:00"), "2026-07-08T12:30:00"), ReminderAlert.parse(id))
    }

    // ---- delivering due reminders (ring + asterisk)

    @Test
    fun firedRemindersPinUnlessTheTaskMovedOnAfterItFired() {
        val stillDue = ReminderAlert.Reminder("r1", "a", now - 5.minutes.inWholeMilliseconds, due = "2026-07-08")
        val doneElsewhere = ReminderAlert.Reminder("r2", "b", now - 5.minutes.inWholeMilliseconds, due = "2026-07-08")
        val unknown = ReminderAlert.Snooze("c", now - 1)
        val known = mapOf(
            "a" to task("a", "2026-07-08"),
            // a repeating task completed elsewhere: Todoist moved it to its next date
            "b" to task("b", "2026-07-09"),
        )
        val pins = pinsForFired(
            listOf(stillDue, doneElsewhere, unknown),
            known,
            knownFetchedAt = now,
            snapshots = mapOf("c" to task("c", null, content = "Snoozed one")),
            zone = utc,
        )
        assertEquals(listOf("a", "c"), pins.map { it.taskId })
        assertEquals("Snoozed one", pins[1].task.content)
        assertEquals("2026-07-08", pins[0].firedDue)
    }

    @Test
    fun aFetchFromBeforeTheReminderFiredDoesNotSkipIt() {
        val alert = ReminderAlert.Reminder("r", "b", now, due = "2026-07-08")
        val pins = pinsForFired(
            listOf(alert),
            mapOf("b" to task("b", "2026-07-09")),
            knownFetchedAt = now - 1,
            snapshots = emptyMap(),
            zone = utc,
        )
        assertEquals(listOf("b"), pins.map { it.taskId })
    }

    @Test
    fun ringsOnlyForAFreshReminderOnATaskNotPinnedYet() {
        val fresh = Pin("a", task("a", null), firedAtMillis = now - 10.minutes.inWholeMilliseconds)
        val stale = Pin("b", task("b", null), firedAtMillis = now - 4.hours.inWholeMilliseconds)
        assertTrue(shouldRing(listOf(fresh), alreadyPinned = emptySet(), nowMillis = now))
        assertFalse(shouldRing(listOf(fresh), alreadyPinned = setOf("a"), nowMillis = now))
        assertFalse(shouldRing(listOf(stale), alreadyPinned = emptySet(), nowMillis = now))
        assertFalse(shouldRing(emptyList(), alreadyPinned = emptySet(), nowMillis = now))
    }

    @Test
    fun theNotificationNamesTheTaskInPlainText() {
        val one = Pin("a", task("a", null, content = "* Call [Sam](https://x.y)"), firedAtMillis = now)
        val two = Pin("b", task("b", null, content = "Water plants"), firedAtMillis = now)
        assertEquals("Call Sam\u2197" to "Reminder", reminderNotificationText(listOf(one)))
        assertEquals("Water plants" to "and 1 more reminder(s)", reminderNotificationText(listOf(two, one)))
    }

    @Test
    fun whileOpenTheNextCheckLandsOnTheNextFireTimeOrWithinAMinute() {
        val soon = ReminderAlert.Reminder("r", "a", now + 20_000).alertId
        val past = ReminderAlert.Reminder("p", "a", now - 20_000).alertId
        val later = ReminderAlert.Snooze("b", now + 10.minutes.inWholeMilliseconds).alertId
        assertEquals(20_000L, nextCheckDelayMillis(setOf(soon, past, later), now))
        assertEquals(60_000L, nextCheckDelayMillis(setOf(later), now))
        assertEquals(60_000L, nextCheckDelayMillis(emptySet(), now))
        assertEquals(1_000L, nextCheckDelayMillis(setOf(ReminderAlert.Snooze("c", now + 10).alertId), now))
    }

    @Test
    fun reminderChecksDefaultToEveryFifteenMinutes() {
        assertEquals(ReminderCheckInterval.FifteenMinutes, ReminderCheckInterval.fromStorage(null))
        assertEquals(ReminderCheckInterval.OneHour, ReminderCheckInterval.fromStorage(60))
        assertEquals(listOf(15, 30, 60), ReminderCheckInterval.entries.map { it.minutes })
        assertEquals(ReminderCheckInterval.FifteenMinutes, ReminderCheckInterval.OneHour.next(ReminderCheckInterval.entries))
    }

    // ---- pins and the REMINDERS section

    @Test
    fun onePinPerTaskOrderedByWhenItFired() {
        val a1 = Pin("a", task("a", null), firedAtMillis = 30)
        val b = Pin("b", task("b", null), firedAtMillis = 10)
        val a2 = Pin("a", task("a", null), firedAtMillis = 5)
        assertEquals(listOf(b, a1), addPins(listOf(a1), listOf(b, a2)))
    }

    @Test
    fun reminderSectionShowsDueTimesFromTheFreshestTask() {
        val pins = listOf(
            Pin("a", task("a", "2026-07-08T17:00:00", content = "Old name"), firedAtMillis = 1),
            Pin("b", task("b", "2026-07-09T09:30:00"), firedAtMillis = 2),
            Pin("c", task("c", null), firedAtMillis = 3),
        )
        val latest = mapOf("a" to task("a", "2026-07-08T18:00:00", content = "New name"))
        val section = buildReminderSection(pins, latest, today, utc)!!
        assertEquals(REMINDERS_HEADER, section.header)
        assertEquals(listOf("New name", "Task b", "Task c"), section.rows.map { it.content })
        assertEquals(listOf("6:00pm", "Tomorrow, 9:30am", null), section.rows.map { it.timeLabel })
        assertNull(buildReminderSection(emptyList(), latest, today, utc))
    }

    @Test
    fun pinnedDueLabels() {
        assertNull(pinnedDueLabel(TodoistDue(date = "2026-07-08"), today, utc))
        assertEquals("Fri, Jul 10", pinnedDueLabel(TodoistDue(date = "2026-07-10"), today, utc))
        assertEquals("Mon, Jul 6, 8:00am", pinnedDueLabel(TodoistDue(date = "2026-07-06T08:00:00"), today, utc))
    }

    @Test
    fun pinsSurviveSerialization() {
        val json = Json { ignoreUnknownKeys = true }
        val pins = listOf(Pin("a", task("a", "2026-07-08T17:00:00"), 42))
        assertEquals(pins, json.decodeFromString<List<Pin>>(json.encodeToString(pins)))
    }

    // ---- snooze and settings

    @Test
    fun snoozeTimes() {
        assertEquals(now + 15.minutes.inWholeMilliseconds, snoozeUntil(SnoozeOption.FifteenMinutes, now, utc))
        assertEquals(now + 1.hours.inWholeMilliseconds, snoozeUntil(SnoozeOption.OneHour, now, utc))
        assertEquals(millis("2026-07-09T09:00:00"), snoozeUntil(SnoozeOption.TomorrowMorning, now, utc))
        // just after midnight, "tomorrow morning" is still the next calendar day
        val earlyMorning = millis("2026-07-08T00:30:00")
        assertEquals(millis("2026-07-09T09:00:00"), snoozeUntil(SnoozeOption.TomorrowMorning, earlyMorning, utc))
    }

    @Test
    fun snoozeModesAndDefaults() {
        assertEquals(SnoozeMode.Ask, SnoozeMode.fromStorage(null))
        assertEquals(SnoozeMode.OneHour, SnoozeMode.fromStorage("60"))
        assertNull(SnoozeMode.Ask.fixedOption())
        assertEquals(SnoozeOption.FifteenMinutes, SnoozeMode.FifteenMinutes.fixedOption())
        assertEquals(SyncInterval.OneHour, SyncInterval.fromStorage(null))
        assertEquals(SyncInterval.SixHours, SyncInterval.fromStorage(360))
    }

    @Test
    fun settingsCycleThroughTheirOptions() {
        assertEquals(SnoozeMode.FifteenMinutes, SnoozeMode.Ask.next(SnoozeMode.entries))
        assertEquals(SnoozeMode.Ask, SnoozeMode.OneHour.next(SnoozeMode.entries))
        assertEquals(SyncInterval.FifteenMinutes, SyncInterval.SixHours.next(SyncInterval.entries))
        assertTrue(SyncInterval.entries.map { it.minutes } == listOf(15, 30, 60, 360))
    }

    @Test
    fun decodesReminderPages() {
        val json = Json { ignoreUnknownKeys = true }
        val payload = """
            { "results": [
                { "id": "r1", "item_id": "t1", "notify_uid": "u", "type": "relative",
                  "minute_offset": 30, "due": null, "is_deleted": false, "is_urgent": false },
                { "id": "r2", "item_id": "t2", "type": "absolute", "minute_offset": null,
                  "due": { "date": "2026-07-08T15:30:00Z", "timezone": "Europe/London",
                           "string": "Jul 8 4:30 PM", "lang": "en", "is_recurring": false } }
              ], "next_cursor": null }
        """.trimIndent()
        val page = json.decodeFromString<ReminderPage>(payload)
        assertEquals(listOf("r1", "r2"), page.results.map { it.id })
        assertEquals("t1", page.results[0].taskId)
        assertEquals(30, page.results[0].minuteOffset)
        assertEquals("2026-07-08T15:30:00Z", page.results[1].due?.date)
    }
}
