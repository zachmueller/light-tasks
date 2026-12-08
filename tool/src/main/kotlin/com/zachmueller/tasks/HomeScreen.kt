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
import android.Manifest
import android.util.Log
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.rememberPermissionRequestLauncher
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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    TasksScreen<Unit, TasksViewModel>(sealedActivity) {

    override val viewModelClass: Class<TasksViewModel>
        get() = TasksViewModel::class.java

    override fun createViewModel(): TasksViewModel {
        val context = lightContext
        return TasksViewModel(
            dataStore = context.dataStore,
            notifications = context.notifications,
            networkConnected = context.connectivity.observeNetworkStatus()
                .map { it.isConnected }
                .distinctUntilChanged()
                // without ACCESS_NETWORK_STATE there's no status: failed requests still say "offline"
                .catch { Log.w("HomeScreen", "no network status", it) },
            scheduleBackgroundFlush = { LightWork.enqueue(context, FLUSH_JOB_KEY) },
            reopened = TasksOnScreen.reopened,
        )
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        val notificationPermission = rememberPermissionRequestLauncher(Manifest.permission.POST_NOTIFICATIONS)

        // (re)register the background sync and reminder check at the chosen intervals; an
        // unchanged one is a no-op
        LaunchedEffect(Unit) {
            val store = ReminderStore(lightContext.dataStore)
            LightWork.enqueuePeriodic(lightContext, SYNC_JOB_KEY, store.syncInterval.first().duration)
            LightWork.enqueuePeriodic(lightContext, CHECK_JOB_KEY, store.checkInterval.first().duration)
        }

        // reminders ring through a notification: ask once, when the list first shows (not over
        // the token editor), and only if LightOS would grant it (Settings can ask again)
        val showingList = state.mode is TasksMode.TaskList
        LaunchedEffect(showingList, notificationPermission) {
            if (!showingList || notificationPermission == null) return@LaunchedEffect
            val store = ReminderStore(lightContext.dataStore)
            if (store.askedForNotifications()) return@LaunchedEffect
            when (ringPermission()) {
                RingPermission.NotAllowed -> {
                    store.setAskedForNotifications()
                    TasksOnScreen.steppingOut()
                    notificationPermission.launch()
                }
                RingPermission.Allowed -> store.setAskedForNotifications()
                // blocked: ask once a LightOS update allows it; unknown: try again next time
                RingPermission.BlockedByLightOs, RingPermission.Unknown -> Unit
            }
        }

        LaunchedEffect(Unit) {
            viewModel.inputRequests.collect { request ->
                when (request) {
                    TextInputRequest.Token -> {
                        TasksOnScreen.steppingOut()
                        editText(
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
                    is TasksMode.TaskList -> TaskListContent(
                        sections = mode.sections,
                        title = homeTitle(state.view, state.offline, state.toSync, state.refreshing),
                        onTitleTap = viewModel::toggleView,
                        emptyMessage = when {
                            state.offline -> OFFLINE_EMPTY_MESSAGE
                            state.view == HomeView.Today -> TODAY_EMPTY_MESSAGE
                            else -> EMPTY_MESSAGE
                        },
                        onAdd = {
                            navigateTo({ AddTaskScreen(it, state.lookups) }) { draft -> viewModel.submitDraft(draft) }
                        },
                        onOpenProjects = {
                            navigateTo({ ProjectsScreen(it, state.lookups, viewModel::onDetailResult, viewModel::onTaskEdited) })
                        },
                        onOpenSettings = {
                            navigateTo(::SettingsScreen) { result ->
                                if (result is SettingsResult.TokenChanged) viewModel.onTokenChanged()
                            }
                        },
                        onMarkTap = { row, tap -> viewModel.onDetailResult(row.task, tap.asResult()) },
                        onOpenRow = { row ->
                            val add = row.pendingAdd
                            if (add != null) {
                                navigateTo({ PendingAddScreen(it, add, state.lookups) }) { result ->
                                    viewModel.onPendingAddResult(add, result)
                                }
                            } else {
                                val task = row.task
                                val pinned = task.id in state.pinnedTaskIds
                                navigateTo({
                                    TaskDetailScreen(
                                        it,
                                        task,
                                        state.projectNames[task.projectId],
                                        pinned,
                                        row.completionPending,
                                        state.lookups,
                                        viewModel::onTaskEdited,
                                        // the heading's circle, as a row's
                                        viewModel::onDetailResult,
                                    )
                                }) { outcome ->
                                    // the task as the detail screen left it (edits included)
                                    viewModel.onDetailResult(outcome.task, outcome.result)
                                }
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

private const val EMPTY_MESSAGE = "Nothing scheduled.\nAdd a task to get started."
private const val TODAY_EMPTY_MESSAGE = "Nothing due today.\nTap Today to see what's coming up."
private const val OFFLINE_EMPTY_MESSAGE = "Nothing to show offline.\nTasks you add sync once you're connected."

@Composable
private fun TaskListContent(
    sections: List<UpcomingSection>,
    title: String,
    onTitleTap: () -> Unit,
    emptyMessage: String,
    onAdd: () -> Unit,
    onOpenProjects: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenRow: (UpcomingRow) -> Unit,
    onMarkTap: (UpcomingRow, MarkTap) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            // switches between Today and Upcoming
            center = LightTopBarCenter.Text(title, onClick = onTitleTap),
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
                    text = emptyMessage,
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
                    section.rows.forEach { row ->
                        TaskRow(row, onClick = { onOpenRow(row) }, onMarkTap = { tap -> onMarkTap(row, tap) })
                    }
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
                LightBarButton.Icon(
                    painter = rememberFolderIconPainter(),
                    onClick = onOpenProjects,
                    contentDescription = "Projects",
                ),
            ),
        )
    }
}

@Composable
private fun TaskRow(row: UpcomingRow, onClick: () -> Unit, onMarkTap: (MarkTap) -> Unit) {
    val label = upcomingRowText(row)
    // NOT SYNCED rows stay as typed, with no mark: they aren't tasks yet
    val isTask = row.pendingAdd == null
    val tap = if (isTask) markTap(row.task.content, row.completionPending) else null
    TaskListRow(
        mark = if (isTask) completionMark(row.task.content, row.completionPending) else null,
        text = label,
        completionPending = row.completionPending,
        onClick = onClick,
        onMarkTap = tap?.let { { onMarkTap(it) } },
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
