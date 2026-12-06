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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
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
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.first

@InitialScreen
class HomeScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, TasksViewModel>(sealedActivity) {



    override val viewModelClass: Class<TasksViewModel>
        get() = TasksViewModel::class.java

    override fun createViewModel(): TasksViewModel =
        TasksViewModel(lightContext.dataStore, lightContext.notifications, sealedActivity.vibrator)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        // POST_NOTIFICATIONS (needed for reminders to buzz and bring Tasks forward) is not
        // requested: LightOS 592 refuses it with a "Not allowed" screen the user can't leave.
        // Request it again (rememberPermissionRequestLauncher) once LightOS grants it to tools.

        // (re)register the background sync at the chosen interval; an unchanged one is a no-op
        LaunchedEffect(Unit) {
            val interval = ReminderStore(lightContext.dataStore).syncInterval.first()
            LightWork.enqueuePeriodic(lightContext, SYNC_JOB_KEY, interval.duration)
        }

        LaunchedEffect(Unit) {
            viewModel.inputRequests.collect { request ->
                when (request) {
                    TextInputRequest.Token -> editText(
                        title = "Todoist API Token",
                        text = "",
                        password = true,
                        submitLabel = "SAVE",
                        showBackButton = false,
                    ) { result ->
                        when (result) {
                            is LightTextEditResult.Submitted -> viewModel.submitToken(result.text)
                            // no token yet, so there's nothing to go back to
                            else -> goBack()
                        }
                    }

                    is TextInputRequest.AddTask -> editText(
                        title = "Add Task",
                        text = request.draft,
                        singleLine = true,
                        submitLabel = "ADD",
                    ) { result ->
                        if (result is LightTextEditResult.Submitted) viewModel.submitTask(result.text)
                    }
                }
            }
        }

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                when (val mode = state.mode) {
                    // the token editor is open over this, so there's nothing to show
                    is TasksMode.TokenInput -> Unit
                    is TasksMode.Loading -> CenteredMessage(title = "Tasks", message = "Loading…")
                    is TasksMode.Upcoming -> UpcomingContent(
                        sections = mode.sections,
                        refreshing = state.refreshing,
                        onAdd = viewModel::openAddTask,
                        onOpenSettings = {
                            navigateTo(::SettingsScreen) { result ->
                                if (result is SettingsResult.TokenChanged) viewModel.onTokenChanged()
                            }
                        },
                        onOpenTask = { task ->
                            val pinned = task.id in state.pinnedTaskIds
                            navigateTo({ TaskDetailScreen(it, task, state.projectNames[task.projectId], pinned) }) { result ->
                                viewModel.onDetailResult(task, result)
                            }
                        },
                    )
                }

                state.errorModal?.let { message ->
                    LightFullscreenModal(
                        message = message,
                        onClose = viewModel::dismissError,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpcomingContent(
    sections: List<UpcomingSection>,
    refreshing: Boolean,
    onAdd: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTask: (TodoistTask) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            center = LightTopBarCenter.Text(if (refreshing) "Upcoming…" else "Upcoming"),
            modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
        )

        if (sections.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
                contentAlignment = Alignment.Center,
            ) {
                LightText(
                    text = "Nothing scheduled.\nAdd a task to get started.",
                    variant = LightTextVariant.Copy,
                    align = TextAlign.Center,
                    lighten = true,
                )
            }
        } else {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 1f.gridUnitsAsDp()),
            ) {
                sections.forEach { section ->
                    LightText(
                        text = section.header.uppercase(),
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(
                            top = 1f.gridUnitsAsDp(),
                            bottom = 0.25f.gridUnitsAsDp(),
                        ),
                    )
                    section.rows.forEach { row -> TaskRow(row, onClick = { onOpenTask(row.task) }) }
                }
            }
        }

        LightBottomBar(
            items = listOf(
                LightBarButton.LightIcon(
                    icon = LightIcons.SETTINGS,
                    onClick = onOpenSettings,
                    contentDescription = "Settings",
                ),
                LightBarButton.LightIcon(
                    icon = LightIcons.ADD,
                    onClick = onAdd,
                    contentDescription = "Add task",
                ),
                null,
            ),
        )
    }
}

@Composable
private fun TaskRow(row: UpcomingRow, onClick: () -> Unit) {
    val label = buildString {
        row.timeLabel?.let { append(it).append("  ") }
        append(row.content)
    }
    LightText(
        text = label,
        variant = LightTextVariant.Copy,
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 0.4f.gridUnitsAsDp()),
    )
}

@Composable
private fun CenteredMessage(title: String, message: String) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            center = LightTopBarCenter.Text(title),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp()),
            contentAlignment = Alignment.Center,
        ) {
            LightText(
                text = message,
                variant = LightTextVariant.Copy,
                align = TextAlign.Center,
                lighten = true,
            )
        }
    }
}
