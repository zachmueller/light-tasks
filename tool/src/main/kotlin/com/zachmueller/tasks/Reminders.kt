package com.zachmueller.tasks

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/*
 * Pure, Android-free reminder logic (unit-tested in RemindersTest). The Android side
 * (scheduling with LightNotifications, DataStore) lives in ReminderSync / ReminderStore.
 */

/** Reminders whose time passed less than this long ago still fire when first seen. */
val LATE_REMINDER_WINDOW: Duration = 3.hours

/**
 * An alert scheduled with LightNotifications. The alert id encodes everything needed when it
 * fires (which task, when it was due to fire, and the task's due date then), so nothing else has
 * to be looked up — the id survives process death and reboots inside the SDK's own alert store.
 */
sealed class ReminderAlert {
    abstract val taskId: String
    abstract val fireAtMillis: Long
    abstract val alertId: String

    /**
     * The task's due date (Todoist's `due.date`) when the alert was set, "" if it had none, or null
     * if unknown (ids from before this was kept). Todoist moving it on means this occurrence is
     * done: a repeating task completed, or any task rescheduled, elsewhere (see [occurrencePassed]).
     */
    abstract val due: String?

    /** The id without [due]: one reminder firing at one time, whatever the task's date. */
    abstract val firedKey: String

    /** A Todoist reminder. A new fire time (e.g. a recurring task's next date) is a new id. */
    data class Reminder(
        val reminderId: String,
        override val taskId: String,
        override val fireAtMillis: Long,
        override val due: String? = null,
    ) : ReminderAlert() {
        override val firedKey get() = "$REMINDER_PREFIX|$reminderId|$taskId|$fireAtMillis"
        override val alertId get() = due?.let { "$firedKey|$it" } ?: firedKey
    }

    /** A snooze set on this phone. */
    data class Snooze(override val taskId: String, override val fireAtMillis: Long, override val due: String? = null) :
        ReminderAlert() {
        override val firedKey get() = "$SNOOZE_PREFIX|$taskId|$fireAtMillis"
        override val alertId get() = due?.let { "$firedKey|$it" } ?: firedKey
    }

    companion object {
        private const val REMINDER_PREFIX = "r"
        private const val SNOOZE_PREFIX = "s"

        /** Null for ids this tool didn't create. Ids without the due date (older ones) still parse. */
        fun parse(alertId: String): ReminderAlert? {
            val parts = alertId.split('|')
            return when {
                parts[0] == REMINDER_PREFIX && parts.size in 4..5 ->
                    parts[3].toLongOrNull()?.let { Reminder(parts[1], parts[2], it, parts.getOrNull(4)) }
                parts[0] == SNOOZE_PREFIX && parts.size in 3..4 ->
                    parts[2].toLongOrNull()?.let { Snooze(parts[1], it, parts.getOrNull(3)) }
                else -> null
            }
        }
    }
}

/** What an alert records as [ReminderAlert.due] for [task]. */
fun alertDue(task: TodoistTask): String = task.due?.date.orEmpty()

/**
 * Whether the occurrence an alert was set for ([firedDue], see [ReminderAlert.due]) is over: Todoist
 * now has [latest] due at another date or time. That's a repeating task completed elsewhere (it
 * moves on to its next date instead of closing), or a task rescheduled elsewhere, which here drops
 * a pin as Reschedule does. False when [firedDue] is unknown.
 */
fun occurrencePassed(firedDue: String?, latest: TodoistTask, zone: ZoneId): Boolean {
    if (firedDue == null) return false
    val now = alertDue(latest)
    if (now == firedDue) return false
    // the same moment written differently (e.g. with and without seconds) is the same occurrence
    val before = firedDue.takeIf { it.isNotEmpty() }?.let { parseDueDate(it, zone) }
    val after = now.takeIf { it.isNotEmpty() }?.let { parseDueDate(it, zone) }
    return before == null || after == null || before != after
}

/**
 * When [reminder] fires, in epoch millis, or null if it never fires on this phone
 * (deleted, location-based, relative to a task with no due time, or unparseable).
 */
fun reminderFireTime(reminder: TodoistReminder, task: TodoistTask?, zone: ZoneId): Long? {
    if (reminder.isDeleted) return null
    return when (reminder.type) {
        "absolute" -> reminder.due?.let { dueInstant(it.date, zone) }
        "relative" -> {
            val offset = reminder.minuteOffset ?: return null
            val taskDue = task?.due?.date ?: return null
            // relative reminders need a due *time*; all-day tasks have none
            if (!taskDue.contains('T')) return null
            dueInstant(taskDue, zone)?.minus(offset.minutes.inWholeMilliseconds)
        }
        else -> null
    }
}

private fun dueInstant(raw: String, zone: ZoneId): Long? {
    val (date, time) = parseDueDate(raw, zone) ?: return null
    return date.atTime(time ?: return null).atZone(zone).toInstant().toEpochMilli()
}

/** An alert that should be scheduled, with the task it's about (for its title and the pin). */
data class PlannedAlert(val alert: ReminderAlert.Reminder, val task: TodoistTask)

/**
 * The reminder alerts that should exist right now.
 *
 * - Reminders for tasks we don't know about, or that are completed, are skipped.
 * - Fire times more than [lateWindow] in the past are skipped (too stale to buzz about).
 * - Anything already fired on this phone ([alreadyFired], alert ids) is skipped, so a late
 *   reminder buzzes once, not on every sync. Fired ids are matched on [ReminderAlert.firedKey].
 */
fun planReminderAlerts(
    reminders: List<TodoistReminder>,
    tasksById: Map<String, TodoistTask>,
    nowMillis: Long,
    alreadyFired: Set<String>,
    zone: ZoneId,
    lateWindow: Duration = LATE_REMINDER_WINDOW,
): List<PlannedAlert> {
    // by time, not due date: a reminder that fired doesn't fire again for the task being moved
    val firedKeys = alreadyFired.map { id -> ReminderAlert.parse(id)?.firedKey ?: id }.toSet()
    return reminders.mapNotNull { reminder ->
        val task = tasksById[reminder.taskId]?.takeUnless { it.checked } ?: return@mapNotNull null
        val fireAt = reminderFireTime(reminder, task, zone) ?: return@mapNotNull null
        if (fireAt < nowMillis - lateWindow.inWholeMilliseconds) return@mapNotNull null
        val alert = ReminderAlert.Reminder(reminder.id, task.id, fireAt, alertDue(task))
        if (alert.firedKey in firedKeys) return@mapNotNull null
        PlannedAlert(alert, task)
    }
}

data class AlertChanges(val toSchedule: List<PlannedAlert>, val toCancel: List<String>)

/**
 * What to change so the scheduled reminder alerts match [planned].
 *
 * Only *future* reminder alerts are ever cancelled. One whose time has passed has fired and is
 * waiting for the home screen to pin it; snoozes are the user's and are left alone.
 */
fun reconcileAlerts(planned: List<PlannedAlert>, scheduledIds: Set<String>, nowMillis: Long): AlertChanges {
    val plannedIds = planned.map { it.alert.alertId }.toSet()
    val toCancel = scheduledIds.filter { id ->
        val alert = ReminderAlert.parse(id) as? ReminderAlert.Reminder ?: return@filter false
        id !in plannedIds && alert.fireAtMillis > nowMillis
    }
    val toSchedule = planned.filter { it.alert.alertId !in scheduledIds }
    return AlertChanges(toSchedule, toCancel)
}

/** Scheduled alerts of ours whose time has come: they've fired and need pinning. */
fun firedAlerts(scheduledIds: Set<String>, nowMillis: Long): List<ReminderAlert> =
    scheduledIds.mapNotNull(ReminderAlert::parse).filter { it.fireAtMillis <= nowMillis }

/**
 * A task pinned to the top of the list by a reminder (or snooze) that fired. [firedDue] is the
 * alert's [ReminderAlert.due]: once Todoist moves the task on from it, the pin goes
 * ([occurrencePassed]). [task] is kept fresh for display; [firedDue] never changes.
 */
@Serializable
data class Pin(val taskId: String, val task: TodoistTask, val firedAtMillis: Long, val firedDue: String? = null)

/** Adds [new] to [pins], one pin per task (the earliest firing wins its place). */
fun addPins(pins: List<Pin>, new: List<Pin>): List<Pin> {
    val existing = pins.map { it.taskId }.toSet()
    val added = new.filter { it.taskId !in existing }.distinctBy { it.taskId }
    return (pins + added).sortedBy { it.firedAtMillis }
}

const val REMINDERS_HEADER = "Reminders"

/**
 * The pinned REMINDERS section, or null if nothing is pinned. Rows show the task's *due* time,
 * not the reminder time, using the freshest copy of the task available.
 */
fun buildReminderSection(
    pins: List<Pin>,
    latestTasksById: Map<String, TodoistTask>,
    today: LocalDate,
    zone: ZoneId,
): UpcomingSection? {
    if (pins.isEmpty()) return null
    val rows = pins.map { pin ->
        val task = latestTasksById[pin.taskId] ?: pin.task
        UpcomingRow(
            content = taskTitle(task.content),
            timeLabel = task.due?.let { pinnedDueLabel(it, today, zone) },
            isRecurring = task.due?.isRecurring == true,
            task = task,
        )
    }
    return UpcomingSection(header = REMINDERS_HEADER, rows = rows)
}

/** "5:00pm" for today; "Tomorrow, 5:00pm", "Fri, Jul 10" etc. otherwise; null for all-day today. */
internal fun pinnedDueLabel(due: TodoistDue, today: LocalDate, zone: ZoneId): String? {
    val (date, time) = parseDueDate(due.date, zone) ?: return null
    if (date == today) return time?.let(::formatRowTime)
    val day = formatDayHeader(date, today)
    return time?.let { "$day, ${formatRowTime(it)}" } ?: day
}

/** How long SNOOZE lasts: asked each time, or a fixed length (a setting). */
enum class SnoozeMode(val storageValue: String, val label: String) {
    Ask("ask", "Ask each time"),
    FifteenMinutes("15", "15 minutes"),
    OneHour("60", "1 hour");

    companion object {
        val DEFAULT = Ask
        fun fromStorage(value: String?) = entries.firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}

/** The choices offered when [SnoozeMode.Ask] is set. */
enum class SnoozeOption(val label: String) {
    FifteenMinutes("15 minutes"),
    OneHour("1 hour"),
    TomorrowMorning("Tomorrow 9:00 AM"),
}

val TOMORROW_MORNING: LocalTime = LocalTime.of(9, 0)

fun snoozeUntil(option: SnoozeOption, nowMillis: Long, zone: ZoneId): Long = when (option) {
    SnoozeOption.FifteenMinutes -> nowMillis + 15.minutes.inWholeMilliseconds
    SnoozeOption.OneHour -> nowMillis + 1.hours.inWholeMilliseconds
    SnoozeOption.TomorrowMorning -> Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        .plusDays(1).atTime(TOMORROW_MORNING).atZone(zone).toInstant().toEpochMilli()
}

/** The fixed option for a non-asking [SnoozeMode], or null when the user should choose. */
fun SnoozeMode.fixedOption(): SnoozeOption? = when (this) {
    SnoozeMode.Ask -> null
    SnoozeMode.FifteenMinutes -> SnoozeOption.FifteenMinutes
    SnoozeMode.OneHour -> SnoozeOption.OneHour
}

/** How often the background job syncs (a setting). */
enum class SyncInterval(val minutes: Int, val label: String) {
    FifteenMinutes(15, "15 minutes"),
    ThirtyMinutes(30, "30 minutes"),
    OneHour(60, "1 hour"),
    SixHours(360, "6 hours");

    val duration: Duration get() = minutes.minutes

    companion object {
        val DEFAULT = OneHour
        fun fromStorage(minutes: Int?) = entries.firstOrNull { it.minutes == minutes } ?: DEFAULT
    }
}

/** The next value in a settings cycle (tapping a setting steps through its options). */
fun <T : Enum<T>> T.next(values: List<T>): T = values[(values.indexOf(this) + 1) % values.size]
