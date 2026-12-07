package com.zachmueller.tasks

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Pure, Android-free: Reschedule (unit-tested in RescheduleTest). Works like Todoist's own
 * Reschedule: only the date changes. The time of day is kept, and a recurring task keeps
 * repeating, with just this occurrence moved.
 *
 * It's sent as a Sync API `item_update` whose `due` carries the new date *and* the task's
 * existing repeat phrase. That's how Doist's own `reschedule-tasks` tool does it; the REST
 * update endpoint would replace the repeat.
 */

/** [due] moved to [date], or a plain all-day [date] for a task that had no due date. */
fun rescheduledDue(due: TodoistDue?, date: LocalDate, zone: ZoneId): TodoistDue =
    due?.copy(date = movedDueDate(due.date, due.timezone, date, zone)) ?: TodoistDue(date = date.toString())

/**
 * A `due.date` moved to [date] at the same time of day:
 * - all-day `2026-12-07` → `2026-12-11`;
 * - floating `2026-12-07T17:00:00` → `2026-12-11T17:00:00`;
 * - fixed `…Z`: the same local time in the task's [timezone] (else [zone]), back in UTC, so a move
 *   across a daylight-saving change keeps 5:00 PM at 5:00 PM.
 */
internal fun movedDueDate(raw: String, timezone: String?, date: LocalDate, zone: ZoneId): String {
    val timeStart = raw.indexOf('T')
    if (timeStart < 0) return date.toString()
    val fixed = runCatching { OffsetDateTime.parse(raw) }.getOrNull()
        ?: return date.toString() + raw.substring(timeStart)
    val taskZone = timezone?.let(::todoistZone) ?: zone
    val localTime = fixed.atZoneSameInstant(taskZone).toLocalTime()
    val utc = date.atTime(localTime).atZone(taskZone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
    return utc.format(UTC_SECONDS) + "Z"
}

/** A Todoist timezone: an IANA name ("Europe/Madrid") or a fixed offset ("GMT +5:30"). */
internal fun todoistZone(name: String): ZoneId? {
    runCatching { ZoneId.of(name) }.getOrNull()?.let { return it }
    val match = GMT_OFFSET.matchEntire(name.trim()) ?: return null
    val (sign, hours, minutes) = match.destructured
    val direction = if (sign == "-") -1 else 1
    return runCatching { ZoneOffset.ofHoursMinutes(direction * hours.toInt(), direction * minutes.toInt()) }.getOrNull()
}

/**
 * The `item_update` args. [due] null clears the date (NO DATE), which ends a repeat too, as in
 * Todoist. The repeat phrase goes only with a recurring due: sent with a one-off, Todoist would
 * re-read it ("tomorrow") instead of taking the date.
 */
fun rescheduleArgs(taskId: String, due: TodoistDue?): JsonObject = buildJsonObject {
    put("id", taskId)
    if (due == null) {
        put("due", JsonNull)
        return@buildJsonObject
    }
    putJsonObject("due") {
        put("date", due.date)
        if (due.isRecurring) due.string?.let { put("string", it) }
        put("is_recurring", due.isRecurring)
        due.timezone?.let { put("timezone", it) }
        due.lang?.let { put("lang", it) }
    }
}

/**
 * How a Sync command went, from the response's `sync_status`: null for "ok", else an error that
 * [classifySendFailure] sorts as usual (a refusal carries its `http_code`; a 404 is a task deleted
 * elsewhere). A missing status is treated as transient, so the command is retried; its uuid
 * makes a retry of one that did go through a no-op.
 */
fun syncCommandError(response: JsonObject, uuid: String): Throwable? {
    val status = (response["sync_status"] as? JsonObject)?.get(uuid)
        ?: return IllegalStateException("Todoist sent no status for command $uuid")
    if (status is JsonPrimitive && status.contentOrNull == "ok") return null
    val error = status as? JsonObject ?: return IllegalStateException("Todoist command status: $status")
    val code = (error["http_code"] as? JsonPrimitive)?.intOrNull ?: 400
    val message = (error["error"] as? JsonPrimitive)?.contentOrNull ?: error.toString()
    return TodoistHttpException(code, message)
}

/**
 * [tasks] as they'll be once the queued reschedules and edits sync: applied oldest first, so the
 * latest wins. A task rescheduled to no date leaves Upcoming. [addMissingUntil]: a changed task
 * not in [tasks] (say, an undated one moved from Projects) is added when its new date is no later
 * than this; null never adds.
 */
fun withPendingChanges(
    tasks: List<TodoistTask>,
    pending: List<PendingAction>,
    zone: ZoneId,
    addMissingUntil: LocalDate? = null,
): List<TodoistTask> {
    val changes = pending.filter { it is PendingAction.Reschedule || it is PendingAction.Edit }.sortedBy { it.createdAtMillis }
    if (changes.isEmpty()) return tasks
    val byId = tasks.associateBy { it.id }
    val changed = LinkedHashMap<String, TodoistTask>()
    changes.forEach { action ->
        when (action) {
            is PendingAction.Reschedule -> {
                val base = changed[action.task.id] ?: byId[action.task.id] ?: action.task
                changed[base.id] = base.copy(due = action.due)
            }
            is PendingAction.Edit -> {
                val base = changed[action.task.id] ?: byId[action.task.id] ?: action.task
                changed[base.id] = base.withEdit(action.edit)
            }
            else -> Unit
        }
    }
    val moved = tasks.map { changed[it.id] ?: it }
    val added = if (addMissingUntil == null) emptyList() else changed.values.filter { task ->
        val date = task.dueDay(zone) ?: return@filter false
        task.id !in byId && date <= addMissingUntil
    }
    return moved + added
}

/** The day picked when the calendar opens: the task's due date, if it has one. */
fun currentDueDay(due: TodoistDue?, zone: ZoneId): LocalDate? = due?.let { parseDueDate(it.date, zone)?.first }

private val GMT_OFFSET = Regex("""GMT ?([+-])(\d{1,2}):(\d{2})""")
private val UTC_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
