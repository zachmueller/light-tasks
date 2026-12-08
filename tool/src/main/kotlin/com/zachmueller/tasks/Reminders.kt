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
 * (DataStore, the background jobs, ringing) lives in ReminderSync / ReminderStore / ReminderDelivery.
 */

/** Reminders whose time passed less than this long ago still fire when first seen. */
val LATE_REMINDER_WINDOW: Duration = 3.hours

/**
 * A reminder (or snooze) on Tasks' own schedule ([ReminderStore.scheduledIds]). Its id encodes
 * everything needed when it comes due (which task, when it fires, and the task's due date then),
 * so nothing else has to be looked up. Older builds scheduled the same ids as SDK alerts.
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

/** Reminder ids [withAutoReminders] makes up start with this (Todoist's own ids never do). */
const val AUTO_REMINDER_ID_PREFIX = "auto-"

/**
 * [reminders] plus the account's automatic reminder ([autoMinutes] before the due time; null =
 * off) for every open timed task in [tasks] with no saved reminder. Current Todoist apps don't
 * save the automatic reminder per task, though Todoist itself still sends it. Tasks with a saved
 * reminder (older ones, or ones set by hand) use only those, as in Todoist. Tasks assigned to
 * someone else ([myUserId]) get none: Todoist reminds their assignee.
 */
fun withAutoReminders(
    reminders: List<TodoistReminder>,
    tasks: Collection<TodoistTask>,
    autoMinutes: Int?,
    myUserId: String?,
): List<TodoistReminder> {
    if (autoMinutes == null || autoMinutes < 0) return reminders
    val withSaved = reminders.filterNot { it.isDeleted }.map { it.taskId }.toSet()
    val auto = tasks
        .filter { !it.checked && it.id !in withSaved && it.due?.date?.contains('T') == true }
        .filterNot { isAssignedToOthers(it, myUserId) }
        .distinctBy { it.id }
        .map { TodoistReminder(id = AUTO_REMINDER_ID_PREFIX + it.id, taskId = it.id, type = "relative", minuteOffset = autoMinutes) }
    return reminders + auto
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
 * Only *future* reminder alerts are ever cancelled. One whose time has passed is due and waiting
 * for the next check to ring and pin it; snoozes are the user's and are left alone.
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
 * The pins for [fired] alerts. [known] is the latest task list, fetched at [knownFetchedAt] (0 if
 * unknown); [snapshots] are the copies kept when the alerts were scheduled.
 *
 * An alert whose task was fetched *after* it fired, already moved on to another date, pins
 * nothing: it was done elsewhere in the meantime.
 */
fun pinsForFired(
    fired: List<ReminderAlert>,
    known: Map<String, TodoistTask>,
    knownFetchedAt: Long,
    snapshots: Map<String, TodoistTask>,
    zone: ZoneId,
): List<Pin> = fired.mapNotNull { alert ->
    val fetched = known[alert.taskId]
    if (fetched != null && knownFetchedAt >= alert.fireAtMillis && occurrencePassed(alert.due, fetched, zone)) {
        return@mapNotNull null
    }
    val task = fetched ?: snapshots[alert.taskId] ?: TodoistTask(id = alert.taskId, content = "Task")
    Pin(taskId = alert.taskId, task = task, firedAtMillis = alert.fireAtMillis, firedDue = alert.due)
}

/**
 * Whether delivering [newPins] rings: one of them pins a task that wasn't pinned yet, for a
 * reminder less than [lateWindow] old. Older ones (e.g. the phone was off) pin silently.
 */
fun shouldRing(
    newPins: List<Pin>,
    alreadyPinned: Set<String>,
    nowMillis: Long,
    lateWindow: Duration = LATE_REMINDER_WINDOW,
): Boolean = newPins.any { it.taskId !in alreadyPinned && nowMillis - it.firedAtMillis < lateWindow.inWholeMilliseconds }

/**
 * The ringing notification's title and text for [rung] (the tasks that newly pinned).
 * LightOS shows Tasks with an asterisk while it's up; the words may not show anywhere.
 */
fun reminderNotificationText(rung: List<Pin>): Pair<String, String> {
    val first = rung.firstOrNull() ?: return "Reminder" to "Reminder"
    val title = plainText(taskTitle(first.task.content))
    return if (rung.size == 1) title to "Reminder" else title to "and ${rung.size - 1} more reminder(s)"
}

/** While Tasks is open, it checks for due reminders at least this often. */
val ON_SCREEN_CHECK_EVERY: Duration = 1.minutes

/**
 * How long Tasks, while open, waits before its next check: until the next scheduled fire time,
 * but at most [ON_SCREEN_CHECK_EVERY] (a sync may add an earlier one) and at least a second.
 */
fun nextCheckDelayMillis(scheduledIds: Set<String>, nowMillis: Long): Long {
    val cap = ON_SCREEN_CHECK_EVERY.inWholeMilliseconds
    val next = scheduledIds.mapNotNull { ReminderAlert.parse(it)?.fireAtMillis }.filter { it > nowMillis }.minOrNull()
    return ((next ?: (nowMillis + cap)) - nowMillis).coerceIn(1_000L, cap)
}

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

/** How often the background job fetches from Todoist (a setting). */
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

/**
 * How often the background job fetches tasks and reminders and rings what has come due, so how
 * late one can ring while Tasks is closed (a setting). Background jobs can't run more often than
 * every 15 minutes. While Tasks is open it checks every minute instead.
 */
enum class ReminderCheckInterval(val minutes: Int, val label: String) {
    FifteenMinutes(15, "15 minutes"),
    ThirtyMinutes(30, "30 minutes"),
    OneHour(60, "1 hour");

    val duration: Duration get() = minutes.minutes

    companion object {
        val DEFAULT = FifteenMinutes
        fun fromStorage(minutes: Int?) = entries.firstOrNull { it.minutes == minutes } ?: DEFAULT
    }
}

/** The next value in a settings cycle (tapping a setting steps through its options). */
fun <T : Enum<T>> T.next(values: List<T>): T = values[(values.indexOf(this) + 1) % values.size]
