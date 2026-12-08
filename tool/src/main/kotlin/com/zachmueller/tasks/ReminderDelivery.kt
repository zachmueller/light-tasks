package com.zachmueller.tasks

import android.Manifest
import android.annotation.SuppressLint
import android.util.Log
import com.thelightphone.sdk.LightJob
import com.thelightphone.sdk.LightJobHandler
import com.thelightphone.sdk.LightJobResult
import com.thelightphone.sdk.LightNotifications
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.getOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.ZoneId

/*
 * Ringing reminders, Light's Phone tool style: when one comes due the phone plays its
 * notification sound (following its ring/vibrate/silent mode) and Tasks gets an asterisk in the
 * tool list. Nothing opens. The asterisk is LightOS marking a tool that has a notification up;
 * Tasks clears it whenever Tasks is on screen.
 *
 * SDK alerts aren't used: each one makes LightOS wake the screen and bring Tasks forward, with no
 * opt-out. Instead reminders sit on Tasks' own schedule ([ReminderStore.scheduledIds]) and are
 * checked by the background job (every 15 min by default) and, while Tasks is open, every minute.
 */

private const val TAG = "ReminderDelivery"

/** Pins and rings the reminders on Tasks' schedule that have come due. */
class ReminderDelivery(
    private val store: ReminderStore,
    private val notifications: LightNotifications,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    /**
     * Pin every scheduled reminder whose time has come, and ring if one is fresh (see
     * [shouldRing]). [known] is the latest task list, fetched at [knownFetchedAt], to skip
     * reminders for tasks done elsewhere since. Returns the pins added.
     */
    suspend fun deliverDue(known: List<TodoistTask>?, knownFetchedAt: Long): List<Pin> = lock.withLock {
        moveSdkAlerts()
        val now = clock()
        val due = store.takeDue(now)
        if (due.isEmpty()) return@withLock emptyList()
        val alreadyPinned = store.currentPins().map { it.taskId }.toSet()
        val known = known.orEmpty().associateBy { it.id }
        val newPins = pinsForFired(due, known, knownFetchedAt, store.alertTasks(), zone())
        store.addPins(newPins)
        store.markFired(due.map { it.alertId }, now)
        val rings = shouldRing(newPins, alreadyPinned, now)
        if (rings) ring(newPins.filter { it.taskId !in alreadyPinned })
        Log.d(TAG, "due=${due.size} pinned=${newPins.size} rang=$rings")
        newPins
    }

    // the alerts capability (which the SDK's post requires otherwise) is gone; POST_NOTIFICATIONS
    // is declared on its own and checked here
    @SuppressLint("MissingPermission")
    private fun ring(rung: List<Pin>) {
        if (!notifications.canPostNotifications()) {
            Log.i(TAG, "can't ring: notifications aren't allowed")
            return
        }
        val (title, text) = reminderNotificationText(rung)
        runCatching { notifications.post(title, text) }.onFailure { Log.w(TAG, "couldn't ring", it) }
    }

    /**
     * Builds before this one scheduled SDK alerts. Move any still waiting (snoozes included) onto
     * Tasks' own schedule and drop them, so LightOS never brings Tasks forward for one.
     */
    private suspend fun moveSdkAlerts() {
        val left = notifications.scheduledAlertIds.value
        if (left.isEmpty()) return
        store.schedule(left.filter { ReminderAlert.parse(it) != null })
        left.forEach(notifications::cancel)
        Log.i(TAG, "moved ${left.size} SDK alert(s) onto the schedule")
    }

    private companion object {
        // the background jobs and the open screen run in one process: one delivery at a time
        val lock = Mutex()
    }
}

/**
 * Whether Tasks is on screen. While it is, reminders are checked every minute, and any asterisk
 * is cleared: a reminder that rings while Tasks is open leaves none behind once you leave.
 */
object TasksOnScreen {
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private val opens = OpenTracker()

    /** See [OpenTracker.reopened]. */
    val reopened: Flow<Unit> get() = opens.reopened

    /** See [OpenTracker.steppingOut]: call it right before `editText` or a permission launch. */
    fun steppingOut() = opens.steppingOut()

    fun shown(context: SealedLightContext) {
        opens.shown()
        _visible.value = true
        clearAsterisk(context)
    }

    fun left(context: SealedLightContext) {
        opens.left()
        _visible.value = false
        clearAsterisk(context)
    }

    private fun clearAsterisk(context: SealedLightContext) {
        runCatching { context.notifications.cancel() }.onFailure { Log.w(TAG, "couldn't clear the notification", it) }
    }
}

/** Every Tasks screen: reports itself to [TasksOnScreen]. */
abstract class TasksScreen<R, VM : LightViewModel<R>>(sealedActivity: SealedLightActivity) :
    LightScreen<R, VM>(sealedActivity) {
    override fun willShow() {
        super.willShow()
        TasksOnScreen.shown(lightContext)
    }

    override fun onAppPause() {
        super.onAppPause()
        TasksOnScreen.left(lightContext)
    }
}

/** [TasksScreen] without a view model. */
abstract class SimpleTasksScreen<R>(sealedActivity: SealedLightActivity) : SimpleLightScreen<R>(sealedActivity) {
    override fun willShow() {
        super.willShow()
        TasksOnScreen.shown(lightContext)
    }

    override fun onAppPause() {
        super.onAppPause()
        TasksOnScreen.left(lightContext)
    }
}

/** Whether reminders can ring, as LightOS reports it. */
enum class RingPermission { Allowed, NotAllowed, BlockedByLightOs, Unknown }

suspend fun ringPermission(): RingPermission =
    when (checkPermission(Manifest.permission.POST_NOTIFICATIONS).getOrNull()?.permissionResult) {
        LightServiceMethod.GetPermission.Result.Granted -> RingPermission.Allowed
        LightServiceMethod.GetPermission.Result.Denied -> RingPermission.NotAllowed
        // LightOS 592 did this; asking then shows a "Not allowed" page you can't leave
        LightServiceMethod.GetPermission.Result.BlockedByServer -> RingPermission.BlockedByLightOs
        else -> RingPermission.Unknown
    }

const val CHECK_JOB_KEY = "check-reminders"

/**
 * The periodic reminder check ("Check reminders every"): fetch tasks and reminders (so reminders
 * and timed tasks added elsewhere are seen), re-plan, then ring and pin what has come due.
 * Offline, it rings from the last fetch's list. Sending the offline queue is the sync job's.
 */
@LightJob(CHECK_JOB_KEY)
val checkRemindersJob: LightJobHandler = { ctx, _ ->
    val store = ReminderStore(ctx.dataStore)
    val token = TokenStore(ctx.dataStore).read()
    val api = TodoistApi()
    try {
        val fetched = token?.takeIf { it.isNotBlank() }?.let { fetchAndPlanReminders(ctx, api, it, store) }
        val (tasks, fetchedAt) = fetched ?: run {
            val prefs = ctx.dataStore.data.first()
            val cached = prefs[TodoistPreferences.TASKS_JSON]?.let { raw ->
                runCatching { Json { ignoreUnknownKeys = true }.decodeFromString<List<TodoistTask>>(raw) }.getOrNull()
            }
            cached to (prefs[TodoistPreferences.LAST_FETCH_MILLIS] ?: 0L)
        }
        ReminderDelivery(store, ctx.notifications).deliverDue(tasks, fetchedAt)
    } finally {
        api.close()
    }
    LightJobResult.Success(emptyMap(), null, null)
}

/**
 * Tells Tasks being opened again apart from Tasks coming back from a trip it sent the user on
 * itself (the keyboard app, a LightOS permission page). Main thread only.
 */
class OpenTracker {
    // counts the reopens, so each one is a new value
    private val opens = MutableStateFlow(0)
    private var onScreen = false
    private var everShown = false
    private var steppedOut = false

    /**
     * Each time the user comes back to Tasks after leaving it (another tool, the home button, the
     * screen going off), from when it's collected. Coming back from [steppingOut] doesn't count.
     */
    val reopened: Flow<Unit> = opens.drop(1).map { }

    /** Tasks is about to send the user to the keyboard app or a permission page. */
    fun steppingOut() {
        steppedOut = true
    }

    fun shown() {
        if (!onScreen && everShown && !steppedOut) opens.value++
        onScreen = true
        everShown = true
        // also when Tasks never left: the SDK's own keyboard, used when there's no keyboard app
        steppedOut = false
    }

    fun left() {
        onScreen = false
    }
}
