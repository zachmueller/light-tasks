package com.thelightphone.todoist

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.LocalDate

/** Which screen the tool is currently showing. */
sealed class TodoistMode {
    /** No token yet (or the saved one was rejected) — prompt for it. */
    data object TokenInput : TodoistMode()

    /** Fetching from the network with nothing cached to show yet. */
    data object Loading : TodoistMode()

    /** The Upcoming view. [sections] is empty when there's nothing due. */
    data class Upcoming(val sections: List<UpcomingSection>) : TodoistMode()

    /** The "add task" text entry. */
    data object AddTask : TodoistMode()
}

data class TodoistUiState(
    val mode: TodoistMode = TodoistMode.Loading,
    val refreshing: Boolean = false,
    val errorModal: String? = null,
    /** Bumped to force the text editor to reset between add sessions. */
    val addTaskSession: Int = 0,
)

private const val NETWORK_ERROR_MESSAGE =
    "Couldn't reach Todoist. Please insert a data sim or connect to wi-fi and try again."
private const val TOKEN_ERROR_MESSAGE =
    "That token was rejected. Get a fresh one from Todoist → Settings → Integrations → Developer."

class TodoistViewModel(
    private val dataStore: DataStore<Preferences>,
) : LightViewModel<Unit>() {
    private val api = TodoistApi()
    private val json = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(TodoistUiState())
    val uiState: StateFlow<TodoistUiState> = _uiState.asStateFlow()

    private var token: String? = null

    // The very first onScreenShow follows init's load; don't double-fetch.
    private var skipNextScreenShowRefresh = true

    init {
        viewModelScope.launch(Dispatchers.IO) {
            loadStoredState()
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (skipNextScreenShowRefresh) {
            skipNextScreenShowRefresh = false
            return
        }
        // Only auto-refresh the Upcoming view; don't interrupt token/add entry.
        if (_uiState.value.mode is TodoistMode.Upcoming) {
            viewModelScope.launch(Dispatchers.IO) { refresh(showLoading = false) }
        }
    }

    private suspend fun loadStoredState() {
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        token = prefs?.get(TodoistPreferences.API_TOKEN)?.takeIf { it.isNotBlank() }

        if (token == null) {
            setMode(TodoistMode.TokenInput)
            return
        }

        // Show cached tasks immediately (offline-friendly), then refresh.
        val cached = prefs?.get(TodoistPreferences.TASKS_JSON)?.let { decodeTasks(it) }
        if (cached != null) {
            setMode(TodoistMode.Upcoming(groupTasks(cached)))
            refresh(showLoading = false)
        } else {
            setMode(TodoistMode.Loading)
            refresh(showLoading = true)
        }
    }

    /** Called when the user submits a token on the [TodoistMode.TokenInput] screen. */
    fun submitToken(raw: CharSequence) {
        val value = raw.toString().trim()
        if (value.isEmpty()) {
            _uiState.update { it.copy(errorModal = "Please paste your Todoist API token.") }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            token = value
            persistToken(value)
            setMode(TodoistMode.Loading)
            refresh(showLoading = true)
        }
    }

    fun openAddTask() {
        _uiState.update {
            it.copy(mode = TodoistMode.AddTask, addTaskSession = it.addTaskSession + 1, errorModal = null)
        }
    }

    fun cancelAddTask() {
        viewModelScope.launch(Dispatchers.IO) { showUpcomingFromCache() }
    }

    /** Called when the user submits text on the add-task screen. */
    fun submitTask(raw: CharSequence) {
        val text = raw.toString().trim()
        if (text.isEmpty()) {
            _uiState.update { it.copy(errorModal = "Please type a task.") }
            return
        }
        val currentToken = token ?: run {
            setModeBlocking(TodoistMode.TokenInput)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            setMode(TodoistMode.Loading)
            api.quickAdd(currentToken, text).fold(
                onSuccess = { refresh(showLoading = true) },
                onFailure = { handleError(it) },
            )
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorModal = null) }
    }

    private suspend fun refresh(showLoading: Boolean) {
        val currentToken = token ?: run {
            setMode(TodoistMode.TokenInput)
            return
        }
        if (showLoading) setMode(TodoistMode.Loading) else _uiState.update { it.copy(refreshing = true) }

        api.getUpcomingTasks(currentToken).fold(
            onSuccess = { tasks ->
                persistTasks(tasks)
                updateState { it.copy(mode = TodoistMode.Upcoming(groupTasks(tasks)), refreshing = false) }
            },
            onFailure = { error ->
                _uiState.update { it.copy(refreshing = false) }
                handleError(error)
            },
        )
    }

    private suspend fun handleError(error: Throwable) {
        if (error is InvalidTokenException) {
            token = null
            persistToken("")
            updateState { it.copy(mode = TodoistMode.TokenInput, errorModal = TOKEN_ERROR_MESSAGE) }
            return
        }
        // Keep whatever is on screen; if we're stuck on Loading, fall back to cache.
        if (_uiState.value.mode is TodoistMode.Loading) {
            showUpcomingFromCache(errorMessage = NETWORK_ERROR_MESSAGE)
        } else {
            _uiState.update { it.copy(errorModal = NETWORK_ERROR_MESSAGE) }
        }
    }

    /** Restore the Upcoming view from cache (used on cancel / network failure). */
    private suspend fun showUpcomingFromCache(errorMessage: String? = null) {
        val prefs = runCatching { dataStore.data.first() }.getOrNull()
        val cached = prefs?.get(TodoistPreferences.TASKS_JSON)?.let { decodeTasks(it) } ?: emptyList()
        updateState {
            it.copy(mode = TodoistMode.Upcoming(groupTasks(cached)), errorModal = errorMessage)
        }
    }

    private fun groupTasks(tasks: List<TodoistTask>): List<UpcomingSection> =
        buildUpcomingSections(tasks, today = LocalDate.now())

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
            dataStore.edit { prefs ->
                prefs[TodoistPreferences.TASKS_JSON] = json.encodeToString(tasks)
            }
        }
    }

    private suspend fun setMode(mode: TodoistMode) = updateState { it.copy(mode = mode) }

    private fun setModeBlocking(mode: TodoistMode) = _uiState.update { it.copy(mode = mode) }

    private suspend fun updateState(transform: (TodoistUiState) -> TodoistUiState) {
        withContext(Dispatchers.Main) { _uiState.update(transform) }
    }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }
}
