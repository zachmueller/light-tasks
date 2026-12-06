package com.zachmueller.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightFullscreenModal
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

data class TaskDetailUiState(
    val completing: Boolean = false,
    val errorModal: String? = null,
    /** Set once Todoist confirms the completion; the screen then closes. */
    val completed: Boolean = false,
    /** The token was rejected: close and let the home screen re-prompt for it. */
    val tokenRejected: Boolean = false,
)

class TaskDetailViewModel(
    private val task: TodoistTask,
    private val dataStore: DataStore<Preferences>,
    private val api: TodoistApi = TodoistApi(),
) : LightViewModel<Boolean>() {
    private val _uiState = MutableStateFlow(TaskDetailUiState())
    val uiState: StateFlow<TaskDetailUiState> = _uiState.asStateFlow()

    fun complete() {
        if (_uiState.value.completing) return
        _uiState.update { it.copy(completing = true) }
        viewModelScope.launch {
            val token = runCatching { dataStore.data.first()[TodoistPreferences.API_TOKEN] }.getOrNull()
            val result = token?.takeIf { it.isNotBlank() }
                ?.let { api.completeTask(it, task.id) }
                ?: Result.failure(InvalidTokenException())
            result.fold(
                onSuccess = { _uiState.update { it.copy(completing = false, completed = true) } },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            completing = false,
                            errorModal = if (error is InvalidTokenException) TOKEN_ERROR_MESSAGE else NETWORK_ERROR_MESSAGE,
                            tokenRejected = error is InvalidTokenException,
                        )
                    }
                },
            )
        }
    }

    fun dismissError() = _uiState.update { it.copy(errorModal = null) }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }
}

/**
 * One task's details, with a COMPLETE button. Returns `true` to the home screen when the
 * task was completed (nothing is returned on a plain back).
 */
class TaskDetailScreen(
    sealedActivity: SealedLightActivity,
    private val task: TodoistTask,
    private val projectName: String?,
) : LightScreen<Boolean, TaskDetailViewModel>(sealedActivity) {

    override val viewModelClass: Class<TaskDetailViewModel>
        get() = TaskDetailViewModel::class.java

    override fun createViewModel(): TaskDetailViewModel = TaskDetailViewModel(task, lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()

        LaunchedEffect(state.completed) {
            if (state.completed) goBack(true)
        }

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                            contentDescription = "Back",
                        ),
                        center = LightTopBarCenter.Text("Task"),
                        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        LightText(
                            text = task.content,
                            variant = LightTextVariant.Heading,
                            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                        )
                        detailLines(task, projectName, LocalDate.now()).forEach { (label, value) ->
                            DetailLine(label, value)
                        }
                        if (task.description.isNotBlank()) {
                            LightText(
                                text = task.description,
                                variant = LightTextVariant.Copy,
                                modifier = Modifier.padding(top = 1f.gridUnitsAsDp(), bottom = 1f.gridUnitsAsDp()),
                            )
                        }
                    }

                    LightBottomBar(
                        items = listOf(
                            null,
                            LightBarButton.Text(
                                text = if (state.completing) "COMPLETING…" else "COMPLETE",
                                onClick = viewModel::complete,
                            ),
                            null,
                        ),
                    )
                }

                state.errorModal?.let { message ->
                    LightFullscreenModal(
                        message = message,
                        onClose = {
                            viewModel.dismissError()
                            // the home screen re-prompts for the token on its next refresh
                            if (state.tokenRejected) goBack()
                        },
                    )
                }
            }
        }
    }
}

/** The label/value lines under the title, skipping anything the task doesn't have. */
internal fun detailLines(task: TodoistTask, projectName: String?, today: LocalDate): List<Pair<String, String>> =
    buildList {
        task.due?.let { due ->
            formatDueDetail(due, today)?.let { add("Due" to it) }
            // the phrasing the user typed, e.g. "every Monday": only worth showing for repeats
            if (due.isRecurring && !due.string.isNullOrBlank()) add("Repeats" to due.string)
        }
        priorityLabel(task.priority)?.let { add("Priority" to it) }
        projectName?.takeIf { it.isNotBlank() }?.let { add("Project" to it) }
        if (task.labels.isNotEmpty()) add("Labels" to task.labels.joinToString(", "))
    }

@Composable
private fun DetailLine(label: String, value: String) {
    Column(modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp())) {
        LightText(text = label, variant = LightTextVariant.Detail, lighten = true)
        LightText(text = value, variant = LightTextVariant.Copy)
    }
}
