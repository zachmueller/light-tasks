package com.zachmueller.tasks

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId

/*
 * Browsing: the folder in the home screen's bottom bar opens the project list, and a project
 * opens all of its tasks, dated or not. Look-only apart from the task detail's own buttons and
 * the rows' circles: there's no adding from here. What the detail screen does goes to [OnDetailResult] (the home
 * screen's view model), so completing, undoing and snoozing work just as they do from Upcoming.
 */

/** Hands a detail screen's result to whoever owns the queue and the pins. */
typealias OnDetailResult = (TodoistTask, TaskDetailResult) -> Unit

private const val NO_PROJECTS_MESSAGE = "No projects yet.\nThey show once Tasks has synced with Todoist."
private const val EMPTY_PROJECT_MESSAGE = "No tasks in this project."
private const val OFFLINE_PROJECT_MESSAGE = "Can't load this project offline.\nIt shows here once you're connected."

/** The project list: Inbox first, then each project with its sub-projects indented under it. */
class ProjectsScreen(
    sealedActivity: SealedLightActivity,
    private val lookups: Lookups,
    private val onDetailResult: OnDetailResult,
    private val onTaskEdited: OnTaskEdited,
) : SimpleLightScreen<Unit>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val projects = lookups.orderedProjects()

        LightTheme(colors = themeColors) {
            BrowseFrame(title = "Projects", onBack = { goBack() }) {
                if (projects.isEmpty()) {
                    CenteredNote(NO_PROJECTS_MESSAGE)
                } else {
                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        projects.forEach { (project, depth) ->
                            LightText(
                                text = project.name,
                                variant = LightTextVariant.Copy,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .padding(start = (depth * 1f).gridUnitsAsDp())
                                    .fillMaxWidth()
                                    .lightClickable(onClick = { openProject(project) })
                                    .padding(vertical = 0.5f.gridUnitsAsDp()),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun openProject(project: TodoistProject) {
        navigateTo({ ProjectTasksScreen(it, project, lookups, onDetailResult, onTaskEdited) })
    }
}

data class ProjectTasksUiState(
    /** Null while nothing (cached or fetched) has loaded yet. */
    val sections: List<ProjectSection>? = null,
    val refreshing: Boolean = false,
    /** The last fetch failed (no connection, or Todoist out of reach). */
    val offline: Boolean = false,
    /** Task ids pinned by a fired reminder (their detail screen offers SNOOZE/DISMISS). */
    val pinnedTaskIds: Set<String> = emptySet(),
)

class ProjectTasksViewModel(
    private val dataStore: DataStore<Preferences>,
    private val projectId: String,
    private val sections: List<TodoistSection>,
    private val api: TodoistApi = TodoistApi(),
    private val today: () -> LocalDate = LocalDate::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : LightViewModel<Unit>() {
    private val json = Json { ignoreUnknownKeys = true }
    private val queue = PendingActionStore(dataStore)
    private val reminders = ReminderStore(dataStore)
    private val tokens = TokenStore(dataStore)

    private val _uiState = MutableStateFlow(ProjectTasksUiState())
    val uiState: StateFlow<ProjectTasksUiState> = _uiState.asStateFlow()

    // null until the cache or a fetch has loaded
    private var tasks: List<TodoistTask>? = null
    private var pending: List<PendingAction> = emptyList()
    // completions taken back with UNDO: leaving the queue doesn't mean they were sent
    private val undone = mutableSetOf<String>()
    private var fetchJob: Job? = null
    // asked to fetch while one ran (e.g. a completion was sent mid-fetch): its result may be stale
    private var fetchAgain = false
    // the first onScreenShow comes right after init's fetch
    private var skipFetchOnNextScreenShow = true

    init {
        viewModelScope.launch {
            cachedTasks()?.let {
                if (tasks == null) tasks = it
                render()
            }
            fetch()
        }
        viewModelScope.launch {
            queue.actions.collect { latest ->
                val left = completingIds(pending) - completingIds(latest)
                val latestIds = latest.map { it.id }.toSet()
                // reschedules and edits that left the queue: keep them until the fetch confirms them
                val rescheduled = pending.filter { it.changesTask && it.id !in latestIds }
                pending = latest
                // sent: gone from Todoist (or moved to its next date, which the fetch brings back)
                val sent = left - undone
                undone -= left
                if (sent.isNotEmpty()) tasks = tasks?.filterNot { it.id in sent }
                if (rescheduled.isNotEmpty()) tasks = tasks?.let { withPendingChanges(it, rescheduled, zone()) }
                render()
                if (sent.isNotEmpty() || rescheduled.isNotEmpty()) fetch()
            }
        }
        viewModelScope.launch {
            reminders.pins.collect { pins ->
                _uiState.update { it.copy(pinnedTaskIds = pins.map { pin -> pin.taskId }.toSet()) }
            }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        if (skipFetchOnNextScreenShow) {
            skipFetchOnNextScreenShow = false
            return
        }
        fetch()
    }

    /** What the detail screen did, as far as this list cares (the home screen does the rest). */
    fun onDetailResult(task: TodoistTask, result: TaskDetailResult) {
        if (result == TaskDetailResult.UndoComplete) undone += task.id
    }

    private fun fetch() {
        if (fetchJob?.isActive == true) {
            fetchAgain = true
            return
        }
        fetchJob = viewModelScope.launch {
            do {
                fetchAgain = false
                fetchOnce()
            } while (fetchAgain)
        }
    }

    private suspend fun fetchOnce() {
        val token = tokens.read()
        if (token == null) {
            // the home screen asks for one; nothing to fetch with until then
            _uiState.update { it.copy(offline = true) }
            if (tasks == null) showTasks(emptyList())
            return
        }
        _uiState.update { it.copy(refreshing = true) }
        api.getProjectTasks(token, projectId).fold(
            onSuccess = { list ->
                // may predate a completion sent meanwhile (it would reappear): the next fetch has it right
                if (fetchAgain) return@fold
                persist(list)
                showTasks(list)
                _uiState.update { it.copy(refreshing = false, offline = false) }
            },
            onFailure = { error ->
                // a rejected token is re-prompted for by the home screen when it shows again
                Log.w(TAG, "couldn't fetch project tasks", error)
                _uiState.update { it.copy(refreshing = false, offline = true) }
                if (tasks == null) showTasks(emptyList())
            },
        )
    }

    private fun showTasks(list: List<TodoistTask>) {
        tasks = list
        render()
    }

    private fun render() {
        val list = tasks ?: return
        _uiState.update { it.copy(sections = buildProjectSections(list, sections, pending, today(), zone(), projectId)) }
    }

    private fun completingIds(actions: List<PendingAction>): Set<String> =
        actions.filterIsInstance<PendingAction.Complete>().map { it.task.id }.toSet()

    private suspend fun cachedTasks(): List<TodoistTask>? =
        readCache()?.get(projectId)

    private suspend fun readCache(): Map<String, List<TodoistTask>>? =
        runCatching { dataStore.data.first()[TodoistPreferences.PROJECT_TASKS_JSON] }.getOrNull()
            ?.let { raw -> runCatching { json.decodeFromString<Map<String, List<TodoistTask>>>(raw) }.getOrNull() }

    private suspend fun persist(list: List<TodoistTask>) {
        runCatching {
            dataStore.edit { prefs ->
                val all = prefs[TodoistPreferences.PROJECT_TASKS_JSON]
                    ?.let { raw -> runCatching { json.decodeFromString<Map<String, List<TodoistTask>>>(raw) }.getOrNull() }
                    .orEmpty()
                prefs[TodoistPreferences.PROJECT_TASKS_JSON] = json.encodeToString(all + (projectId to list))
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }

    private companion object {
        const val TAG = "ProjectTasksViewModel"
    }
}

/**
 * Every active task in [project]: those in no section first, then each section under a heading,
 * sub-tasks indented under their parent, and a short due date in front of dated ones.
 */
class ProjectTasksScreen(
    sealedActivity: SealedLightActivity,
    private val project: TodoistProject,
    private val lookups: Lookups,
    private val onDetailResult: OnDetailResult,
    private val onTaskEdited: OnTaskEdited,
) : LightScreen<Unit, ProjectTasksViewModel>(sealedActivity) {
    private val sections: List<TodoistSection> = lookups.sectionsOf(project.id)

    override val viewModelClass: Class<ProjectTasksViewModel>
        get() = ProjectTasksViewModel::class.java

    override fun createViewModel(): ProjectTasksViewModel =
        ProjectTasksViewModel(lightContext.dataStore, project.id, sections)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()

        LightTheme(colors = themeColors) {
            BrowseFrame(title = projectTitle(project.name, state.offline, state.refreshing), onBack = { goBack() }) {
                val sections = state.sections
                when {
                    sections == null -> CenteredNote("Loading…")
                    sections.isEmpty() -> CenteredNote(if (state.offline) OFFLINE_PROJECT_MESSAGE else EMPTY_PROJECT_MESSAGE)
                    else -> LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        sections.forEachIndexed { index, section ->
                            section.header?.let { SectionHeading(it, first = index == 0) }
                            section.rows.forEach { row ->
                                ProjectTaskRow(
                                    row,
                                    onClick = { openTask(row, state.pinnedTaskIds) },
                                    onMarkTap = { tap -> handle(row.task, tap.asResult()) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openTask(row: ProjectRow, pinnedTaskIds: Set<String>) {
        val task = row.task
        navigateTo({
            TaskDetailScreen(it, task, project.name, task.id in pinnedTaskIds, row.completionPending, lookups, onTaskEdited, ::handle)
        }) { outcome -> handle(outcome.task, outcome.result) }
    }

    // this list notes UNDOs (a completion leaving the queue unsent); the home screen does the rest
    private fun handle(task: TodoistTask, result: TaskDetailResult) {
        viewModel.onDetailResult(task, result)
        onDetailResult(task, result)
    }
}

/** Back button and title over [content]; [content] lays out in the remaining height. */
@Composable
private fun BrowseFrame(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = LightBarButton.LightIcon(
                    icon = LightIcons.BACK,
                    onClick = onBack,
                    contentDescription = "Back",
                ),
                center = LightTopBarCenter.Text(title),
                modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
            )
            content()
        }
    }
}

/** A section's name, larger than the rows, with a rule under it. */
@Composable
private fun SectionHeading(name: String, first: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = (if (first) 0.25f else 1.25f).gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
    ) {
        LightText(text = name, variant = LightTextVariant.Heading)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.12f.gridUnitsAsDp())
                .background(LightThemeTokens.colors.content),
        )
    }
}

@Composable
private fun ProjectTaskRow(row: ProjectRow, onClick: () -> Unit, onMarkTap: (MarkTap) -> Unit) {
    val label = buildString {
        row.dueLabel?.let { append(it).append("  ") }
        append(taskTitle(row.task.content))
    }
    val tap = markTap(row.task.content, row.completionPending)
    TaskListRow(
        mark = completionMark(row.task.content, row.completionPending),
        text = label,
        completionPending = row.completionPending,
        onClick = onClick,
        onMarkTap = tap?.let { { onMarkTap(it) } },
        // Todoist nests up to five levels deep; past three the indent would eat the row
        modifier = Modifier.padding(start = (row.depth.coerceAtMost(MAX_INDENT) * 1f).gridUnitsAsDp()),
    )
}

private const val MAX_INDENT = 3

@Composable
private fun ColumnScope.CenteredNote(message: String) {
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
