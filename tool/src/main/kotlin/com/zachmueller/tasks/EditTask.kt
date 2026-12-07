package com.zachmueller.tasks

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Pure, Android-free: editing a task (unit-tested in EditTaskTest). The Edit task form is the
 * add form filled in from the task ([editDraftOf]). On SAVE only what changed is worked out
 * ([taskEditOf]), queued as one [PendingAction.Edit], shown straight away ([withEdit]) and sent
 * as one Sync request ([editCommands]): new labels, then the move, then one `item_update`.
 *
 * The title is sent as typed: unlike an add, nothing in it is read as a date, #project or @label
 * (Todoist's update doesn't parse).
 */

/**
 * What an edit changes; null means unchanged. [newLabels] are labels typed with "New label…"
 * that Todoist doesn't have yet (created before the task gets them).
 */
@Serializable
data class TaskEdit(
    val content: String? = null,
    val description: String? = null,
    val priority: Int? = null,
    /** The task's whole new label list. */
    val labels: List<String>? = null,
    val newLabels: List<String> = emptyList(),
    val assignee: AssigneeEdit? = null,
    val move: TaskMove? = null,
    val due: DueEdit? = null,
) {
    val isEmpty get() = this == TaskEdit()
}

/** A new assignee; [userId] null = unassigned. */
@Serializable
data class AssigneeEdit(val userId: String?)

/** To [projectId], into [sectionId] (null = no section). */
@Serializable
data class TaskMove(val projectId: String, val sectionId: String? = null)

/**
 * A new due date: [due] as the task will have it (null = no date). [parse]: send only its
 * `string` (and `lang`) and let Todoist work the date out, for a new repeat or the end of one;
 * else the exact `date` goes (with a kept repeat's own phrase, as Reschedule sends it).
 */
@Serializable
data class DueEdit(val due: TodoistDue?, val parse: Boolean = false)

/** The Edit task form's starting point: everything [task] has, as the add form's draft. */
fun editDraftOf(task: TodoistTask, zone: ZoneId): TaskDraft = TaskDraft(
    title = task.content,
    description = task.description,
    projectId = task.projectId,
    sectionId = task.sectionId,
    due = task.due?.let { dueChoiceOf(it, zone) },
    assigneeId = task.assigneeId,
    labels = task.labels,
    priority = task.priority.coerceIn(1, 4),
)

/** A task's due as the form's [DueChoice]; a recurring one keeps its own pattern ([Repeat.Existing]). */
internal fun dueChoiceOf(due: TodoistDue, zone: ZoneId): DueChoice? {
    val (date, time) = parseDueDate(due.date, zone) ?: return null
    return DueChoice(
        date = date.toString(),
        time = time?.let { LocalTime.of(it.hour, it.minute).toString() },
        repeat = if (due.isRecurring) Repeat.Existing else Repeat.Never,
        existingRepeat = due.string.takeIf { due.isRecurring },
    )
}

/** Whether the form's [draft] differs from where it started ([initial]); label order doesn't count. */
fun draftChanged(initial: TaskDraft, draft: TaskDraft): Boolean = normalized(initial) != normalized(draft)

private fun normalized(draft: TaskDraft) = draft.copy(
    title = draft.title.trim(),
    description = draft.description.trim(),
    labels = draft.labels.sorted(),
    newLabels = draft.newLabels.filter { it in draft.labels }.sorted(),
)

/** What SAVE changes on [task]: the form went from [initial] (see [editDraftOf]) to [final]. */
fun taskEditOf(task: TodoistTask, initial: TaskDraft, final: TaskDraft, zone: ZoneId): TaskEdit {
    val title = final.title.trim()
    val description = final.description.trim()
    val labelsChanged = final.labels.sorted() != initial.labels.sorted()
    val placeChanged = final.projectId != initial.projectId || final.sectionId != initial.sectionId
    return TaskEdit(
        content = title.takeIf { it.isNotEmpty() && it != initial.title.trim() },
        description = description.takeIf { it != initial.description.trim() },
        priority = final.priority.takeIf { it != null && it != initial.priority },
        labels = final.labels.takeIf { labelsChanged },
        newLabels = if (labelsChanged) final.newLabels.filter { it in final.labels } else emptyList(),
        assignee = AssigneeEdit(final.assigneeId).takeIf { final.assigneeId != initial.assigneeId },
        move = final.projectId?.takeIf { placeChanged }?.let { TaskMove(it, final.sectionId) },
        due = if (final.due == initial.due) null else dueEditOf(task.due, final.due, zone),
    )
}

/**
 * The due for [choice], from the task's [original]:
 * - no date: cleared (a repeat ends with it, as in Todoist);
 * - its own repeat kept: this occurrence moves, exactly as Reschedule moves it;
 * - a preset repeat: its phrase, for Todoist to read ("every mon at 17:00 starting on …");
 * - no repeat: the exact date, except that ending a repeat goes as a phrase too, so Todoist
 *   can't keep the old pattern.
 */
internal fun dueEditOf(original: TodoistDue?, choice: DueChoice?, zone: ZoneId): DueEdit {
    if (choice == null) return DueEdit(null)
    val value = dueDateValue(choice, original, zone)
    if (choice.repeat == Repeat.Existing && original != null && original.isRecurring) {
        return DueEdit(original.copy(date = value))
    }
    choice.repeatPhrase()?.let { phrase ->
        return DueEdit(TodoistDue(date = value, string = phrase, isRecurring = true, lang = "en"), parse = true)
    }
    if (original?.isRecurring == true) {
        return DueEdit(TodoistDue(date = value, string = choice.oneOffPhrase(), lang = "en"), parse = true)
    }
    val fixed = value.endsWith("Z")
    return DueEdit(TodoistDue(date = value, timezone = original?.timezone?.takeIf { fixed }, lang = original?.lang))
}

/**
 * `due.date` for [choice]: `yyyy-MM-dd` all day. With the task's time unchanged, its date moves
 * exactly as Reschedule moves it ([movedDueDate]). A new time is the one picked on the phone
 * ([zone], which the form shows times in): fixed (`…Z`) if the task's time was, else floating
 * (`yyyy-MM-ddTHH:mm:00`, the same clock time wherever the phone is, Todoist's default).
 */
internal fun dueDateValue(choice: DueChoice, original: TodoistDue?, zone: ZoneId): String {
    val time = choice.localTime ?: return choice.date
    val day = choice.localDate
    if (original != null && original.date.contains('T') && dueChoiceOf(original, zone)?.localTime == time) {
        return movedDueDate(original.date, original.timezone, day, zone)
    }
    val wasFixed = original?.date?.let { raw -> raw.contains('T') && runCatching { OffsetDateTime.parse(raw) }.isSuccess } == true
    if (!wasFixed) return day.atTime(time).format(FLOATING)
    return day.atTime(time).atZone(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime().format(FLOATING) + "Z"
}

/** [this] task as it will be once [edit] syncs: shown straight away, online or not. */
fun TodoistTask.withEdit(edit: TaskEdit): TodoistTask {
    var task = this
    edit.content?.let { task = task.copy(content = it) }
    edit.description?.let { task = task.copy(description = it) }
    edit.priority?.let { task = task.copy(priority = it) }
    edit.labels?.let { task = task.copy(labels = it) }
    edit.assignee?.let { task = task.copy(assigneeId = it.userId) }
    // a moved sub-task leaves its parent, as in Todoist
    edit.move?.let { task = task.copy(projectId = it.projectId, sectionId = it.sectionId, parentId = null) }
    edit.due?.let { task = task.copy(due = it.due) }
    return task
}

/** One Sync command and its `uuid`; [optional]: a refusal doesn't fail the edit (a label that exists). */
data class SyncCommand(val uuid: String, val json: JsonObject, val optional: Boolean = false)

/**
 * The Sync commands for [edit] of task [taskId]: each new label (`label_add`), the move
 * (`item_move`), then one `item_update` with the other changes. Each `uuid` comes from
 * [actionId] and the step, so a resend after a lost response is skipped by Todoist.
 */
fun editCommands(taskId: String, edit: TaskEdit, actionId: String): List<SyncCommand> = buildList {
    edit.newLabels.forEachIndexed { i, name ->
        val uuid = stepRequestId(actionId, "label-$i")
        add(
            SyncCommand(
                uuid,
                command("label_add", uuid, buildJsonObject { put("name", name) }, tempId = stepRequestId(actionId, "label-temp-$i")),
                optional = true,
            ),
        )
    }
    edit.move?.let { move ->
        val uuid = stepRequestId(actionId, "move")
        val args = buildJsonObject {
            put("id", taskId)
            // a section implies its project; else the project, with no section
            if (move.sectionId != null) put("section_id", move.sectionId) else put("project_id", move.projectId)
        }
        add(SyncCommand(uuid, command("item_move", uuid, args)))
    }
    updateArgs(taskId, edit)?.let { args ->
        val uuid = stepRequestId(actionId, "update")
        add(SyncCommand(uuid, command("item_update", uuid, args)))
    }
}

/** The `item_update` args, or null when the edit only moves the task. */
internal fun updateArgs(taskId: String, edit: TaskEdit): JsonObject? {
    if (edit.content == null && edit.description == null && edit.priority == null && edit.labels == null &&
        edit.assignee == null && edit.due == null
    ) {
        return null
    }
    return buildJsonObject {
        put("id", taskId)
        edit.content?.let { put("content", it) }
        edit.description?.let { put("description", it) }
        edit.priority?.let { put("priority", it) }
        edit.labels?.let { labels -> putJsonArray("labels") { labels.forEach { add(it) } } }
        edit.assignee?.let { put("responsible_uid", it.userId?.let(::JsonPrimitive) ?: JsonNull) }
        edit.due?.let { dueEdit ->
            val due = dueEdit.due
            when {
                due == null -> put("due", JsonNull)
                dueEdit.parse -> putJsonObject("due") {
                    put("string", due.string)
                    put("lang", due.lang ?: "en")
                }
                // the same due object Reschedule sends: the date, plus a kept repeat's phrase
                else -> put("due", rescheduleArgs(taskId, due)["due"]!!)
            }
        }
    }
}

private fun command(type: String, uuid: String, args: JsonObject, tempId: String? = null) = buildJsonObject {
    put("type", type)
    put("uuid", uuid)
    tempId?.let { put("temp_id", it) }
    put("args", args)
}

fun commandsJson(commands: List<SyncCommand>): JsonArray = buildJsonArray { commands.forEach { add(it.json) } }

/**
 * The first failure among [commands] in a Sync [response] (see [syncCommandError]), or null.
 * A refused [SyncCommand.optional] one (a label that exists already) doesn't count.
 */
fun editCommandsError(response: JsonObject, commands: List<SyncCommand>): Throwable? =
    commands.firstNotNullOfOrNull { command ->
        syncCommandError(response, command.uuid)
            ?.takeUnless { command.optional && classifySendFailure(it) == SendFailure.Rejected }
    }

private val FLOATING = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

/** The day an edit leaves the task on, if any (for Upcoming's range). */
internal fun TodoistTask.dueDay(zone: ZoneId): LocalDate? = due?.let { parseDueDate(it.date, zone)?.first }
