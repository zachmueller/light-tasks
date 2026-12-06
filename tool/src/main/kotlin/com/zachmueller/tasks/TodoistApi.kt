package com.zachmueller.tasks

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/**
 * Thin wrapper over the Todoist REST API v1. Uses the bundled Ktor + OkHttp
 * stack (re-exported by `:sdk:client`) exactly like the `weather` example's
 * `WeatherApi`. All hosts are HTTPS; the token is passed as a bearer header.
 *
 * The old `/rest/v2` surface is deprecated (returns HTTP 410), so everything
 * targets `/api/v1`.
 */
class TodoistApi {
    private val json = Json { ignoreUnknownKeys = true }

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
     * Add a task using Todoist's quick-add parser, which extracts the due date
     * from natural language in the text (e.g. "Buy milk tomorrow 5pm"). This
     * mirrors the "+ Add task" box in the Todoist apps.
     *
     * [requestId] goes out as `X-Request-Id` so Todoist can drop a retry of a request it
     * already applied (e.g. the response was lost when the connection dropped).
     */
    suspend fun quickAdd(token: String, text: String, requestId: String? = null): Result<Unit> = runCatching {
        val response = client.post("$BASE_URL/tasks/quick") {
            bearerAuth(token)
            requestId?.let { header(REQUEST_ID_HEADER, it) }
            contentType(ContentType.Application.Json)
            setBody(QuickAddRequest(text = text.trim()))
        }
        throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
    }

    /** All of the user's projects (id → name is all the tool needs). Paginated like tasks. */
    suspend fun getProjects(token: String): Result<List<TodoistProject>> = runCatching {
        val projects = mutableListOf<TodoistProject>()
        var cursor: String? = null
        do {
            val response = client.get("$BASE_URL/projects") {
                bearerAuth(token)
                cursor?.let { parameter("cursor", it) }
            }
            throwIfUnsuccessful(response.status, response.bodyAsText().takeIf { !response.status.isSuccess() })
            val page: ProjectPage = response.body()
            projects += page.results
            cursor = page.nextCursor
        } while (cursor != null)
        projects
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
    }
}

/** Thrown when Todoist rejects the token (401/403) so the UI can re-prompt. */
internal class InvalidTokenException : Exception("Todoist rejected the API token.")

/** Any other non-2xx answer from Todoist; [status] tells retryable (5xx, 429) from refused (4xx). */
class TodoistHttpException(val status: Int, body: String) :
    IllegalStateException("Todoist HTTP $status: ${body.take(300)}")
