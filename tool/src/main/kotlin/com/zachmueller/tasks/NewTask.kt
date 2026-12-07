package com.zachmueller.tasks

import kotlinx.serialization.Serializable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

/*
 * Pure, Android-free: the add form's draft, what it sends to Todoist, and the date/time helpers
 * its pickers use (unit-tested in NewTaskTest).
 *
 * The title still goes through quick add, so Todoist reads dates, #projects and @labels out of
 * it as before. Whatever was picked on the form is applied on top and wins: a move for the
 * project/section, then one update for due, assignee, labels (added to any parsed ones) and
 * description.
 */

/** What the add form collects. Ids refer to [Lookups]; null means "not picked" (the title decides). */
@Serializable
data class TaskDraft(
    val title: String = "",
    val description: String = "",
    val projectId: String? = null,
    val sectionId: String? = null,
    val due: DueChoice? = null,
    val assigneeId: String? = null,
    val labels: List<String> = emptyList(),
    /** Labels typed with "New label…" that Todoist doesn't have yet: created before the task gets them. */
    val newLabels: List<String> = emptyList(),
    /** Todoist's API scale (4 = P1 … 1 = P4); null = not picked (the title or P4 decides). */
    val priority: Int? = null,
) {
    /** Anything beyond the title, i.e. more than a plain quick add. */
    val hasPicks: Boolean
        get() = description.isNotBlank() || projectId != null || sectionId != null || due != null ||
            assigneeId != null || labels.isNotEmpty() || priority != null

    /** The move that applies the picked project/section, or null if neither was picked. */
    fun moveRequest(): MoveTaskRequest? = when {
        sectionId != null -> MoveTaskRequest(sectionId = sectionId)
        projectId != null -> MoveTaskRequest(projectId = projectId)
        else -> null
    }

    /** The update that applies the other picks; [parsedLabels] are the ones quick add found in the title. */
    fun updateRequest(parsedLabels: List<String>, zone: ZoneId): UpdateTaskRequest {
        val dueFields = due?.toRequest(zone) ?: UpdateTaskRequest()
        return dueFields.copy(
            description = description.trim().takeIf { it.isNotEmpty() },
            labels = if (labels.isEmpty()) null else (parsedLabels + labels).distinctBy { it.lowercase(Locale.US) },
            assigneeId = assigneeId?.let(::assigneeIdJson),
            priority = priority,
        )
    }
}

/**
 * How a due date repeats: the presets the form offers, or [Existing], an edited task's own
 * pattern as Todoist has it ([DueChoice.existingRepeat], e.g. "every other tue"), kept as it is.
 */
@Serializable
enum class Repeat {
    Never, Daily, Weekdays, Weekly, Monthly, Yearly, Existing;

    companion object {
        /** What the Repeat picker always offers (an edited task's own pattern goes above these). */
        val presets = entries - Existing
    }
}

/**
 * A picked due date: [date] is `yyyy-MM-dd`, [time] is `HH:mm` (null = all day). [existingRepeat]
 * is an edited task's repeat phrase, used when [repeat] is [Repeat.Existing].
 */
@Serializable
data class DueChoice(
    val date: String,
    val time: String? = null,
    val repeat: Repeat = Repeat.Never,
    val existingRepeat: String? = null,
) {
    val localDate: LocalDate get() = LocalDate.parse(date)
    val localTime: LocalTime? get() = time?.let(LocalTime::parse)

    /**
     * The due fields for Todoist. A one-off date goes as an exact `due_date` / `due_datetime`
     * (nothing to misparse). A repeat goes as an English `due_string`, laid out as Todoist's help
     * recommends: the pattern, then the time, then the start date at the end
     * ("every mon at 17:00 starting on Dec 14 2026").
     */
    fun toRequest(zone: ZoneId): UpdateTaskRequest {
        val day = localDate
        val at = localTime
        // an add never has Existing (it's only for edits); taken as Never just in case
        val phrase = repeatPhrase() ?: run {
            return if (at == null) {
                UpdateTaskRequest(dueDate = date)
            } else {
                val utc = day.atTime(at).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
                UpdateTaskRequest(dueDatetime = utc.format(UTC_DATETIME) + "Z")
            }
        }
        return UpdateTaskRequest(dueString = phrase, dueLang = "en")
    }

    /**
     * A preset repeat as an English phrase, laid out as Todoist's help recommends: the pattern,
     * then the time, then the start date ("every mon at 17:00 starting on Dec 14 2026"). Null for
     * [Repeat.Never] and [Repeat.Existing].
     */
    fun repeatPhrase(): String? {
        val day = localDate
        val pattern = when (repeat) {
            Repeat.Daily -> "every day"
            Repeat.Weekdays -> "every workday"
            Repeat.Weekly -> "every " + day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US).lowercase(Locale.US)
            Repeat.Monthly -> "every " + ordinal(day.dayOfMonth)
            Repeat.Yearly -> "every " + day.format(MONTH_DAY)
            Repeat.Never, Repeat.Existing -> return null
        }
        val time = localTime?.let { " at " + it.format(HOUR_MINUTE) }.orEmpty()
        return "$pattern$time starting on ${day.format(START_DATE)}"
    }

    /** A one-off date as an English phrase ("Dec 14 2026 at 17:00"), to end a repeat. */
    fun oneOffPhrase(): String =
        localDate.format(START_DATE) + localTime?.let { " at " + it.format(HOUR_MINUTE) }.orEmpty()
}

/** The Due row's value: "Today, 5:00 PM · Every week on Monday". */
fun formatDueChoice(due: DueChoice, today: LocalDate): String {
    val day = due.localDate
    val dayText = formatDayWithYear(day, today)
    val withTime = due.localTime?.let { "$dayText, ${formatTime(it)}" } ?: dayText
    return if (due.repeat == Repeat.Never) withTime else "$withTime · ${repeatLabel(due.repeat, day, due.existingRepeat)}"
}

/** "Today", "Tomorrow", "Fri, Jul 10", with the year added when it isn't this year's. */
internal fun formatDayWithYear(date: LocalDate, today: LocalDate): String =
    formatDayHeader(date, today) + if (date.year != today.year && date !in today..today.plusDays(1)) ", ${date.year}" else ""

/** A repeat as the picker shows it for a series starting on [date]; [existing] is the task's own phrase. */
fun repeatLabel(repeat: Repeat, date: LocalDate, existing: String? = null): String = when (repeat) {
    Repeat.Existing -> existing?.takeIf { it.isNotBlank() } ?: EXISTING_REPEAT_FALLBACK
    Repeat.Never -> "Never"
    Repeat.Daily -> "Every day"
    Repeat.Weekdays -> "Every weekday"
    Repeat.Weekly -> "Every week on " + date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
    Repeat.Monthly -> "Every month on the " + ordinal(date.dayOfMonth)
    Repeat.Yearly -> "Every year on " + date.format(DateTimeFormatter.ofPattern("MMM d", Locale.US))
}

/** An edited task's repeat with no phrase to show (Todoist always sends one; just in case). */
internal const val EXISTING_REPEAT_FALLBACK = "As set in Todoist"

/** The priority picker's choices, P1 first, as (label, Todoist's API value). */
val PRIORITY_CHOICES: List<Pair<String, Int>> = listOf("P1" to 4, "P2" to 3, "P3" to 2, "P4" to 1)

/** "P1" … "P4" for Todoist's API value (4 = P1). */
fun priorityName(apiPriority: Int): String = "P${5 - apiPriority.coerceIn(1, 4)}"

/** The quick choices above the calendar: today, tomorrow, and next Monday (Todoist's "next week"). */
fun quickDates(today: LocalDate): List<Pair<String, LocalDate>> = listOf(
    "Today" to today,
    "Tomorrow" to today.plusDays(1),
    "Next week" to today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)),
)

/** [month] as weeks of 7 days, Sunday first; null pads the days outside the month. */
fun monthGrid(month: YearMonth): List<List<LocalDate?>> {
    val first = month.atDay(1)
    val leading = first.dayOfWeek.value % 7 // Sunday = 0
    val cells = List<LocalDate?>(leading) { null } + (1..month.lengthOfMonth()).map { month.atDay(it) }
    return cells.chunked(7).map { week -> week + List(7 - week.size) { null } }
}

fun monthTitle(month: YearMonth): String = month.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US))

/** The time picker's 12-hour wheel values to a time of day: (12, 0, am) is midnight. */
fun timeOf(hour12: Int, minute: Int, pm: Boolean): LocalTime = LocalTime.of(hour12 % 12 + if (pm) 12 else 0, minute)

/** The other way: (hour 1–12, minute, pm). */
fun twelveHourOf(time: LocalTime): Triple<Int, Int, Boolean> =
    Triple((time.hour + 11) % 12 + 1, time.minute, time.hour >= 12)

private fun ordinal(n: Int): String = n.toString() + when {
    n % 100 in 11..13 -> "th"
    n % 10 == 1 -> "st"
    n % 10 == 2 -> "nd"
    n % 10 == 3 -> "rd"
    else -> "th"
}

private val UTC_DATETIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
private val HOUR_MINUTE = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
private val MONTH_DAY = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val START_DATE = DateTimeFormatter.ofPattern("MMM d yyyy", Locale.US)

/**
 * How far a queued add got. Saved after each step, so a send that stops halfway (offline, or
 * Todoist refused a step) picks up where it left off and never creates the task twice.
 */
@Serializable
data class AddProgress(
    /** The task quick add created. */
    val taskId: String,
    /** Labels quick add read out of the title; the picked ones are added to these. */
    val parsedLabels: List<String> = emptyList(),
    val labelsCreated: Boolean = false,
    val moved: Boolean = false,
)

/** The Todoist calls a queued add needs (TodoistApi in the app, fakes in tests). */
interface AddTaskOps {
    suspend fun quickAdd(text: String, requestId: String): Result<TodoistTask>
    suspend fun createLabel(name: String, requestId: String): Result<Unit>
    suspend fun move(taskId: String, move: MoveTaskRequest, requestId: String): Result<Unit>
    suspend fun update(taskId: String, update: UpdateTaskRequest, requestId: String): Result<Unit>
}

/**
 * Send one queued add: quick add, create new labels, move, update; skipping whatever [Add.progress]
 * says is done and whatever wasn't picked. [saveProgress] runs after each step that succeeds
 * (except the last). Returns the first failure, if any.
 *
 * A refused label create is ignored: the label most likely exists already (made elsewhere since).
 */
suspend fun sendAdd(
    add: PendingAction.Add,
    ops: AddTaskOps,
    zone: ZoneId,
    saveProgress: suspend (AddProgress) -> Unit,
): Result<Unit> {
    val draft = add.draft
    var progress = add.progress ?: run {
        val created = ops.quickAdd(add.text, add.id).getOrElse { return Result.failure(it) }
        AddProgress(taskId = created.id, parsedLabels = created.labels)
    }
    if (draft == null || !draft.hasPicks) return Result.success(Unit)
    if (add.progress == null) saveProgress(progress)

    if (!progress.labelsCreated && draft.newLabels.isNotEmpty()) {
        draft.newLabels.forEachIndexed { i, name ->
            ops.createLabel(name, stepRequestId(add.id, "label-$i")).onFailure { error ->
                if (classifySendFailure(error) != SendFailure.Rejected) return Result.failure(error)
            }
        }
        progress = progress.copy(labelsCreated = true)
        saveProgress(progress)
    }

    val move = draft.moveRequest()
    if (!progress.moved && move != null) {
        ops.move(progress.taskId, move, stepRequestId(add.id, "move")).onFailure { return Result.failure(it) }
        progress = progress.copy(moved = true)
        saveProgress(progress)
    }

    val update = draft.updateRequest(progress.parsedLabels, zone)
    if (update.isEmpty) return Result.success(Unit)
    return ops.update(progress.taskId, update, stepRequestId(add.id, "update"))
}

/** A stable, UUID-shaped `X-Request-Id` for one step of an add, so a resend is recognised. */
internal fun stepRequestId(addId: String, step: String): String =
    UUID.nameUUIDFromBytes("$addId/$step".toByteArray()).toString()
