package com.zachmueller.tasks

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure, Android-free logic that turns a flat list of [TodoistTask] into the
 * grouped, ordered sections shown in the Upcoming view. Kept free of Compose /
 * Android imports so it can be unit-tested with fixed dates (see
 * `TodoistUpcomingTest`).
 *
 * Behavior mirrors Todoist's Upcoming view (barebones):
 *  - Tasks with no due date are excluded.
 *  - An "Overdue" section (due date before [today]) comes first, if non-empty.
 *  - Then one section per upcoming day, in chronological order.
 *  - Within a day, all-day tasks sort before timed tasks; timed tasks sort by
 *    time; ties break on content.
 */

/** A single task row for display. [timeLabel] is null for all-day tasks. */
data class UpcomingRow(
    val content: String,
    val timeLabel: String?,
    val isRecurring: Boolean,
    /** The task behind the row, for opening its detail screen. */
    val task: TodoistTask,
    /** Completed on this phone, not yet synced: shown struck through, with UNDO on its detail. */
    val completionPending: Boolean = false,
    /** Set for NOT SYNCED rows: a queued add, opened on its own screen (there's no task yet). */
    val pendingAdd: PendingAction.Add? = null,
)

/** A dated group of rows with a rendered [header] ("Overdue", "Today", …). */
data class UpcomingSection(
    val header: String,
    val rows: List<UpcomingRow>,
)

private val TIME_FORMAT = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val ROW_TIME_FORMAT = DateTimeFormatter.ofPattern("h:mma", Locale.US)
private val DAY_HEADER_FORMAT = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)

private data class Entry(
    val date: LocalDate,
    val time: LocalTime?,
    val content: String,
    val isRecurring: Boolean,
    val task: TodoistTask,
)

fun buildUpcomingSections(
    tasks: List<TodoistTask>,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
): List<UpcomingSection> {
    val entries = tasks.mapNotNull { task ->
        val parsed = task.due?.let { parseDueDate(it.date, zone) } ?: return@mapNotNull null
        Entry(
            date = parsed.first,
            time = parsed.second,
            content = taskTitle(task.content),
            isRecurring = task.due.isRecurring,
            task = task,
        )
    }

    // Within a day: all-day (null time) first, then by time, then by content.
    val withinDay = compareBy<Entry, LocalTime?>(nullsFirst()) { it.time }
        .thenBy { it.content.lowercase(Locale.US) }

    val sections = mutableListOf<UpcomingSection>()

    val overdue = entries.filter { it.date.isBefore(today) }
        .sortedWith(compareBy<Entry> { it.date }.then(withinDay))
    if (overdue.isNotEmpty()) {
        sections += UpcomingSection(header = "Overdue", rows = overdue.map { it.toRow() })
    }

    entries.filter { !it.date.isBefore(today) }
        .groupBy { it.date }
        .toSortedMap()
        .forEach { (date, dayEntries) ->
            sections += UpcomingSection(
                header = formatDayHeader(date, today),
                rows = dayEntries.sortedWith(withinDay).map { it.toRow() },
            )
        }

    return sections
}

/**
 * Which list the home screen shows. Tapping its title switches between them; Tasks opens on the
 * "Default view" setting's choice each time.
 */
enum class HomeView(val storageValue: String, val label: String) {
    /** REMINDERS, NOT SYNCED, Overdue and Today only. */
    Today("today", "Today"),

    /** Today plus every day up to [UPCOMING_DAYS] ahead. */
    Upcoming("upcoming", "Upcoming");

    val other: HomeView get() = if (this == Today) Upcoming else Today

    companion object {
        val DEFAULT = Today
        fun fromStorage(value: String?) = entries.firstOrNull { it.storageValue == value } ?: DEFAULT
    }
}

/** How far ahead Upcoming reaches (its filter is "overdue | 30 days"). */
internal const val UPCOMING_DAYS = 30L

/** The tasks [view] lists by day: for Today, those due today or overdue; for Upcoming, all. */
fun tasksInView(tasks: List<TodoistTask>, view: HomeView, today: LocalDate, zone: ZoneId): List<TodoistTask> =
    when (view) {
        HomeView.Upcoming -> tasks
        HomeView.Today -> tasks.filter { task ->
            val date = task.due?.let { parseDueDate(it.date, zone) }?.first
            date != null && !date.isAfter(today)
        }
    }

/**
 * True when [task] is explicitly assigned to someone other than [myUserId] (the user whose token
 * this is). Upcoming hides such tasks, as Todoist's own Upcoming does; everywhere else shows them.
 * Unassigned tasks always count as the user's, and so does everything while [myUserId] isn't
 * known yet (no `/sync` lookups fetched so far).
 */
fun isAssignedToOthers(task: TodoistTask, myUserId: String?): Boolean {
    val assignee = task.assigneeId?.takeIf { it.isNotBlank() } ?: return false
    return !myUserId.isNullOrBlank() && assignee != myUserId
}

/**
 * The pins the REMINDERS section shows: those whose task (its latest copy in [latestTasksById],
 * else the pin's snapshot) isn't [assigned to someone else][isAssignedToOthers]. A hidden pin is
 * kept, so it comes back if the task is reassigned to the user.
 */
fun pinsShownInUpcoming(pins: List<Pin>, latestTasksById: Map<String, TodoistTask>, myUserId: String?): List<Pin> =
    pins.filterNot { isAssignedToOthers(latestTasksById[it.taskId] ?: it.task, myUserId) }

private fun Entry.toRow(): UpcomingRow =
    UpcomingRow(
        content = content,
        timeLabel = time?.let(::formatRowTime),
        isRecurring = isRecurring,
        task = task,
    )

/**
 * The due line on the detail screen: "Today, 5:00 PM", "Fri, Jul 10", "Overdue: Mon, Jul 6".
 * Null when [due] can't be parsed.
 */
fun formatDueDetail(due: TodoistDue, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): String? {
    val (date, time) = parseDueDate(due.date, zone) ?: return null
    val day = formatDayHeader(date, today)
    val dayAndTime = time?.let { "$day, ${it.format(TIME_FORMAT)}" } ?: day
    return if (date.isBefore(today)) "Overdue: $dayAndTime" else dayAndTime
}

/** Todoist's API priority (4 = urgent) as the apps show it ("P1"); null for normal priority. */
fun priorityLabel(apiPriority: Int): String? =
    if (apiPriority in 2..4) "P${5 - apiPriority}" else null

internal fun formatTime(time: LocalTime): String = time.format(TIME_FORMAT)

/** The compact time on Upcoming rows (REMINDERS too): "5:00pm". Elsewhere it's "5:00 PM". */
internal fun formatRowTime(time: LocalTime): String = time.format(ROW_TIME_FORMAT).lowercase(Locale.US)

/**
 * An Upcoming row's text: "5:00pm: Title" (or "Tomorrow, 5:00pm: Title") when the label ends in
 * a time, "Fri, Jul 10  Title" / "Failed  Title" for a label without one, the title alone otherwise.
 */
fun upcomingRowText(row: UpcomingRow): String {
    val label = row.timeLabel ?: return row.content
    val endsWithTime = label.endsWith("am") || label.endsWith("pm")
    return label + (if (endsWithTime) ": " else "  ") + row.content
}

internal fun formatDayHeader(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "Today"
    today.plusDays(1) -> "Tomorrow"
    else -> date.format(DAY_HEADER_FORMAT)
}

/**
 * Parse a Todoist v1 `due.date` into a local date and optional local time.
 *
 *  - `yyyy-MM-dd` → all-day (time is null).
 *  - `yyyy-MM-ddTHH:mm:ssZ` / with offset → a fixed instant; converted to [zone].
 *  - `yyyy-MM-ddTHH:mm:ss` (no offset) → a floating time; used as-is.
 *
 * Returns null if the string can't be parsed (defensive; shouldn't happen).
 */
internal fun parseDueDate(raw: String, zone: ZoneId): Pair<LocalDate, LocalTime?>? {
    if (raw.isBlank()) return null
    if (!raw.contains('T')) {
        return runCatching { LocalDate.parse(raw) to null }.getOrNull()
    }
    // Zoned instant (has 'Z' or a numeric offset) → convert to the target zone.
    runCatching { OffsetDateTime.parse(raw) }.getOrNull()?.let { offset ->
        val local = offset.atZoneSameInstant(zone).toLocalDateTime()
        return local.toLocalDate() to local.toLocalTime()
    }
    // Floating local datetime (no offset).
    return runCatching { LocalDateTime.parse(raw) }.getOrNull()
        ?.let { it.toLocalDate() to it.toLocalTime() }
}
