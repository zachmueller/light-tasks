package com.zachmueller.tasks

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Thin wrapper over the Todoist REST API v1. Uses the bundled Ktor + OkHttp
 * stack (re-exported by `:sdk:client`) exactly like the `weather` example's
 * `WeatherApi`. All hosts are HTTPS; the token is passed as a bearer header.
 *
 * The old `/rest/v2` surface is deprecated (returns HTTP 410), so everything
 * targets `/api/v1`.
 */
class TodoistApi {
    // explicitNulls = false: request bodies leave unset fields out instead of sending null
    // (an update with `"due_string": null` would clear the due date)
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
        }
    }

    /**
     * Fetch the tasks for the Upcoming view: overdue tasks plus everything due
     * in the next 30 days. Filtering happens server-side via the dedicated
     * `/tasks/filter` endpoint (the `filter`/`query` param is ignored on the
     * plain `/tasks` list endpoint). Follows `next_cursor` pagination until the
     * whole result set is collected.
     */
    suspend fun getUpcomingTasks(token: String): Result<List<TodoistTask>> = runCatching {
        val tasks = mutableListOf<TodoistTask>()
        var cursor: String? = null
        do {
            val response = client.get("$BASE_URL/tasks/filter") {
                bearerAuth(token)
                parameter("query", UPCOMING_QUERY)
                cursor?.let { parameter("cursor", it) }
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
            val page: TaskPage = response.body()
            tasks += page.results
            cursor = page.nextCursor
        } while (cursor != null)
        tasks
    }

    /**
     * Every active task in one project, dated or not, for the project view. Plain `/tasks`
     * filters by `project_id`; follows `next_cursor` like [getUpcomingTasks].
     */
    suspend fun getProjectTasks(token: String, projectId: String): Result<List<TodoistTask>> = runCatching {
        val tasks = mutableListOf<TodoistTask>()
        var cursor: String? = null
        do {
            val response = client.get("$BASE_URL/tasks") {
                bearerAuth(token)
                parameter("project_id", projectId)
                parameter("limit", PAGE_LIMIT)
                cursor?.let { parameter("cursor", it) }
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
            val page: TaskPage = response.body()
            tasks += page.results
            cursor = page.nextCursor
        } while (cursor != null)
        tasks
    }

    /**
     * Add a task using Todoist's quick-add parser, which extracts the due date
     * from natural language in the text (e.g. "Buy milk tomorrow 5pm"). This
     * mirrors the "+ Add task" box in the Todoist apps. Returns the created task.
     *
     * [requestId] goes out as `X-Request-Id` so Todoist can drop a retry of a request it
     * already applied (e.g. the response was lost when the connection dropped).
     */
    suspend fun quickAdd(token: String, text: String, requestId: String? = null): Result<TodoistTask> = runCatching {
        val response = client.post("$BASE_URL/tasks/quick") {
            bearerAuth(token)
            requestId?.let { header(REQUEST_ID_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody(QuickAddRequest(text = text.trim()))
        }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        response.body<TodoistTask>()
    }

    /** Move a task to a project, or to a section (which sets its project too). */
    suspend fun moveTask(token: String, taskId: String, move: MoveTaskRequest, requestId: String? = null): Result<Unit> =
        runCatching {
            val response = client.post("$BASE_URL/tasks/$taskId/move") {
                bearerAuth(token)
                requestId?.let { header(REQUEST_ID_HEADER, it) }
                contentType(ContentType.Application.Json)
                setBody(move)
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        }

    /** Change the fields set in [update]; the rest of the task is left alone. */
    suspend fun updateTask(token: String, taskId: String, update: UpdateTaskRequest, requestId: String? = null): Result<Unit> =
        runCatching {
            val response = client.post("$BASE_URL/tasks/$taskId") {
                bearerAuth(token)
                requestId?.let { header(REQUEST_ID_HEADER, it) }
                contentType(ContentType.Application.Json)
                setBody(update)
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        }

    /** Create a personal label. */
    suspend fun createLabel(token: String, name: String, requestId: String? = null): Result<Unit> = runCatching {
        val response = client.post("$BASE_URL/labels") {
            bearerAuth(token)
            requestId?.let { header(REQUEST_ID_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody(CreateLabelRequest(name = name))
        }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
    }

    /**
     * Everything the add form picks from: projects, sections, labels, collaborators of shared
     * projects and the user, in one full `POST /sync` (`sync_token=*`). Archived and deleted
     * items are filtered out by [Lookups].
     */
    /**
     * The account (its id, and [TodoistUser.autoReminder]: minutes before a timed task's due time
     * for the automatic reminder). Current Todoist apps don't save that reminder per task (the API
     * lists none), so [withAutoReminders] applies it to timed tasks with no saved reminder.
     */
    suspend fun getUser(token: String): Result<TodoistUser?> = runCatching {
        val response = client.submitForm(
            url = "$BASE_URL/sync",
            formParameters = parameters {
                append("sync_token", "*")
                append("resource_types", """["user"]""")
            },
        ) { bearerAuth(token) }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        response.body<SyncResponse>().user
    }

    suspend fun getLookups(token: String): Result<Lookups> = runCatching {
        val response = client.submitForm(
            url = "$BASE_URL/sync",
            formParameters = parameters {
                append("sync_token", "*")
                append("resource_types", LOOKUP_RESOURCE_TYPES)
            },
        ) { bearerAuth(token) }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        Lookups.from(response.body<SyncResponse>())
    }

    /**
     * Reschedule a task to [due] (null = no date) with a Sync `item_update` (see Reschedule.kt
     * for why not the REST update). [commandId] is the command's `uuid`: Todoist won't apply a
     * command with a uuid it has already applied, so a retry after a lost response is safe.
     */
    suspend fun rescheduleTask(token: String, taskId: String, due: TodoistDue?, commandId: String): Result<Unit> = runCatching {
        val commands = buildJsonArray {
            addJsonObject {
                put("type", "item_update")
                put("uuid", commandId)
                put("args", rescheduleArgs(taskId, due))
            }
        }
        val response = client.submitForm(
            url = "$BASE_URL/sync",
            formParameters = parameters { append("commands", commands.toString()) },
        ) { bearerAuth(token) }
        val body = response.bodyAsText()
        throwIfUnsuccessful(response.status, body)
        syncCommandError(json.parseToJsonElement(body).jsonObject, commandId)?.let { throw it }
    }

    /**
     * Apply the Edit task form's [edit] with one Sync request (see [editCommands]): new labels,
     * the move, then the update. Commands carry uuids derived from [actionId], so a resend after a
     * lost response is skipped. Fails with the first refused command (a refused new label is
     * ignored: it most likely exists already).
     */
    suspend fun editTask(token: String, taskId: String, edit: TaskEdit, actionId: String): Result<Unit> = runCatching {
        val commands = editCommands(taskId, edit, actionId)
        if (commands.isEmpty()) return@runCatching
        val response = client.submitForm(
            url = "$BASE_URL/sync",
            formParameters = parameters { append("commands", commandsJson(commands).toString()) },
        ) { bearerAuth(token) }
        val body = response.bodyAsText()
        throwIfUnsuccessful(response.status, body)
        editCommandsError(json.parseToJsonElement(body).jsonObject, commands)?.let { throw it }
    }

    /**
     * Complete ("close") a task. For a recurring task Todoist moves it to its next
     * occurrence instead of completing it for good. [requestId]: see [quickAdd].
     */
    suspend fun completeTask(token: String, taskId: String, requestId: String? = null): Result<Unit> = runCatching {
        val response = client.post("$BASE_URL/tasks/$taskId/close") {
            bearerAuth(token)
            requestId?.let { header(REQUEST_ID_HEADER, it) }
        }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
    }

    /**
     * All active reminders. A 403 here is not treated as a bad token: Todoist limits reminders
     * by plan, and that must never log the user out.
     */
    suspend fun getReminders(token: String): Result<List<TodoistReminder>> = runCatching {
        val reminders = mutableListOf<TodoistReminder>()
        var cursor: String? = null
        do {
            val response = client.get("$BASE_URL/reminders") {
                bearerAuth(token)
                cursor?.let { parameter("cursor", it) }
            }
            if (response.status == HttpStatusCode.Unauthorized) throw InvalidTokenException()
            if (!response.status.isSuccess()) {
                throw IllegalStateException("Todoist reminders HTTP ${response.status.value}: ${response.bodyAsText().take(300)}")
            }
            val page: ReminderPage = response.body()
            reminders += page.results
            cursor = page.nextCursor
        } while (cursor != null)
        reminders
    }

    /** A task's comments, oldest first, with their attachments; follows `next_cursor` like the others. */
    suspend fun getComments(token: String, taskId: String): Result<List<TodoistComment>> = runCatching {
        val comments = mutableListOf<TodoistComment>()
        var cursor: String? = null
        do {
            val response = client.get("$BASE_URL/comments") {
                bearerAuth(token)
                parameter("task_id", taskId)
                parameter("limit", PAGE_LIMIT)
                cursor?.let { parameter("cursor", it) }
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
            val page: CommentPage = response.body()
            comments += page.results
            cursor = page.nextCursor
        } while (cursor != null)
        comments
    }

    /** One task by id, or null if it no longer exists (deleted). Completed tasks come back `checked`. */
    suspend fun getTask(token: String, taskId: String): Result<TodoistTask?> = runCatching {
        val response = client.get("$BASE_URL/tasks/$taskId") { bearerAuth(token) }
        if (response.status == HttpStatusCode.NotFound) return@runCatching null
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
        response.body<TodoistTask>()
    }

    private fun throwIfUnsuccessful(status: HttpStatusCode, errorBody: String?) {
        if (status.isSuccess()) return
        if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) {
            throw InvalidTokenException()
        }
        throw TodoistHttpException(status.value, errorBody.orEmpty())
    }

    fun close() {
        client.close()
    }

    companion object {
        private const val BASE_URL = "https://api.todoist.com/api/v1"
        private const val REQUEST_ID_HEADER = "X-Request-Id"

        // "overdue | 30 days" == overdue tasks OR anything due within 30 days.
        private const val UPCOMING_QUERY = "overdue | 30 days"

        // the most `/tasks` returns per page (default 50)
        private const val PAGE_LIMIT = 200

        private const val LOOKUP_RESOURCE_TYPES = """["projects","sections","labels","collaborators","user"]"""
    }
}

/** Thrown when Todoist rejects the token (401/403) so the UI can re-prompt. */
internal class InvalidTokenException : Exception("Todoist rejected the API token.")

/** Any other non-2xx answer from Todoist; [status] tells retryable (5xx, 429) from refused (4xx). */
class TodoistHttpException(val status: Int, body: String) :
    IllegalStateException("Todoist HTTP $status: ${body.take(300)}")
