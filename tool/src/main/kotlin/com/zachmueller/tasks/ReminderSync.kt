package com.zachmueller.tasks

import android.util.Log
import androidx.datastore.preferences.core.edit
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightNotifications
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration.Companion.days

private const val TAG = "ReminderSync"

// absolute reminders on tasks outside the Upcoming fetch need one request each; keep it bounded
private const val MAX_EXTRA_TASK_FETCHES = 20

/** Brings the phone's scheduled alerts and pins in line with Todoist's reminders. */
class ReminderSync(
    private val store: ReminderStore,
    private val notifications: LightNotifications,
    private val api: TodoistApi,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    /**
     * [upcomingTasks] is the Upcoming fetch the caller just made (overdue + 30 days).
     * Fails only if reminders couldn't be fetched; alerts are then left as they were.
     */
    suspend fun sync(token: String, upcomingTasks: List<TodoistTask>): Result<Unit> = runCatching {
        val now = clock()
        val zone = zone()
        val reminders = api.getReminders(token).getOrThrow()
        val tasksById = upcomingTasks.associateBy { it.id }.toMutableMap()

        // absolute reminders can sit on tasks the Upcoming fetch doesn't include (e.g. no due
        // date); fetch those individually if they'd fire soon
        val horizon = now + 30.days.inWholeMilliseconds
        reminders
            .filter { it.type == "absolute" && it.taskId !in tasksById }
            .filter { r -> reminderFireTime(r, null, zone)?.let { it in (now - LATE_REMINDER_WINDOW.inWholeMilliseconds)..horizon } == true }
            .map { it.taskId }.distinct().take(MAX_EXTRA_TASK_FETCHES)
            .forEach { id -> api.getTask(token, id).getOrNull()?.let { tasksById[id] = it } }

        val planned = planReminderAlerts(reminders, tasksById, now, store.firedAlertIds(), zone)
        val scheduled = notifications.scheduledAlertIds.value
        val changes = reconcileAlerts(planned, scheduled, now)
        changes.toCancel.forEach(notifications::cancel)
        changes.toSchedule.forEach { (alert, task) ->
            notifications.schedule(
                id = alert.alertId,
                triggerAtMillis = alert.fireAtMillis,
                title = plainText(taskTitle(task.content)),
                text = task.due?.let { formatDueDetail(it, LocalDate.now(zone), zone) }?.let { "Due $it" } ?: "Reminder",
            )
        }
        // snapshots for every planned alert, plus whatever pending snoozes already rely on
        store.putAlertTasks(planned.map { it.task }, replace = false)
        Log.d(TAG, "reminders=${reminders.size} planned=${planned.size} scheduled+=${changes.toSchedule.size} cancelled=${changes.toCancel.size}")

        prunePins(token, tasksById)
    }

    /**
     * Drop pins whose task was completed or deleted elsewhere, or moved on from the date its
     * reminder fired for (a repeating task completed elsewhere stays open, at its next date);
     * refresh the rest.
     */
    private suspend fun prunePins(token: String, known: Map<String, TodoistTask>) {
        val pins = store.currentPins()
        if (pins.isEmpty()) return
        val zone = zone()
        val latest = mutableMapOf<String, TodoistTask>()
        val gone = mutableSetOf<String>()
        pins.forEach { pin ->
            val task = known[pin.taskId] ?: api.getTask(token, pin.taskId).getOrElse { return@forEach }
            if (task != null && !task.checked && !occurrencePassed(pin.firedDue, task, zone)) {
                latest[pin.taskId] = task
            } else {
                gone += pin.taskId
            }
        }
        store.refreshPins(latest, gone)
    }
}

/**
 * Raised from [ToolEntryPoint.onAlert]. That callback gets no context, so it can't pin or buzz;
 * the home screen listens for this and does both while it's on screen.
 */
object ReminderAlertSignal {
    private val _fired = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val fired: SharedFlow<String> = _fired.asSharedFlow()

    fun raise(alertId: String) {
        _fired.tryEmit(alertId)
    }
}

const val SYNC_JOB_KEY = "sync-reminders"

/** The periodic background sync: send the offline queue, refresh the Upcoming cache and re-plan reminder alerts. */
@LightJob(SYNC_JOB_KEY)
val syncRemindersJob: LightJobHandler = { ctx, _ ->
    val token = TokenStore(ctx.dataStore).read()
    if (token.isNullOrBlank()) {
        LightJobResult.Success(emptyMap(), null, "no token")
    } else {
        val api = TodoistApi()
        try {
            // send what was queued offline first, so the fetch reflects it
            OfflineSync.flush(PendingActionStore(ctx.dataStore), api, token)
            val fetchedAt = System.currentTimeMillis()
            val tasks = api.getUpcomingTasks(token).getOrNull()
            if (tasks == null) {
                LightJobResult.Retry
            } else {
                runCatching {
                    ctx.dataStore.edit {
                        it[TodoistPreferences.TASKS_JSON] = Json.encodeToString(tasks)
                        // opening Tasks within a minute of this shows this copy without refetching
                        it[TodoistPreferences.LAST_FETCH_MILLIS] = fetchedAt
                    }
                }
                val synced = ReminderSync(ReminderStore(ctx.dataStore), ctx.notifications, api).sync(token, tasks)
                synced.exceptionOrNull()?.let { Log.w(TAG, "background reminder sync failed", it) }
                LightJobResult.Success(emptyMap(), null, null)
            }
        } finally {
            api.close()
        }
    }
}
