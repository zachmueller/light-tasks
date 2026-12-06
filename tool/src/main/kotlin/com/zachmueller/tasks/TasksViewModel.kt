package com.zachmueller.tasks

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.time.LocalDate

/** What the home screen is showing. */
sealed class TasksMode {
    /** No usable token: the token editor is open over this, or reopens once the error is dismissed. */
    data object TokenInput : TasksMode()

    /** Fetching with nothing cached to show yet. */
    data object Loading : TasksMode()

    /** The Upcoming view. [sections] is empty when nothing is due. */
    data class Upcoming(val sections: List<UpcomingSection>) : TasksMode()
}

data class TasksUiState(
    val mode: TasksMode = TasksMode.Loading,
    val refreshing: Boolean = false,
    val errorModal: String? = null,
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

class TasksViewModel(
    private val dataStore: DataStore<Preferences>,
    private val api: TodoistApi = TodoistApi(),
    private val today: () -> LocalDate = LocalDate::now,
) : LightViewModel<Unit>() {
    private val json = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(TasksUiState())
    val uiState: StateFlow<TasksUiState> = _uiState.asStateFlow()

    // conflated, so a request made while the screen is away (e.g. under the editor) isn't lost
    private val _inputRequests = Channel<TextInputRequest>(Channel.CONFLATED)
    val inputRequests: Flow<TextInputRequest> = _inputRequests.receiveAsFlow()

    private var token: String? = null
    private var refreshJob: Job? = null

    // editor to reopen once the error modal over it is dismissed
    private var reopenOnDismiss: TextInputRequest? = null

    // the first onScreenShow follows init's load, and returning from the editor shows the
    // screen again: neither should trigger another fetch
    private var skipRefreshOnNextScreenShow = true

    init {
        viewModelScope.launch { loadStoredState() }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (skipRefreshOnNextScreenShow) {
            skipRefreshOnNextScreenShow = false
            return
        }
        if (_uiState.value.mode is TasksMode.Upcoming) refresh(showLoading = false)
    }

    private suspend fun loadStoredState() {
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        token = prefs?.get(TodoistPreferences.API_TOKEN)?.takeIf { it.isNotBlank() }
        if (token == null) {
            askForToken()
            return
        }
        // show cached tasks immediately (works offline), then refresh over them
        val cached = prefs?.get(TodoistPreferences.TASKS_JSON)?.let(::decodeTasks)
        if (cached != null) {
            setMode(TasksMode.Upcoming(groupTasks(cached)))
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

    fun dismissError() {
        _uiState.update { it.copy(errorModal = null) }
        reopenOnDismiss?.let {
            reopenOnDismiss = null
            requestInput(it)
        }
    }

    private fun refresh(showLoading: Boolean) {
        val currentToken = token ?: return askForToken()
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            if (showLoading) setMode(TasksMode.Loading)
            _uiState.update { it.copy(refreshing = true) }
            api.getUpcomingTasks(currentToken).fold(
                onSuccess = { tasks ->
                    persistTasks(tasks)
                    _uiState.update {
                        it.copy(mode = TasksMode.Upcoming(groupTasks(tasks)), refreshing = false)
                    }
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
        if (_uiState.value.mode is TasksMode.Loading) setMode(TasksMode.Upcoming(groupTasks(cachedTasks())))
        showError(NETWORK_ERROR_MESSAGE, reopen = retry)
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

    private fun groupTasks(tasks: List<TodoistTask>): List<UpcomingSection> =
        buildUpcomingSections(tasks, today = today())

    private suspend fun cachedTasks(): List<TodoistTask> =
        runCatching { dataStore.data.first() }.getOrNull()
            ?.get(TodoistPreferences.TASKS_JSON)?.let(::decodeTasks).orEmpty()

    private fun decodeTasks(raw: String): List<TodoistTask>? =
        runCatching { json.decodeFromString<List<TodoistTask>>(raw) }.getOrNull()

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
