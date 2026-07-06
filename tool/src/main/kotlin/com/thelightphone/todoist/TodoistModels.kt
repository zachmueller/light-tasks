package com.thelightphone.todoist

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
    val due: TodoistDue? = null,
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
