package com.zachmueller.tasks

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/**
 * Data models for the Todoist REST API v1 (`https://api.todoist.com/api/v1`).
 *
 * Only the handful of fields this tool needs are declared; the shared [Json]
 * instance is configured with `ignoreUnknownKeys = true`, so the many other
 * fields Todoist returns are dropped silently.
 */

/**
 * A page of a paginated list/filter response. Todoist wraps every collection in
 * `{ "results": [...], "next_cursor": <string|null> }`; a null cursor means the
 * last page.
 */
@Serializable
data class TaskPage(
    val results: List<TodoistTask> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
data class TodoistTask(
    val id: String = "",
    val content: String = "",
    val description: String = "",
    @SerialName("project_id") val projectId: String? = null,
    /** Where the task sits in its project, for the project view: section, parent task, manual order. */
    @SerialName("section_id") val sectionId: String? = null,
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("child_order") val childOrder: Int = 0,
    val labels: List<String> = emptyList(),
    /** Todoist's API scale: 1 = normal … 4 = urgent (shown as "P1" in the apps). */
    val priority: Int = 1,
    val due: TodoistDue? = null,
    /** Who the task is assigned to (shared projects only); null = unassigned. */
    @SerialName("responsible_uid") val assigneeId: String? = null,
    /** True once completed; only seen when fetching a single task by id. */
    val checked: Boolean = false,
)

/** A project: its name for the detail screen, and its place in the add form's project list. */
@Serializable
data class TodoistProject(
    val id: String = "",
    val name: String = "",
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("child_order") val childOrder: Int = 0,
    @SerialName("inbox_project") val inboxProject: Boolean = false,
    @SerialName("is_shared") val isShared: Boolean = false,
    @SerialName("is_archived") val isArchived: Boolean = false,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

@Serializable
data class TodoistSection(
    val id: String = "",
    val name: String = "",
    @SerialName("project_id") val projectId: String = "",
    @SerialName("section_order") val sectionOrder: Int = 0,
    @SerialName("is_archived") val isArchived: Boolean = false,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

/** A personal label. Tasks refer to labels by [name]. */
@Serializable
data class TodoistLabel(
    val id: String = "",
    val name: String = "",
    @SerialName("item_order") val itemOrder: Int = 0,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

/** Someone who shares at least one project with the user. */
@Serializable
data class TodoistCollaborator(
    val id: String = "",
    @SerialName("full_name") val fullName: String = "",
    val email: String = "",
)

/** That [userId] is a member of shared project [projectId] (`active`) or only invited. */
@Serializable
data class TodoistCollaboratorState(
    @SerialName("project_id") val projectId: String = "",
    @SerialName("user_id") val userId: String = "",
    val state: String = "",
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

@Serializable
data class TodoistUser(
    val id: String = "",
    @SerialName("full_name") val fullName: String = "",
    /** Minutes before a timed task's due time for its automatic reminder (null: not given / off). */
    @SerialName("auto_reminder") val autoReminder: Int? = null,
)

/**
 * The parts of a full `POST /sync` response the add form needs. One call fetches all of it,
 * which `GET /projects`, `/sections`, `/labels` and per-project collaborators can't.
 */
@Serializable
data class SyncResponse(
    val projects: List<TodoistProject> = emptyList(),
    val sections: List<TodoistSection> = emptyList(),
    val labels: List<TodoistLabel> = emptyList(),
    val collaborators: List<TodoistCollaborator> = emptyList(),
    @SerialName("collaborator_states") val collaboratorStates: List<TodoistCollaboratorState> = emptyList(),
    val user: TodoistUser? = null,
)

/**
 * The `due` object. Note the v1 shape differs from the old REST v2 docs: there
 * is **no** `datetime` field. [date] is either:
 *  - `yyyy-MM-dd` for an all-day task, or
 *  - `yyyy-MM-ddTHH:mm:ss` (optionally with a `Z`/offset suffix) for a timed task.
 *
 * See [TodoistUpcoming] for how the two forms are told apart.
 *
 * [timezone] is set only for a fixed-timezone time (a `Z` date); [lang] is the language [string]
 * is in. Both are sent back unchanged when the task is rescheduled (see [rescheduleArgs]).
 */
@Serializable
data class TodoistDue(
    val date: String = "",
    val string: String? = null,
    @SerialName("is_recurring") val isRecurring: Boolean = false,
    val timezone: String? = null,
    val lang: String? = null,
)

/**
 * A reminder (`GET /reminders`). Time-based ones are either `absolute` (fires at [due]) or
 * `relative` (fires [minuteOffset] minutes before the task's due time). `location` reminders
 * are ignored by this tool.
 */
@Serializable
data class TodoistReminder(
    val id: String = "",
    @SerialName("item_id") val taskId: String = "",
    val type: String = "",
    val due: TodoistDue? = null,
    @SerialName("minute_offset") val minuteOffset: Int? = null,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

@Serializable
data class ReminderPage(
    val results: List<TodoistReminder> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
)

/**
 * A comment on a task (`GET /comments?task_id=…`). Todoist keeps attachments on comments, one
 * at most each. The task's own `note_count` can't say whether there are any: Todoist documents
 * it as deprecated and always 0.
 */
@Serializable
data class TodoistComment(
    val id: String = "",
    val content: String = "",
    @SerialName("posted_at") val postedAt: String? = null,
    @SerialName("file_attachment") val fileAttachment: TodoistAttachment? = null,
    @SerialName("is_deleted") val isDeleted: Boolean = false,
)

/** Only the name is used: attachments can't be opened from the phone. */
@Serializable
data class TodoistAttachment(
    @SerialName("file_name") val fileName: String? = null,
    @SerialName("resource_type") val resourceType: String? = null,
    /** Link attachments (`resource_type` "url") have a title and url instead of a file name. */
    val title: String? = null,
    val url: String? = null,
)

@Serializable
data class CommentPage(
    val results: List<TodoistComment> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
)

/** Request body for the quick-add endpoint (`POST /tasks/quick`). */
@Serializable
data class QuickAddRequest(
    val text: String,
)

/** `POST /tasks/{id}/move`: exactly one of the two is set (a section implies its project). */
@Serializable
data class MoveTaskRequest(
    @SerialName("project_id") val projectId: String? = null,
    @SerialName("section_id") val sectionId: String? = null,
)

/** `POST /tasks/{id}`: only the fields that are set are sent (the client omits nulls). */
@Serializable
data class UpdateTaskRequest(
    val description: String? = null,
    /** Replaces the task's whole label list. */
    val labels: List<String>? = null,
    /** A number when the user id is numeric, as Todoist documents it (see [assigneeIdJson]). */
    @SerialName("assignee_id") val assigneeId: JsonPrimitive? = null,
    /** Todoist's API scale: 4 = P1 (urgent) … 1 = P4 (normal). */
    val priority: Int? = null,
    @SerialName("due_string") val dueString: String? = null,
    @SerialName("due_date") val dueDate: String? = null,
    @SerialName("due_datetime") val dueDatetime: String? = null,
    @SerialName("due_lang") val dueLang: String? = null,
) {
    val isEmpty get() = this == UpdateTaskRequest()
}

/** Todoist documents `assignee_id` as an integer; user ids arrive as strings of digits. */
fun assigneeIdJson(userId: String): JsonPrimitive = userId.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(userId)

/** `POST /labels`. */
@Serializable
data class CreateLabelRequest(
    val name: String,
)
