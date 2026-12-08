package com.zachmueller.tasks

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import com.thelightphone.sdk.ui.lightClickable

/**
 * What happened to a task on its detail screen (nothing is returned on a plain back), or from its
 * circle ([CompletedFromList], and [UndoComplete] from a filled circle), on a row or the detail
 * screen's heading (told to the owner straight away, see [TaskDetailScreen]).
 */
sealed class TaskDetailResult {
    /** Queue the completion; the home screen sends it (now, or once back online). */
    data object Completed : TaskDetailResult()

    /** A circle was tapped: queue the completion, held for [COMPLETE_UNDO_WINDOW] first. */
    data object CompletedFromList : TaskDetailResult()

    /** Take back a completion that hasn't synced yet. */
    data object UndoComplete : TaskDetailResult()

    /** Unpin a fired reminder (phone only; Todoist is unchanged). */
    data object Dismissed : TaskDetailResult()

    /** Unpin, and fire again at [untilMillis]. */
    data class Snoozed(val untilMillis: Long) : TaskDetailResult()

    /** Queue a move to [date] at the same time of day (null = no date); unpins too. */
    data class Rescheduled(val date: LocalDate?) : TaskDetailResult()
}

/**
 * How the detail screen closed: [result], for [task] as it is now (edits made on the screen
 * included, so a later RESCHEDULE or COMPLETE works on the edited task).
 */
data class TaskDetailOutcome(val task: TodoistTask, val result: TaskDetailResult)

/** Tell the home screen's view model about an edit: [TodoistTask] is the task before it. */
typealias OnTaskEdited = (TodoistTask, TaskEdit) -> Unit

/**
 * The task's comments: the copy saved on the last visit, then fetched afresh each time the screen
 * opens (Todoist can't say beforehand if there are any).
 */
sealed class CommentsState {
    data object Loading : CommentsState()

    data class Loaded(val comments: List<CommentView>) : CommentsState()

    /** No connection, and this task's comments were never loaded before. */
    data object Offline : CommentsState()

    /** Todoist answered with an error. */
    data object Failed : CommentsState()
}

data class TaskDetailUiState(
    /** The task as shown: as opened, then with each edit saved here applied. */
    val task: TodoistTask,
    /** Pinned by a fired reminder (SNOOZE / DISMISS); an edit to the due date unpins, as Reschedule does. */
    val pinned: Boolean = false,
    /** Completed and not synced yet (●): opened that way, or the heading's ○ was tapped here. */
    val completionPending: Boolean = false,
    /** The heading's ○ was tapped and its undo window is still open: ● or UNDO takes it back here. */
    val undoWindowOpen: Boolean = false,
    /** Set when the screen should close with no result (the undo window ended). */
    val closing: Boolean = false,
    val comments: CommentsState = CommentsState.Loading,
    /** Showing the snooze choices (snooze setting: ask each time). */
    val choosingSnooze: Boolean = false,
    /** Showing the Reschedule calendar, on [calendarMonth]. */
    val choosingDate: Boolean = false,
    val calendarMonth: YearMonth = YearMonth.now(),
    /** Set when the screen should close with this result. */
    val result: TaskDetailResult? = null,
)

class TaskDetailViewModel(
    private val dataStore: DataStore<Preferences>,
    task: TodoistTask,
    pinned: Boolean,
    completionPending: Boolean = false,
    private val api: TodoistApi = TodoistApi(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : LightViewModel<TaskDetailOutcome>() {
    private val taskId = task.id
    private val store = ReminderStore(dataStore)
    private val json = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(TaskDetailUiState(task = task, pinned = pinned, completionPending = completionPending))
    val uiState: StateFlow<TaskDetailUiState> = _uiState.asStateFlow()

    /** The Edit task form's starting point: the task as shown now. */
    fun editDraft(): TaskDraft = editDraftOf(_uiState.value.task, zone())

    /**
     * SAVE on the Edit task form, which started from [editDraft]: shows the changes here and
     * returns them for the home screen to queue (null when nothing changed).
     */
    fun applyEdit(final: TaskDraft): Pair<TodoistTask, TaskEdit>? {
        val before = _uiState.value.task
        val edit = taskEditOf(before, editDraftOf(before, zone()), final, zone())
        if (edit.isEmpty) return null
        _uiState.update { it.copy(task = before.withEdit(edit), pinned = it.pinned && edit.due == null) }
        return before to edit
    }

    init {
        viewModelScope.launch { loadComments() }
    }

    /** The copy saved on the last visit straight away (works offline), then a fresh fetch. */
    private suspend fun loadComments() {
        val cached = readCommentCache()?.get(taskId)
        cached?.let { show(it) }
        val token = TokenStore(dataStore).read()
        if (token == null) {
            if (cached == null) show(emptyList())
            return
        }
        api.getComments(token, taskId).fold(
            onSuccess = { comments ->
                show(comments)
                persist(comments)
            },
            onFailure = { error ->
                // a rejected token is re-prompted for by the home screen, not from here
                Log.w(TAG, "couldn't fetch comments", error)
                // keep showing the saved copy; the message is only for a task never seen online
                if (cached == null) {
                    val state = if (error is IOException) CommentsState.Offline else CommentsState.Failed
                    _uiState.update { it.copy(comments = state) }
                }
            },
        )
    }

    private fun show(comments: List<TodoistComment>) = _uiState.update {
        it.copy(comments = CommentsState.Loaded(commentViews(comments, LocalDate.now(zone()), zone())))
    }

    private suspend fun readCommentCache(): Map<String, List<TodoistComment>>? =
        runCatching { dataStore.data.first()[TodoistPreferences.COMMENTS_JSON] }.getOrNull()
            ?.let { raw -> runCatching { json.decodeFromString<Map<String, List<TodoistComment>>>(raw) }.getOrNull() }

    private suspend fun persist(comments: List<TodoistComment>) {
        runCatching {
            dataStore.edit { prefs ->
                val all = prefs[TodoistPreferences.COMMENTS_JSON]
                    ?.let { raw -> runCatching { json.decodeFromString<Map<String, List<TodoistComment>>>(raw) }.getOrNull() }
                    .orEmpty()
                prefs[TodoistPreferences.COMMENTS_JSON] = json.encodeToString(withCachedComments(all, taskId, comments))
            }
        }.onFailure { Log.w(TAG, "couldn't save comments", it) }
    }

    // queued rather than sent here, so it works offline; the home screen syncs it
    fun complete() = _uiState.update { it.copy(result = TaskDetailResult.Completed) }

    private var undoWindow: Job? = null

    /**
     * The heading's ○ / ●, or UNDO: returns what to tell the owner straight away (the screen stays
     * open), or null. ○ completes here with the undo window, as on a row, and the screen closes
     * when the window ends (as the row leaves the list). Inside the window, ● and UNDO take it back
     * here; a completion queued before the screen opened goes back to the list with UNDO, as before.
     */
    fun tapMark(): TaskDetailResult? {
        val state = _uiState.value
        return when (detailMarkTap(state.task.content, state.completionPending, state.undoWindowOpen)) {
            DetailMarkTap.CompleteHere -> {
                _uiState.update { it.copy(completionPending = true, undoWindowOpen = true) }
                undoWindow = viewModelScope.launch {
                    delay(COMPLETE_UNDO_WINDOW)
                    _uiState.update { it.copy(undoWindowOpen = false, closing = true) }
                }
                TaskDetailResult.CompletedFromList
            }
            DetailMarkTap.UndoHere -> {
                undoWindow?.cancel()
                undoWindow = null
                _uiState.update { it.copy(completionPending = false, undoWindowOpen = false) }
                TaskDetailResult.UndoComplete
            }
            DetailMarkTap.UndoAndClose -> {
                _uiState.update { it.copy(result = TaskDetailResult.UndoComplete) }
                null
            }
            null -> null
        }
    }

    fun dismissReminder() = _uiState.update { it.copy(result = TaskDetailResult.Dismissed) }

    /** SNOOZE: a fixed length straight away, or the choices when the setting says to ask. */
    fun snooze() {
        viewModelScope.launch {
            val fixed = store.snoozeMode.first().fixedOption()
            if (fixed == null) _uiState.update { it.copy(choosingSnooze = true) } else snoozeFor(fixed)
        }
    }

    fun snoozeFor(option: SnoozeOption) = _uiState.update {
        it.copy(choosingSnooze = false, result = TaskDetailResult.Snoozed(snoozeUntil(option, clock(), zone())))
    }

    fun cancelSnoozeChoice() = _uiState.update { it.copy(choosingSnooze = false) }

    /** RESCHEDULE: the calendar, on the month of [currentDay] (the task's due date), else this month. */
    fun openReschedule(currentDay: LocalDate?) = _uiState.update {
        it.copy(choosingDate = true, calendarMonth = YearMonth.from(currentDay ?: LocalDate.now(zone())))
    }

    fun changeCalendarMonth(by: Long) = _uiState.update { it.copy(calendarMonth = it.calendarMonth.plusMonths(by)) }

    /** A day was picked ([date]), or NO DATE (null): queued by the home screen, like COMPLETE. */
    fun reschedule(date: LocalDate?) = _uiState.update {
        it.copy(choosingDate = false, result = TaskDetailResult.Rescheduled(date))
    }

    fun cancelReschedule() = _uiState.update { it.copy(choosingDate = false) }

    // back from the snooze choices or the calendar returns to the task, not the list
    override fun onBackPressed(): Boolean {
        val state = _uiState.value
        when {
            state.choosingDate -> cancelReschedule()
            state.choosingSnooze -> cancelSnoozeChoice()
            else -> return false
        }
        return true
    }

    override fun onCleared() {
        super.onCleared()
        api.close()
    }

    private companion object {
        const val TAG = "TaskDetail"
    }
}

/**
 * One task's details, with RESCHEDULE and COMPLETE (as calendar and check icons); a task titled
 * `* …` can't be completed, so it has no COMPLETE. A task pinned by
 * a fired reminder ([pinned]) also gets SNOOZE and DISMISS. A task completed here but not yet
 * synced ([completionPending]) gets only UNDO. The pencil (top right) opens the Edit task form;
 * a saved edit goes to [onEdited] and shows here at once. The heading's ○ completes the task as a
 * row's does (see [TaskDetailViewModel.tapMark]), told to [onMarkTap] while the screen stays open.
 * Returns a [TaskDetailOutcome].
 */
class TaskDetailScreen(
    sealedActivity: SealedLightActivity,
    private val task: TodoistTask,
    /** Fallback for the Project line when [lookups] don't have the project (not synced yet). */
    private val projectName: String?,
    private val pinned: Boolean,
    private val completionPending: Boolean = false,
    private val lookups: Lookups = Lookups(),
    private val onEdited: OnTaskEdited = { _, _ -> },
    /** The heading's circle: [TaskDetailResult.CompletedFromList] or [TaskDetailResult.UndoComplete], at once. */
    private val onMarkTap: OnDetailResult = { _, _ -> },
) : LightScreen<TaskDetailOutcome, TaskDetailViewModel>(sealedActivity) {

    override val viewModelClass: Class<TaskDetailViewModel>
        get() = TaskDetailViewModel::class.java

    override fun createViewModel(): TaskDetailViewModel = TaskDetailViewModel(lightContext.dataStore, task, pinned, completionPending)

    // the task as shown (edits included), so the owner queues the task as it is now
    private fun tapMark() {
        val task = viewModel.uiState.value.task
        viewModel.tapMark()?.let { onMarkTap(task, it) }
    }

    private fun openEdit() {
        navigateTo({ EditTaskScreen(it, lookups, viewModel.editDraft()) }) { final ->
            viewModel.applyEdit(final)?.let { (before, edit) -> onEdited(before, edit) }
        }
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        val task = state.task

        LaunchedEffect(state.result) {
            state.result?.let { goBack(TaskDetailOutcome(state.task, it)) }
        }
        // the owner already has the completion (see tapMark): nothing to return
        LaunchedEffect(state.closing) {
            if (state.closing) goBack()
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
                        // a completion waiting to sync can only be undone
                        rightButton = if (state.completionPending) null else LightBarButton.LightIcon(
                            icon = LightIcons.PENCIL,
                            onClick = ::openEdit,
                            contentDescription = "Edit task",
                        ),
                        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        DetailHeading(task, state.completionPending, onMarkTap = ::tapMark)
                        // right under the title, as in Todoist
                        if (task.description.isNotBlank()) {
                            MarkdownText(
                                markdown = readableText(task.description),
                                variant = LightTextVariant.Copy,
                                blocks = true,
                                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                            )
                        }
                        if (state.completionPending) DetailLine("Status", COMPLETION_PENDING_STATUS)
                        detailLines(
                            task,
                            lookups.project(task.projectId)?.name ?: projectName,
                            LocalDate.now(),
                            sectionName = lookups.section(task.sectionId)?.name,
                            assigneeName = task.assigneeId?.let { assigneeValue(TaskDraft(assigneeId = it), lookups) },
                        ).forEach { (label, value) ->
                            DetailLine(label, value)
                        }
                        Comments(state.comments)
                    }

                    LightBottomBar(
                        items = detailActions(state.completionPending, state.pinned, isCompletable(task.content)).map { action ->
                            // icons throughout: the words don't fit the pinned bar on the LP3
                            when (action) {
                                null -> null
                                DetailAction.Snooze -> LightBarButton.LightIcon(
                                    icon = LightIcons.ALARM,
                                    onClick = viewModel::snooze,
                                    contentDescription = "Snooze",
                                )
                                DetailAction.Reschedule -> LightBarButton.Icon(
                                    painter = rememberCalendarIconPainter(),
                                    onClick = { viewModel.openReschedule(currentDueDay(task.due, ZoneId.systemDefault())) },
                                    contentDescription = "Reschedule",
                                )
                                DetailAction.Dismiss -> LightBarButton.LightIcon(
                                    icon = LightIcons.CLOSE,
                                    onClick = viewModel::dismissReminder,
                                    contentDescription = "Dismiss reminder",
                                )
                                DetailAction.Complete -> LightBarButton.LightIcon(
                                    icon = LightIcons.ACCEPT,
                                    onClick = viewModel::complete,
                                    contentDescription = "Complete",
                                )
                                // the same as tapping ●
                                DetailAction.Undo -> LightBarButton.Text(text = "UNDO", onClick = ::tapMark)
                            }
                        },
                    )
                }

                if (state.choosingSnooze) {
                    SnoozeChoices(onChoose = viewModel::snoozeFor, onCancel = viewModel::cancelSnoozeChoice)
                }

                if (state.choosingDate) {
                    DatePicker(
                        month = state.calendarMonth,
                        selected = currentDueDay(task.due, ZoneId.systemDefault()),
                        today = LocalDate.now(),
                        onChoose = viewModel::reschedule,
                        onChangeMonth = viewModel::changeCalendarMonth,
                        onBack = viewModel::cancelReschedule,
                        title = "Reschedule",
                        // nothing to clear on a task with no date
                        bottomBar = if (task.due == null) null else listOf(
                            null,
                            LightBarButton.Text(text = "NO DATE", onClick = { viewModel.reschedule(null) }),
                            null,
                        ),
                    )
                }
            }
        }
    }
}

internal const val COMPLETION_PENDING_STATUS = "Completed, not synced yet"

/**
 * The title, after its mark (○ / ● / ⊘). The mark is a button like a row's ([onMarkTap]), except
 * ⊘; ● strikes the title through and lightens it, as on the row.
 */
@Composable
private fun DetailHeading(task: TodoistTask, completionPending: Boolean, onMarkTap: () -> Unit) {
    val isButton = markTap(task.content, completionPending) != null
    Row(modifier = Modifier.padding(bottom = 0.6f.gridUnitsAsDp())) {
        LightText(
            text = completionMark(task.content, completionPending),
            variant = LightTextVariant.Heading,
            modifier = Modifier
                .then(if (isButton) Modifier.lightClickable(onClick = onMarkTap) else Modifier)
                // the padding is inside the click area: a bigger target than the glyph
                .padding(end = 0.5f.gridUnitsAsDp(), bottom = 0.4f.gridUnitsAsDp()),
        )
        MarkdownText(
            markdown = taskTitle(task.content),
            variant = LightTextVariant.Heading,
            strikethrough = completionPending,
            lighten = completionPending,
            modifier = Modifier
                .weight(1f)
                .padding(bottom = 0.4f.gridUnitsAsDp()),
        )
    }
}

/** What tapping the detail heading's mark (or UNDO) does. */
internal enum class DetailMarkTap {
    /** ○: complete with the undo window, staying on the screen until it ends. */
    CompleteHere,

    /** ● (or UNDO) inside that window: take it back and stay. */
    UndoHere,

    /** ● (or UNDO) on a completion queued before the screen opened: take it back and go back, as UNDO did. */
    UndoAndClose,
}

/** [markTap] on the detail screen, where [undoWindowOpen] means ○ was tapped here; null for ⊘ (no button). */
internal fun detailMarkTap(content: String, completionPending: Boolean, undoWindowOpen: Boolean): DetailMarkTap? =
    when (markTap(content, completionPending)) {
        MarkTap.Complete -> DetailMarkTap.CompleteHere
        MarkTap.Undo -> if (undoWindowOpen) DetailMarkTap.UndoHere else DetailMarkTap.UndoAndClose
        null -> null
    }

/** A button on the detail screen's bottom bar. */
internal enum class DetailAction { Snooze, Reschedule, Dismiss, Complete, Undo }

/**
 * The detail screen's bottom bar, left to right; null is an empty slot (to centre a lone button).
 * A completion waiting to sync gets only UNDO. A `* ` task ([completable] false) never gets
 * COMPLETE, Todoist's rule; a pinned one keeps SNOOZE and DISMISS to clear its pin.
 */
internal fun detailActions(completionPending: Boolean, pinned: Boolean, completable: Boolean): List<DetailAction?> {
    val complete = DetailAction.Complete.takeIf { completable }
    return when {
        completionPending -> listOf(null, DetailAction.Undo, null)
        pinned -> listOfNotNull(DetailAction.Snooze, DetailAction.Reschedule, DetailAction.Dismiss, complete)
        complete != null -> listOf(DetailAction.Reschedule, complete)
        else -> listOf(null, DetailAction.Reschedule, null)
    }
}

/**
 * The label/value lines under the title, skipping anything the task doesn't have. [sectionName]
 * goes after the project ("Personal / Health"); [assigneeName] only for an assigned task.
 */
internal fun detailLines(
    task: TodoistTask,
    projectName: String?,
    today: LocalDate,
    sectionName: String? = null,
    assigneeName: String? = null,
): List<Pair<String, String>> =
    buildList {
        task.due?.let { due ->
            formatDueDetail(due, today)?.let { add("Due" to it) }
            // the phrasing the user typed, e.g. "every Monday": only worth showing for repeats
            if (due.isRecurring && !due.string.isNullOrBlank()) add("Repeats" to due.string)
        }
        priorityLabel(task.priority)?.let { add("Priority" to it) }
        projectName?.takeIf { it.isNotBlank() }?.let { project ->
            add("Project" to (sectionName?.takeIf { it.isNotBlank() }?.let { "$project / $it" } ?: project))
        }
        assigneeName?.let { add("Assignee" to it) }
        if (task.labels.isNotEmpty()) add("Labels" to task.labels.joinToString(", "))
    }

/** The snooze lengths, over the detail screen (snooze setting: ask each time). */
@Composable
private fun SnoozeChoices(onChoose: (SnoozeOption) -> Unit, onCancel: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = onCancel,
                contentDescription = "Cancel snooze",
            ),
            center = LightTopBarCenter.Text("Snooze"),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        SnoozeOption.entries.forEach { option ->
            LightText(
                text = option.label,
                variant = LightTextVariant.Heading,
                modifier = Modifier
                    .fillMaxWidth()
                    .lightClickable(onClick = { onChoose(option) })
                    .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
            )
        }
    }
}

/**
 * COMMENTS under the description: each one's date, text and attachment name. Nothing while
 * loading or when there are none, since most tasks have none and a placeholder would flash.
 */
@Composable
private fun Comments(state: CommentsState) {
    val message = when (state) {
        CommentsState.Loading -> return
        is CommentsState.Loaded -> if (state.comments.isEmpty()) return else null
        CommentsState.Offline -> COMMENTS_OFFLINE_MESSAGE
        CommentsState.Failed -> COMMENTS_FAILED_MESSAGE
    }
    LightText(
        text = COMMENTS_HEADER,
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier.padding(top = 1f.gridUnitsAsDp(), bottom = 0.25f.gridUnitsAsDp()),
    )
    if (message != null) {
        LightText(
            text = message,
            variant = LightTextVariant.Copy,
            lighten = true,
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        return
    }
    (state as CommentsState.Loaded).comments.forEach { comment ->
        Column(modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp())) {
            comment.posted?.let { LightText(text = it, variant = LightTextVariant.Detail, lighten = true) }
            if (comment.text.isNotBlank()) MarkdownText(markdown = comment.text, variant = LightTextVariant.Copy, blocks = true)
            // a name only: attachments can't be opened from the phone
            comment.attachment?.let {
                LightText(text = "$ATTACHMENT_PREFIX$it", variant = LightTextVariant.Copy, lighten = true)
            }
        }
    }
}

internal const val COMMENTS_HEADER = "COMMENTS"
internal const val ATTACHMENT_PREFIX = "Attached: "
internal const val COMMENTS_OFFLINE_MESSAGE = "Comments can't load offline."
internal const val COMMENTS_FAILED_MESSAGE = "Couldn't load comments."

@Composable
private fun DetailLine(label: String, value: String) {
    Column(modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp())) {
        LightText(text = label, variant = LightTextVariant.Detail, lighten = true)
        LightText(text = value, variant = LightTextVariant.Copy)
    }
}
