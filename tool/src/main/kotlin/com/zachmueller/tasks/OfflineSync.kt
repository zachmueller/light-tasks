package com.zachmueller.tasks

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.ZoneId

private const val TAG = "OfflineSync"

/** The offline queue, kept in the tool's shared DataStore so it survives restarts. */
class PendingActionStore(private val dataStore: DataStore<Preferences>) {
    private val json = Json { ignoreUnknownKeys = true }

    val actions: Flow<List<PendingAction>> = dataStore.data.map { decode(it[PENDING_JSON]) }

    suspend fun current(): List<PendingAction> = actions.first()

    suspend fun add(action: PendingAction) = edit { it + action }

    suspend fun remove(id: String) = edit { list -> list.filterNot { it.id == id } }

    /** UNDO: forget a queued completion of [taskId]. */
    suspend fun removeCompletion(taskId: String) =
        edit { list -> list.filterNot { it is PendingAction.Complete && it.task.id == taskId } }

    /** Record how far sending add [id] got. */
    suspend fun setAddProgress(id: String, progress: AddProgress) = edit { list ->
        list.map { if (it is PendingAction.Add && it.id == id) it.copy(progress = progress) else it }
    }

    /** Mark an add as turned down by Todoist ([failure]), or clear that for RETRY (null). */
    suspend fun setAddFailure(id: String, failure: String?) = edit { list ->
        list.map { if (it is PendingAction.Add && it.id == id) it.copy(failure = failure) else it }
    }

    private suspend fun edit(transform: (List<PendingAction>) -> List<PendingAction>) {
        dataStore.edit { prefs -> prefs[PENDING_JSON] = json.encodeToString(transform(decode(prefs[PENDING_JSON]))) }
    }

    private fun decode(raw: String?): List<PendingAction> =
        raw?.let { runCatching { json.decodeFromString<List<PendingAction>>(it) }.getOrNull() }.orEmpty()

    private companion object {
        val PENDING_JSON = stringPreferencesKey("pending_actions_json")
    }
}

/** Sends the queue to Todoist. Shared by the home screen and the background jobs. */
object OfflineSync {
    // the screen and a background job run in the same process; one flush at a time means an
    // action is never sent twice by two of them at once
    private val lock = Mutex()

    /** [onSent] runs for each accepted action just before it leaves the queue. */
    suspend fun flush(
        store: PendingActionStore,
        api: TodoistApi,
        token: String,
        onSent: (PendingAction) -> Unit = {},
    ): FlushResult = lock.withLock {
        flushPendingActions(
            load = store::current,
            send = { action -> send(store, api, token, action) },
            onSent = {
                onSent(it)
                store.remove(it.id)
            },
            onRejected = { action, error ->
                Log.w(TAG, "Todoist refused queued ${action::class.simpleName}", error)
                when (action) {
                    // keep the typed text: the user can retry or remove it
                    is PendingAction.Add -> {
                        // progress was saved during the send, so re-read it
                        val created = store.current().any { it is PendingAction.Add && it.id == action.id && it.progress != null }
                        store.setAddFailure(action.id, rejectionMessage(error, created))
                    }
                    // the next fetch shows the task where Todoist has it
                    is PendingAction.Reschedule, is PendingAction.Edit, is PendingAction.Complete -> store.remove(action.id)
                }
            },
        ).also { result ->
            Log.d(TAG, "flush sent=${result.sent.size} rejected=${result.rejected.size} stoppedBy=${result.stoppedBy}")
        }
    }

    private suspend fun send(store: PendingActionStore, api: TodoistApi, token: String, action: PendingAction): Result<Unit> =
        when (action) {
            is PendingAction.Add -> sendAdd(action, ApiAddTaskOps(api, token), ZoneId.systemDefault()) { progress ->
                store.setAddProgress(action.id, progress)
            }
            // the action id is the command's uuid: Todoist skips a retry of one that went through
            is PendingAction.Reschedule -> api.rescheduleTask(token, action.task.id, action.due, commandId = action.id)
            // each command's uuid comes from the action id, so a resend is skipped too
            is PendingAction.Edit -> api.editTask(token, action.task.id, action.edit, actionId = action.id)
            // a task deleted (or already closed for good) elsewhere is as done as it gets
            is PendingAction.Complete -> api.completeTask(token, action.task.id, requestId = action.id)
                .recoverCatching { if (it is TodoistHttpException && it.status == 404) Unit else throw it }
        }
}

private class ApiAddTaskOps(private val api: TodoistApi, private val token: String) : AddTaskOps {
    override suspend fun quickAdd(text: String, requestId: String) = api.quickAdd(token, text, requestId)
    override suspend fun createLabel(name: String, requestId: String) = api.createLabel(token, name, requestId)
    override suspend fun move(taskId: String, move: MoveTaskRequest, requestId: String) =
        api.moveTask(token, taskId, move, requestId)
    override suspend fun update(taskId: String, update: UpdateTaskRequest, requestId: String) =
        api.updateTask(token, taskId, update, requestId)
}

const val FLUSH_JOB_KEY = "flush-queue"

/**
 * Sends the queue in the background, so it gets through even if Tasks is closed while
 * offline (or during a completion's undo window). Enqueued (once, replacing any earlier one) whenever something is queued; WorkManager
 * retries it with backoff until the queue is through.
 */
@LightJob(FLUSH_JOB_KEY)
val flushQueueJob: LightJobHandler = { ctx, _ ->
    val token = TokenStore(ctx.dataStore).read()
    val store = PendingActionStore(ctx.dataStore)
    when {
        // the home screen asks for a token; the queue goes once one is entered
        token.isNullOrBlank() -> LightJobResult.Success(emptyMap(), null, "no token")
        store.current().none { it.sendable } -> LightJobResult.Success(emptyMap(), null, "nothing queued")
        else -> {
            // a completion still in its undo window: wait it out (a few seconds), so it goes
            // even if Tasks is closed before the screen sends it
            holdEndsAt(store.current(), System.currentTimeMillis())?.let { end ->
                delay((end - System.currentTimeMillis()).coerceIn(0, COMPLETE_UNDO_WINDOW.inWholeMilliseconds))
            }
            val api = TodoistApi()
            try {
                when (OfflineSync.flush(store, api, token).stoppedBy) {
                    SendFailure.Transient -> LightJobResult.Retry
                    // the home screen re-prompts on its next refresh, then sends the rest
                    SendFailure.TokenRejected -> LightJobResult.Success(emptyMap(), null, "token rejected")
                    else -> LightJobResult.Success(emptyMap(), null, null)
                }
            } finally {
                api.close()
            }
        }
    }
}
