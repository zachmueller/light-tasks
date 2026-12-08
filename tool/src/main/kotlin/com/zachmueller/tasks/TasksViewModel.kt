package com.zachmueller.tasks

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightNotifications
import com.thelightphone.sdk.LightVibrationUsage
import com.thelightphone.sdk.LightVibrationWaveform
import com.thelightphone.sdk.LightVibrator
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.vibrationAmplitudesOf
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** What the home screen is showing. */
sealed class TasksMode {
    /** No usable token: the token editor is open over this, or reopens once the error is dismissed. */
    data object TokenInput : TasksMode()

    /** Fetching with nothing cached to show yet. */
    data object Loading : TasksMode()

    /** The Upcoming view: the REMINDERS section (if any pins) then the day sections. */
    data class Upcoming(val sections: List<UpcomingSection>) : TasksMode()
}

data class TasksUiState(
    val mode: TasksMode = TasksMode.Loading,
    val refreshing: Boolean = false,
    val errorModal: String? = null,
    /** Project id → name, for the detail screen. May be empty if projects couldn't be fetched. */
    val projectNames: Map<String, String> = emptyMap(),
    /** What the add form picks from: the last fetch, cached (empty until one has worked). */
    val lookups: Lookups = Lookups(),
    /** Task ids currently pinned by a fired reminder (their detail screen offers SNOOZE/DISMISS). */
    val pinnedTaskIds: Set<String> = emptySet(),
    /** The last try to reach Todoist failed for lack of a connection (or the phone reports none). */
    val offline: Boolean = false,
    /** Queued adds, edits, reschedules and completes still to send (rejected adds excluded). */
    val toSync: Int = 0,
)

/** A text editor the screen should open (via `editText`) on the view model's behalf. */
sealed class TextInputRequest {
    data object Token : TextInputRequest()
}

internal const val TOKEN_ERROR_MESSAGE =
    "That token was rejected. Get a fresh one from Todoist → Settings → Integrations → Developer."
internal const val EMPTY_TOKEN_MESSAGE = "Please enter your Todoist API token."

private const val TAG = "TasksViewModel"

// how far ahead Upcoming reaches (its filter is "overdue | 30 days")
private const val UPCOMING_DAYS = 30L

/**
 * Opening Tasks, or coming back to Upcoming, within this of the last fetch (this screen's or the
 * background sync's) doesn't fetch again. Adding, completing, editing etc. always do.
 */
internal val REFRESH_THROTTLE = 1.minutes

/**
 * Whether showing Upcoming at [nowMillis] should fetch: yes unless the last fetch
 * ([lastFetchMillis], null if none is recorded) is under [REFRESH_THROTTLE] old. [mustCheck]
 * (something waits to be sent, or a pin needs checking) always fetches.
 */
internal fun refreshDueOnShow(nowMillis: Long, lastFetchMillis: Long?, mustCheck: Boolean): Boolean {
    if (mustCheck || lastFetchMillis == null) return true
    // a clock set back makes the age negative: fetch rather than trust it
    return nowMillis - lastFetchMillis !in 0..<REFRESH_THROTTLE.inWholeMilliseconds
}

// a pin only buzzes if its alert is this fresh; catching up on old ones when Tasks opens is silent
private val BUZZ_FRESHNESS = 2.minutes

// a firm double buzz; Alarm usage so it vibrates with the screen off
private val REMINDER_BUZZ = LightVibrationWaveform(
    durations = listOf(400.milliseconds, 200.milliseconds, 400.milliseconds),
    amplitudes = vibrationAmplitudesOf(255, 0, 255),
)

class TasksViewModel(
    private val dataStore: DataStore<Preferences>,
    private val notifications: LightNotifications,
    private val vibrator: LightVibrator,
    /** Whether the phone has a connection; the current state first, then each change. */
    private val networkConnected: Flow<Boolean> = emptyFlow(),
    /** Enqueue the background flush job, so the queue gets sent even if Tasks is closed. */
    private val scheduleBackgroundFlush: () -> Unit = {},
    private val api: TodoistApi = TodoistApi(),
    private val today: () -> LocalDate = LocalDate::now,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : LightViewModel<Unit>() {
    private val json = Json { ignoreUnknownKeys = true }
    private val store = ReminderStore(dataStore)
    private val queue = PendingActionStore(dataStore)
    private val tokens = TokenStore(dataStore)
    private val reminderSync = ReminderSync(store, notifications, api, clock, zone)

    private val _uiState = MutableStateFlow(TasksUiState())
    val uiState: StateFlow<TasksUiState> = _uiState.asStateFlow()

    // conflated, so a request made while the screen is away (e.g. under the editor) isn't lost
    private val _inputRequests = Channel<TextInputRequest>(Channel.CONFLATED)
    val inputRequests: Flow<TextInputRequest> = _inputRequests.receiveAsFlow()

    private var token: String? = null
    private var refreshJob: Job? = null
    // something was queued while a refresh ran (possibly past its flush): run another after it
    private var refreshAgain = false

    // what the list is built from; null until something (cache or network) has loaded
    private var tasks: List<TodoistTask>? = null
    // when the fetch behind [tasks] was made (0: unknown), to tell if the background sync's is newer
    private var tasksFetchedAt = 0L
    // new pins that no fetch has checked yet (completed or moved on elsewhere since they fired)
    private var pinsToCheck = false
    private var pins: List<Pin> = emptyList()
    private var pending: List<PendingAction> = emptyList()
    // completions taken back with UNDO: leaving the queue doesn't mean they were sent
    private val undone = mutableSetOf<String>()

    // fired alerts are handled only while this screen shows (see handleFiredAlerts)
    private var screenVisible = false
    // when onAlert last signalled; a late reminder fires with an old time but should still buzz
    private var lastSignalMillis = 0L
    private val firedAlertsLock = Mutex()

    // editor to reopen once the error modal over it is dismissed
    private var reopenOnDismiss: TextInputRequest? = null

    // the first onScreenShow follows init's load, and returning from the editor shows the
    // screen again: neither should trigger another fetch
    private var skipRefreshOnNextScreenShow = true

    init {
        viewModelScope.launch { loadStoredState() }
        viewModelScope.launch {
            store.pins.collect {
                pins = it
                render()
            }
        }
        viewModelScope.launch {
            queue.actions.collect { latest ->
                // whoever sent them (this screen's flush or the background job, which may get
                // there first): a sent completion leaves the list now, not after the next fetch,
                // so the row never shows un-struck in between; a sent reschedule or edit sticks
                val left = completingIds(pending) - completingIds(latest)
                val sent = left - undone
                undone -= left
                val latestIds = latest.map { it.id }.toSet()
                // reschedules and edits that left the queue keep showing until the next fetch has them
                val changed = pending.filter { it.changesTask && it.id !in latestIds }
                if (sent.isNotEmpty()) tasks = tasks?.filterNot { it.id in sent }
                if (changed.isNotEmpty()) tasks = tasks?.let { withPendingChanges(it, changed, zone()) }
                pending = latest
                _uiState.update { state -> state.copy(toSync = latest.count { action -> action.sendable }) }
                render()
            }
        }
        viewModelScope.launch {
            var first = true
            networkConnected.collect { connected ->
                if (!connected) {
                    _uiState.update { it.copy(offline = true) }
                } else if (!first && token != null && _uiState.value.mode is TasksMode.Upcoming) {
                    // back online: send the queue and catch up (this also clears "offline")
                    refresh(showLoading = false)
                }
                first = false
            }
        }
        viewModelScope.launch {
            ReminderAlertSignal.fired.collect {
                lastSignalMillis = clock()
                if (screenVisible) handleFiredAlerts()
            }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        screenVisible = true
        viewModelScope.launch { handleFiredAlerts() }
        if (skipRefreshOnNextScreenShow) {
            skipRefreshOnNextScreenShow = false
            return
        }
        if (_uiState.value.mode is TasksMode.Upcoming) viewModelScope.launch { refreshUnlessFresh() }
    }

    /**
     * Opening Tasks or coming back to Upcoming: fetch, unless the last fetch is under
     * [REFRESH_THROTTLE] old and nothing waits to be sent. If that fetch was the background
     * sync's, its copy is shown instead.
     */
    private suspend fun refreshUnlessFresh() {
        if (token == null) return
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        val lastFetch = prefs?.get(TodoistPreferences.LAST_FETCH_MILLIS)
        val unsent = runCatching { queue.current() }.getOrDefault(emptyList()).any { it.sendable }
        if (refreshDueOnShow(clock(), lastFetch, mustCheck = unsent || pinsToCheck)) {
            return refresh(showLoading = false)
        }
        if (lastFetch != null && lastFetch > tasksFetchedAt) {
            prefs[TodoistPreferences.TASKS_JSON]?.let(::decodeTasks)?.let {
                tasksFetchedAt = lastFetch
                showTasks(it)
            }
        }
        Log.d(TAG, "not refreshing: last fetch ${(clock() - (lastFetch ?: 0)) / 1000}s ago")
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        screenVisible = false
    }

    private suspend fun loadStoredState() {
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        token = tokens.read()
        if (token == null) {
            askForToken()
            return
        }
        val cachedLookups = prefs?.get(TodoistPreferences.LOOKUPS_JSON)?.let(::decodeLookups)
        if (cachedLookups != null) {
            _uiState.update { it.copy(lookups = cachedLookups, projectNames = cachedLookups.projectNames) }
        } else {
            // cached before the add form existed
            val cachedProjects = prefs?.get(TodoistPreferences.PROJECT_NAMES_JSON)?.let(::decodeProjectNames)
            if (cachedProjects != null) _uiState.update { it.copy(projectNames = cachedProjects) }
        }
        // show cached tasks immediately (works offline), then refresh over them
        val cached = prefs?.get(TodoistPreferences.TASKS_JSON)?.let(::decodeTasks)
        if (cached != null) {
            tasksFetchedAt = prefs[TodoistPreferences.LAST_FETCH_MILLIS] ?: 0L
            showTasks(cached)
            refreshUnlessFresh()
        } else {
            refresh(showLoading = true)
        }
    }

    fun submitToken(raw: String) {
        val value = raw.trim()
        if (value.isEmpty()) {
            showError(EMPTY_TOKEN_MESSAGE, reopen = TextInputRequest.Token)
            return
        }
        token = value
        viewModelScope.launch {
            persistToken(value)
            refresh(showLoading = true)
        }
    }

    /** Settings changed the token: pick it up and refetch everything with it. */
    fun onTokenChanged() {
        viewModelScope.launch {
            token = tokens.read()
            refreshJob?.cancel()
            refresh(showLoading = true)
        }
    }

    /** Queue the add form's task (it shows under NOT SYNCED) and send it now if Todoist is reachable. */
    fun submitDraft(draft: TaskDraft) {
        val text = draft.title.trim()
        if (text.isEmpty()) return
        if (token == null) return askForToken()
        viewModelScope.launch {
            queue.add(
                PendingAction.Add(
                    id = newId(),
                    text = text,
                    createdAtMillis = clock(),
                    draft = draft.copy(title = text).takeIf { it.hasPicks },
                ),
            )
            syncQueue()
        }
    }

    /** What the detail screen did with [task]. */
    fun onDetailResult(task: TodoistTask, result: TaskDetailResult) {
        viewModelScope.launch {
            when (result) {
                TaskDetailResult.Completed -> {
                    // shown struck through until Todoist has it
                    if (pending.none { it is PendingAction.Complete && it.task.id == task.id }) {
                        queue.add(PendingAction.Complete(id = newId(), task = task, createdAtMillis = clock()))
                    }
                    store.removePin(task.id)
                    syncQueue()
                }
                TaskDetailResult.CompletedFromList -> completeWithUndoWindow(task)
                is TaskDetailResult.Rescheduled -> {
                    val due = result.date?.let { rescheduledDue(task.due, it, zone()) }
                    queue.add(PendingAction.Reschedule(id = newId(), task = task, due = due, createdAtMillis = clock()))
                    // moved on, like a dismiss; Todoist re-times its relative reminders
                    store.removePin(task.id)
                    syncQueue()
                }
                TaskDetailResult.UndoComplete -> {
                    undone += task.id
                    queue.removeCompletion(task.id)
                }
                TaskDetailResult.Dismissed -> store.removePin(task.id)
                is TaskDetailResult.Snoozed -> snooze(task, result.untilMillis)
            }
        }
    }

    /**
     * The Edit task form's changes to [task]: queued (shown at once), and sent now if Todoist is
     * reachable. A new due date drops a pin, as Reschedule does; other changes keep it.
     */
    fun onTaskEdited(task: TodoistTask, edit: TaskEdit) {
        if (edit.isEmpty) return
        viewModelScope.launch {
            queue.add(PendingAction.Edit(id = newId(), task = task, edit = edit, createdAtMillis = clock()))
            if (edit.due != null) store.removePin(task.id)
            syncQueue()
        }
    }

    /**
     * A row's circle: queued straight away (struck through, ●) but held for the undo window, in
     * which tapping ● again takes it back. Its pin stays until then, so an undone tap costs nothing.
     */
    private suspend fun completeWithUndoWindow(task: TodoistTask) {
        if (pending.any { it is PendingAction.Complete && it.task.id == task.id }) return
        val now = clock()
        queue.add(
            PendingAction.Complete(
                id = newId(),
                task = task,
                createdAtMillis = now,
                holdUntilMillis = now + COMPLETE_UNDO_WINDOW.inWholeMilliseconds,
            ),
        )
        // the background job waits out the window, in case Tasks closes before it ends
        runCatching(scheduleBackgroundFlush).onFailure { Log.w(TAG, "could not schedule background flush", it) }
        viewModelScope.launch {
            delay(COMPLETE_UNDO_WINDOW)
            if (queue.current().any { it is PendingAction.Complete && it.task.id == task.id }) store.removePin(task.id)
            refresh(showLoading = false, again = true)
        }
    }

    /** What the NOT SYNCED screen did with [add]. */
    fun onPendingAddResult(add: PendingAction.Add, result: PendingAddResult) {
        viewModelScope.launch {
            when (result) {
                PendingAddResult.Removed -> queue.remove(add.id)
                PendingAddResult.Retry -> {
                    queue.setAddFailure(add.id, failure = null)
                    syncQueue()
                }
            }
        }
    }

    /** Something was queued: send it now, and in the background in case Tasks closes first. */
    private fun syncQueue() {
        runCatching(scheduleBackgroundFlush).onFailure { Log.w(TAG, "could not schedule background flush", it) }
        refresh(showLoading = false, again = true)
    }

    private suspend fun snooze(task: TodoistTask, untilMillis: Long) {
        val alert = ReminderAlert.Snooze(task.id, untilMillis, alertDue(task))
        store.putAlertTasks(listOf(task), replace = false)
        runCatching {
            notifications.schedule(
                id = alert.alertId,
                triggerAtMillis = untilMillis,
                title = plainText(taskTitle(task.content)),
                text = "Snoozed reminder",
            )
        }.onFailure { Log.e(TAG, "could not schedule snooze", it) }
        store.removePin(task.id)
    }

    fun dismissError() {
        _uiState.update { it.copy(errorModal = null) }
        reopenOnDismiss?.let {
            reopenOnDismiss = null
            requestInput(it)
        }
    }

    /**
     * Pin the tasks of every alert that has fired, buzz once, and cancel the alerts (which also
     * stops LightOS bringing Tasks back each time the screen turns off).
     *
     * Only runs while this screen is visible: LightOS opens Tasks in response to the alert's
     * notification, and cancelling it any earlier could stop that from happening.
     */
    private suspend fun handleFiredAlerts() = firedAlertsLock.withLock {
        val now = clock()
        val fired = firedAlerts(notifications.scheduledAlertIds.value, now)
        if (fired.isEmpty()) return@withLock
        val known = tasks.orEmpty().associateBy { it.id }
        val snapshots = store.alertTasks()
        val alreadyPinned = pins.map { it.taskId }.toSet()
        val zone = zone()
        val newPins = fired.mapNotNull { alert ->
            val fetched = known[alert.taskId]
            // fetched since it fired and already moved on (done elsewhere): nothing to remind of
            if (fetched != null && tasksFetchedAt >= alert.fireAtMillis && occurrencePassed(alert.due, fetched, zone)) {
                return@mapNotNull null
            }
            val task = fetched ?: snapshots[alert.taskId] ?: TodoistTask(id = alert.taskId, content = "Task")
            Pin(taskId = alert.taskId, task = task, firedAtMillis = alert.fireAtMillis, firedDue = alert.due)
        }
        store.addPins(newPins)
        store.markFired(fired.map { it.alertId }, now)
        fired.forEach { notifications.cancel(it.alertId) }
        val freshness = BUZZ_FRESHNESS.inWholeMilliseconds
        val fresh = now - lastSignalMillis < freshness || fired.any { now - it.fireAtMillis < freshness }
        if (fresh && newPins.any { it.taskId !in alreadyPinned }) {
            runCatching { vibrator.vibrate(REMINDER_BUZZ, LightVibrationUsage.Alarm) }
        }
        Log.d(TAG, "pinned ${newPins.size} of ${fired.size} fired alert(s)")
        // it may have been completed elsewhere since it fired: check now, whenever the last fetch was
        if (newPins.any { it.taskId !in alreadyPinned }) {
            pinsToCheck = true
            if (token != null && _uiState.value.mode is TasksMode.Upcoming) refresh(showLoading = false, again = true)
        }
    }

    /**
     * Send the queue, then refetch. [again]: if a refresh is already running, run one more after
     * it (something new was queued); otherwise a running refresh is left to finish.
     */
    private fun refresh(showLoading: Boolean, again: Boolean = false) {
        if (token == null) return askForToken()
        if (refreshJob?.isActive == true) {
            if (again) refreshAgain = true
            return
        }
        refreshJob = viewModelScope.launch {
            var loading = showLoading
            do {
                refreshAgain = false
                val currentToken = token ?: break
                refreshOnce(currentToken, loading)
                loading = false
            } while (refreshAgain)
        }
    }

    private suspend fun refreshOnce(currentToken: String, showLoading: Boolean) {
        if (showLoading) setMode(TasksMode.Loading)
        _uiState.update { it.copy(refreshing = true) }
        // this fetch checks the pins there are now; any added later wait for the next
        val checkingPins = pinsToCheck
        pinsToCheck = false

        // what's sent leaves the list through the queue's collector (see init)
        val flushed = OfflineSync.flush(queue, api, currentToken)
        if (flushed.stoppedBy == SendFailure.TokenRejected) {
            pinsToCheck = pinsToCheck || checkingPins
            _uiState.update { it.copy(refreshing = false) }
            return handleError(InvalidTokenException())
        }
        val fetchedAt = clock()

        val fetched = coroutineScope {
            // projects, labels etc. are a nice-to-have: their failure never fails the refresh
            val lookups = async {
                api.getLookups(currentToken).onFailure { Log.w(TAG, "couldn't fetch projects/labels", it) }.getOrNull()
            }
            val fetched = api.getUpcomingTasks(currentToken)
            lookups.await()?.let { fresh ->
                persistLookups(fresh)
                _uiState.update { it.copy(lookups = fresh, projectNames = fresh.projectNames) }
            }
            fetched
        }
        fetched.fold(
            onSuccess = { list ->
                persistTasks(list, fetchedAt)
                tasksFetchedAt = fetchedAt
                showTasks(list)
                // a fetch got through, so we're online, whatever an earlier send hit
                _uiState.update { it.copy(offline = false) }
                // reminders never block or fail the list; late ones fire straight away
                reminderSync.sync(currentToken, list)
                    .onFailure {
                        Log.w(TAG, "reminder sync failed", it)
                        // the pins weren't checked
                        pinsToCheck = pinsToCheck || checkingPins
                    }
                _uiState.update { it.copy(refreshing = false) }
            },
            onFailure = { error ->
                pinsToCheck = pinsToCheck || checkingPins
                _uiState.update { it.copy(refreshing = false) }
                handleError(error)
            },
        )
    }

    /**
     * A rejected token re-prompts (the queue is kept and sent once a new one is in). Anything
     * else means Todoist is out of reach: no modal, since adds and completes queue anyway; the
     * title says "offline" instead.
     */
    private suspend fun handleError(error: Throwable) {
        if (error is InvalidTokenException) {
            token = null
            persistToken("")
            setMode(TasksMode.TokenInput)
            showError(TOKEN_ERROR_MESSAGE, reopen = TextInputRequest.Token)
            return
        }
        Log.w(TAG, "couldn't reach Todoist", error)
        _uiState.update { it.copy(offline = true) }
        // stuck on Loading means nothing is on screen yet: fall back to whatever is cached
        if (_uiState.value.mode is TasksMode.Loading) showTasks(cachedTasks())
    }

    private fun completingIds(actions: List<PendingAction>): Set<String> =
        actions.filterIsInstance<PendingAction.Complete>().map { it.task.id }.toSet()

    private fun showTasks(list: List<TodoistTask>) {
        tasks = list
        render()
    }

    /** Rebuild the list from [tasks], [pins] and [pending]; a no-op until tasks have loaded. */
    private fun render() {
        val list = tasks ?: return
        if (_uiState.value.mode is TasksMode.TokenInput) return
        val zone = zone()
        val today = today()
        // queued reschedules and edits show straight away
        val shown = withPendingChanges(list, pending, zone, addMissingUntil = today.plusDays(UPCOMING_DAYS))
        // tasks assigned to someone else are left out of Upcoming only, REMINDERS included
        val me = _uiState.value.lookups.user?.id
        val latest = shown.associateBy { it.id }
        val reminderSection = buildReminderSection(pinsShownInUpcoming(pins, latest, me), latest, today, zone)
        val mine = shown.filterNot { isAssignedToOthers(it, me) }
        val sections = markPendingCompletions(
            listOfNotNull(reminderSection, buildNotSyncedSection(pending)) + buildUpcomingSections(mine, today, zone),
            pending,
        )
        _uiState.update {
            it.copy(mode = TasksMode.Upcoming(sections), pinnedTaskIds = pins.map { pin -> pin.taskId }.toSet())
        }
    }

    private fun askForToken() {
        setMode(TasksMode.TokenInput)
        requestInput(TextInputRequest.Token)
    }

    private fun requestInput(request: TextInputRequest) {
        reopenOnDismiss = null
        skipRefreshOnNextScreenShow = true
        _inputRequests.trySend(request)
    }

    private fun showError(message: String, reopen: TextInputRequest? = null) {
        reopenOnDismiss = reopen
        _uiState.update { it.copy(errorModal = message) }
    }

    private fun setMode(mode: TasksMode) = _uiState.update { it.copy(mode = mode) }

    private suspend fun cachedTasks(): List<TodoistTask> =
        runCatching { dataStore.data.first() }.getOrNull()
            ?.get(TodoistPreferences.TASKS_JSON)?.let(::decodeTasks).orEmpty()

    private fun decodeTasks(raw: String): List<TodoistTask>? =
        runCatching { json.decodeFromString<List<TodoistTask>>(raw) }.getOrNull()

    private fun decodeProjectNames(raw: String): Map<String, String>? =
        runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull()

    private fun decodeLookups(raw: String): Lookups? =
        runCatching { json.decodeFromString<Lookups>(raw) }.getOrNull()

    private suspend fun persistLookups(lookups: Lookups) {
        runCatching {
            dataStore.edit { prefs -> prefs[TodoistPreferences.LOOKUPS_JSON] = json.encodeToString(lookups) }
        }
    }

    // if saving fails the token still works until Tasks closes; it's asked for again next launch
    private suspend fun persistToken(value: String) {
        runCatching { tokens.save(value) }.onFailure { Log.w(TAG, "couldn't save the token", it) }
    }

    private suspend fun persistTasks(tasks: List<TodoistTask>, fetchedAt: Long) {
        runCatching {
            dataStore.edit { prefs ->
                prefs[TodoistPreferences.TASKS_JSON] = json.encodeToString(tasks)
                prefs[TodoistPreferences.LAST_FETCH_MILLIS] = fetchedAt
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }
}
