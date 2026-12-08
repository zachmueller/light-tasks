package com.zachmueller.tasks

import android.util.Log
import androidx.datastore.preferences.core.edit
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.SealedLightContext
import kotlinx.serialization.json.Json
import java.time.ZoneId
import kotlin.time.Duration.Companion.days

private const val TAG = "ReminderSync"

// absolute reminders on tasks outside the Upcoming fetch need one request each; keep it bounded
private const val MAX_EXTRA_TASK_FETCHES = 20

/**
 * Brings Tasks' reminder schedule and pins in line with Todoist's reminders. Ringing what comes
 * due is [ReminderDelivery]'s job.
 */
class ReminderSync(
    private val store: ReminderStore,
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

        // the automatic reminder isn't in the reminder list; if its setting can't be fetched, the last one is used
        val (autoMinutes, myUserId) = api.getUser(token).getOrNull()
            ?.let { user -> (user.autoReminder?.takeIf { it >= 0 } to user.id).also { store.setAutoReminder(it.first, it.second) } }
            ?: store.autoReminder()
            ?: (null to "")
        val all = withAutoReminders(reminders, tasksById.values, autoMinutes, myUserId)

        val planned = planReminderAlerts(all, tasksById, now, store.firedAlertIds(), zone)
        val changes = reconcileAlerts(planned, store.scheduledIds(), now)
        store.unschedule(changes.toCancel)
        // a late one (< 3 h) goes in at its past time: the next check rings it
        store.schedule(changes.toSchedule.map { it.alert.alertId })
        // snapshots for every planned alert, plus whatever pending snoozes already rely on
        store.putAlertTasks(planned.map { it.task }, replace = false)
        Log.d(TAG, "reminders=${reminders.size} auto=${all.size - reminders.size} (${autoMinutes ?: "off"} min) planned=${planned.size} scheduled+=${changes.toSchedule.size} cancelled=${changes.toCancel.size}")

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

const val SYNC_JOB_KEY = "sync-reminders"

/**
 * Fetch Upcoming, cache it, and re-plan reminders against it (from a background job). Returns the
 * tasks and when they were fetched, or null if Todoist couldn't be reached.
 */
internal suspend fun fetchAndPlanReminders(
    ctx: SealedLightContext,
    api: TodoistApi,
    token: String,
    store: ReminderStore,
): Pair<List<TodoistTask>, Long>? {
    val fetchedAt = System.currentTimeMillis()
    val tasks = api.getUpcomingTasks(token).getOrNull() ?: return null
    runCatching {
        ctx.dataStore.edit {
            it[TodoistPreferences.TASKS_JSON] = Json.encodeToString(tasks)
            // opening Tasks within a minute of this shows this copy without refetching
            it[TodoistPreferences.LAST_FETCH_MILLIS] = fetchedAt
        }
    }
    ReminderSync(store, api).sync(token, tasks).exceptionOrNull()?.let { Log.w(TAG, "background reminder sync failed", it) }
    return tasks to fetchedAt
}

/**
 * The periodic background sync ("Sync every"): send the offline queue, then fetch, re-plan and
 * ring like the reminder check (see [checkRemindersJob]).
 */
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
            val store = ReminderStore(ctx.dataStore)
            val fetched = fetchAndPlanReminders(ctx, api, token, store)
            if (fetched == null) {
                LightJobResult.Retry
            } else {
                runCatching { ReminderDelivery(store, ctx.notifications).deliverDue(fetched.first, fetched.second) }
                    .onFailure { Log.w(TAG, "background reminder delivery failed", it) }
                LightJobResult.Success(emptyMap(), null, null)
            }
        } finally {
            api.close()
        }
    }
}
