package com.zachmueller.tasks

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
    val labels: List<String> = emptyList(),
    /** Todoist's API scale: 1 = normal … 4 = urgent (shown as "P1" in the apps). */
    val priority: Int = 1,
    val due: TodoistDue? = null,
)

/** A project, only needed to show a task's project name. */
@Serializable
data class TodoistProject(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class ProjectPage(
    val results: List<TodoistProject> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String? = null,
)

/**
 * The `due` object. Note the v1 shape differs from the old REST v2 docs: there
 * is **no** `datetime` field. [date] is either:
 *  - `yyyy-MM-dd` for an all-day task, or
 *  - `yyyy-MM-ddTHH:mm:ss` (optionally with a `Z`/offset suffix) for a timed task.
 *
 * See [TodoistUpcoming] for how the two forms are told apart.
 */
@Serializable
data class TodoistDue(
    val date: String = "",
    val string: String? = null,
    @SerialName("is_recurring") val isRecurring: Boolean = false,
)

/** Request body for the quick-add endpoint (`POST /tasks/quick`). */
@Serializable
data class QuickAddRequest(
    val text: String,
)
