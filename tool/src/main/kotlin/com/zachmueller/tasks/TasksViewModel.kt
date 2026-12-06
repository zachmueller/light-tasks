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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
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
    /** Task ids currently pinned by a fired reminder (their detail screen offers SNOOZE/DISMISS). */
    val pinnedTaskIds: Set<String> = emptySet(),
)

/** A text editor the screen should open (via `editText`) on the view model's behalf. */
sealed class TextInputRequest {
    data object Token : TextInputRequest()

    /** [draft] is pre-filled so a failed add doesn't make the user retype it. */
    data class AddTask(val draft: String) : TextInputRequest()
}

internal const val NETWORK_ERROR_MESSAGE =
    "Couldn't reach Todoist. Please insert a data sim or connect to wi-fi and try again."
internal const val TOKEN_ERROR_MESSAGE =
    "That token was rejected. Get a fresh one from Todoist → Settings → Integrations → Developer."
internal const val EMPTY_TOKEN_MESSAGE = "Please enter your Todoist API token."

private const val TAG = "TasksViewModel"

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
    private val api: TodoistApi = TodoistApi(),
    private val today: () -> LocalDate = LocalDate::now,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : LightViewModel<Unit>() {
    private val json = Json { ignoreUnknownKeys = true }
    private val store = ReminderStore(dataStore)
    private val reminderSync = ReminderSync(store, notifications, api, clock, zone)

    private val _uiState = MutableStateFlow(TasksUiState())
    val uiState: StateFlow<TasksUiState> = _uiState.asStateFlow()

    // conflated, so a request made while the screen is away (e.g. under the editor) isn't lost
    private val _inputRequests = Channel<TextInputRequest>(Channel.CONFLATED)
    val inputRequests: Flow<TextInputRequest> = _inputRequests.receiveAsFlow()

    private var token: String? = null
    private var refreshJob: Job? = null

    // what the list is built from; null until something (cache or network) has loaded
    private var tasks: List<TodoistTask>? = null
    private var pins: List<Pin> = emptyList()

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
        if (_uiState.value.mode is TasksMode.Upcoming) refresh(showLoading = false)
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        screenVisible = false
    }

    private suspend fun loadStoredState() {
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        token = prefs?.get(TodoistPreferences.API_TOKEN)?.takeIf { it.isNotBlank() }
        if (token == null) {
            askForToken()
            return
        }
        val cachedProjects = prefs?.get(TodoistPreferences.PROJECT_NAMES_JSON)?.let(::decodeProjectNames)
        if (cachedProjects != null) _uiState.update { it.copy(projectNames = cachedProjects) }
        // show cached tasks immediately (works offline), then refresh over them
        val cached = prefs?.get(TodoistPreferences.TASKS_JSON)?.let(::decodeTasks)
        if (cached != null) {
            showTasks(cached)
            refresh(showLoading = false)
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
            token = runCatching { dataStore.data.first()[TodoistPreferences.API_TOKEN] }.getOrNull()
                ?.takeIf { it.isNotBlank() }
            refreshJob?.cancel()
            refresh(showLoading = true)
        }
    }

    fun openAddTask() = requestInput(TextInputRequest.AddTask(draft = ""))

    fun submitTask(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        val currentToken = token ?: return askForToken()
        viewModelScope.launch {
            _uiState.update { it.copy(refreshing = true) }
            api.quickAdd(currentToken, text).fold(
                onSuccess = {
                    // a refresh already in flight may predate the new task
                    refreshJob?.cancel()
                    refresh(showLoading = false)
                },
                onFailure = { error ->
                    _uiState.update { it.copy(refreshing = false) }
                    handleError(error, retry = TextInputRequest.AddTask(draft = text))
                },
            )
        }
    }

    /** What the detail screen did with [task]. */
    fun onDetailResult(task: TodoistTask, result: TaskDetailResult) {
        viewModelScope.launch {
            when (result) {
                TaskDetailResult.Completed -> {
                    // drop it now rather than waiting for the refresh
                    tasks = tasks?.filterNot { it.id == task.id }
                    render()
                    store.removePin(task.id)
                }
                TaskDetailResult.Dismissed -> store.removePin(task.id)
                is TaskDetailResult.Snoozed -> snooze(task, result.untilMillis)
            }
        }
    }

    private suspend fun snooze(task: TodoistTask, untilMillis: Long) {
        val alert = ReminderAlert.Snooze(task.id, untilMillis)
        store.putAlertTasks(listOf(task), replace = false)
        runCatching {
            notifications.schedule(
                id = alert.alertId,
                triggerAtMillis = untilMillis,
                title = task.content,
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
        val newPins = fired.map { alert ->
            val task = known[alert.taskId] ?: snapshots[alert.taskId] ?: TodoistTask(id = alert.taskId, content = "Task")
            Pin(taskId = alert.taskId, task = task, firedAtMillis = alert.fireAtMillis)
        }
        store.addPins(newPins)
        store.markFired(fired.map { it.alertId }, now)
        fired.forEach { notifications.cancel(it.alertId) }
        val freshness = BUZZ_FRESHNESS.inWholeMilliseconds
        val fresh = now - lastSignalMillis < freshness || fired.any { now - it.fireAtMillis < freshness }
        if (fresh && newPins.any { it.taskId !in alreadyPinned }) {
            runCatching { vibrator.vibrate(REMINDER_BUZZ, LightVibrationUsage.Alarm) }
        }
        Log.d(TAG, "pinned ${fired.size} fired alert(s)")
    }

    private fun refresh(showLoading: Boolean) {
        val currentToken = token ?: return askForToken()
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            if (showLoading) setMode(TasksMode.Loading)
            _uiState.update { it.copy(refreshing = true) }
            // project names are a nice-to-have: their failure never fails the refresh
            val projects = async { api.getProjects(currentToken).getOrNull() }
            val fetched = api.getUpcomingTasks(currentToken)
            projects.await()?.let { list ->
                val names = list.associate { it.id to it.name }
                persistProjectNames(names)
                _uiState.update { it.copy(projectNames = names) }
            }
            fetched.fold(
                onSuccess = { list ->
                    persistTasks(list)
                    showTasks(list)
                    // reminders never block or fail the list; late ones fire straight away
                    reminderSync.sync(currentToken, list)
                        .onFailure { Log.w(TAG, "reminder sync failed", it) }
                    _uiState.update { it.copy(refreshing = false) }
                },
                onFailure = { error ->
                    _uiState.update { it.copy(refreshing = false) }
                    handleError(error)
                },
            )
        }
    }

    private suspend fun handleError(error: Throwable, retry: TextInputRequest? = null) {
        if (error is InvalidTokenException) {
            token = null
            persistToken("")
            setMode(TasksMode.TokenInput)
            showError(TOKEN_ERROR_MESSAGE, reopen = TextInputRequest.Token)
            return
        }
        // stuck on Loading means nothing is on screen yet: fall back to whatever is cached
        if (_uiState.value.mode is TasksMode.Loading) showTasks(cachedTasks())
        showError(NETWORK_ERROR_MESSAGE, reopen = retry)
    }

    private fun showTasks(list: List<TodoistTask>) {
        tasks = list
        render()
    }

    /** Rebuild the list from [tasks] and [pins]; a no-op until tasks have loaded. */
    private fun render() {
        val list = tasks ?: return
        if (_uiState.value.mode is TasksMode.TokenInput) return
        val zone = zone()
        val today = today()
        val reminderSection = buildReminderSection(pins, list.associateBy { it.id }, today, zone)
        val sections = listOfNotNull(reminderSection) + buildUpcomingSections(list, today, zone)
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

    private suspend fun persistProjectNames(names: Map<String, String>) {
        runCatching {
            dataStore.edit { prefs -> prefs[TodoistPreferences.PROJECT_NAMES_JSON] = json.encodeToString(names) }
        }
    }

    private suspend fun persistToken(value: String) {
        runCatching {
            dataStore.edit { prefs ->
                if (value.isBlank()) prefs.remove(TodoistPreferences.API_TOKEN)
                else prefs[TodoistPreferences.API_TOKEN] = value
            }
        }
    }

    private suspend fun persistTasks(tasks: List<TodoistTask>) {
        runCatching {
            dataStore.edit { prefs -> prefs[TodoistPreferences.TASKS_JSON] = json.encodeToString(tasks) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }
}
