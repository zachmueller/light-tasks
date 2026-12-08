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
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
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
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.util.Locale

/** A picker over the form; they stack (Due → Date), and back closes the top one. */
sealed class Picker {
    data object Project : Picker()
    data class Section(val projectId: String) : Picker()
    data object Due : Picker()
    data class Date(val month: YearMonth) : Picker()
    data object Time : Picker()
    data object Repeat : Picker()
    data object Assignee : Picker()
    data object Labels : Picker()
    data object Priority : Picker()
}

data class AddTaskUiState(
    val draft: TaskDraft = TaskDraft(),
    /** Open pickers, the top one last. */
    val pickers: List<Picker> = emptyList(),
    /** Set when the screen should close and add (or save) this. */
    val result: TaskDraft? = null,
    /** Edit task only: showing "Discard changes?" (back was pressed with unsaved changes). */
    val confirmingDiscard: Boolean = false,
    /** Set when the screen should close with nothing to add or save. */
    val closed: Boolean = false,
)

/**
 * The add form's state, and the Edit task form's when [initial] is set (the task's values, see
 * [editDraftOf]). Pure apart from [LightViewModel], so the picker rules (a project with
 * sections asks for one, a time or repeat needs a date, …) are unit-tested in NewTaskTest and
 * EditTaskTest.
 */
class AddTaskViewModel(
    val lookups: Lookups,
    private val initial: TaskDraft? = null,
    private val today: () -> LocalDate = LocalDate::now,
) : LightViewModel<TaskDraft>() {
    private val _uiState = MutableStateFlow(AddTaskUiState(draft = initial ?: TaskDraft()))
    val uiState: StateFlow<AddTaskUiState> = _uiState.asStateFlow()

    /** Editing a task rather than adding one: no "Not set" project, SAVE, and a discard check. */
    val editing: Boolean get() = initial != null

    /** An edited task's own repeat phrase, offered above the presets (see [Repeat.Existing]). */
    val existingRepeat: String? = initial?.due?.existingRepeat

    /** Edit task: whether anything differs from the task as it was opened. */
    fun hasChanges(): Boolean = initial != null && draftChanged(initial, _uiState.value.draft)

    /** The title editor opens by itself once, when the form first shows. */
    var titlePrompted = false

    private val draft get() = _uiState.value.draft

    private fun edit(transform: (TaskDraft) -> TaskDraft) = _uiState.update { it.copy(draft = transform(it.draft)) }

    private fun push(picker: Picker) = _uiState.update { it.copy(pickers = it.pickers + picker) }

    private fun pop() = _uiState.update { it.copy(pickers = it.pickers.dropLast(1)) }

    private fun replaceTop(picker: Picker) = _uiState.update { it.copy(pickers = it.pickers.dropLast(1) + picker) }

    fun setTitle(text: String) = edit { it.copy(title = text.trim()) }

    fun setDescription(text: String) = edit { it.copy(description = text.trim()) }

    /** The Assignee row only shows for a shared project picked on the form. */
    fun assignees(): List<TodoistCollaborator> = lookups.assigneesOf(draft.projectId)

    // project → section

    fun openProject() = push(Picker.Project)

    /** Null = not set (the title or Inbox decides). A project with sections asks for one next. */
    fun chooseProject(projectId: String?) {
        edit { d ->
            val keepAssignee = d.assigneeId != null && lookups.assigneesOf(projectId).any { it.id == d.assigneeId }
            d.copy(projectId = projectId, sectionId = null, assigneeId = d.assigneeId.takeIf { keepAssignee })
        }
        if (projectId != null && lookups.sectionsOf(projectId).isNotEmpty()) replaceTop(Picker.Section(projectId)) else pop()
    }

    fun chooseSection(sectionId: String?) {
        edit { it.copy(sectionId = sectionId) }
        pop()
    }

    // due: date, time, repeat

    /** With no date yet, the calendar opens straight away (over the Due picker it returns to). */
    fun openDue() {
        push(Picker.Due)
        if (draft.due == null) openDate()
    }

    fun openDate() = push(Picker.Date(YearMonth.from(draft.due?.localDate ?: today())))

    fun changeMonth(by: Long) {
        val top = _uiState.value.pickers.lastOrNull() as? Picker.Date ?: return
        replaceTop(Picker.Date(top.month.plusMonths(by)))
    }

    fun chooseDate(date: LocalDate) {
        edit { d -> d.copy(due = (d.due ?: DueChoice(date.toString())).copy(date = date.toString())) }
        pop()
    }

    fun openTime() = push(Picker.Time)

    /** Null clears the time (all day). A time without a date means today. */
    fun chooseTime(time: LocalTime?) {
        edit { d -> d.copy(due = dueOrToday(d).copy(time = time?.toString())) }
        pop()
    }

    fun openRepeat() = push(Picker.Repeat)

    fun chooseRepeat(repeat: Repeat) {
        edit { d ->
            val due = dueOrToday(d)
            d.copy(due = if (repeat == Repeat.Existing) due.copy(repeat = repeat, existingRepeat = existingRepeat) else due.copy(repeat = repeat))
        }
        pop()
    }

    fun clearDue() {
        edit { it.copy(due = null) }
        pop()
    }

    private fun dueOrToday(d: TaskDraft) = d.due ?: DueChoice(today().toString())

    // assignee

    fun openAssignee() = push(Picker.Assignee)

    fun chooseAssignee(userId: String?) {
        edit { it.copy(assigneeId = userId) }
        pop()
    }

    // labels

    fun openLabels() = push(Picker.Labels)

    /** Every label the checklist shows: Todoist's, then any typed here. */
    fun labelChoices(): List<String> {
        val known = lookups.labelNames()
        return known + (draft.newLabels + draft.labels).distinct().filter { name -> known.none { it.equals(name, ignoreCase = true) } }
    }

    fun toggleLabel(name: String) = edit { d ->
        if (name in d.labels) d.copy(labels = d.labels - name, newLabels = d.newLabels - name) else d.copy(labels = d.labels + name)
    }

    /** "New label…": checks an existing label of that name, or adds a new one (created on sync). */
    fun addLabel(raw: String) {
        val name = raw.trim().removePrefix("@").trim()
        if (name.isEmpty() || name.any { it.isWhitespace() }) return
        val existing = labelChoices().firstOrNull { it.equals(name, ignoreCase = true) }
        edit { d ->
            when {
                existing != null && existing in d.labels -> d
                existing != null -> d.copy(labels = d.labels + existing)
                else -> d.copy(labels = d.labels + name, newLabels = d.newLabels + name)
            }
        }
    }

    // priority

    fun openPriority() = push(Picker.Priority)

    /** Todoist's API value (4 = P1); null = not set (adding only). */
    fun choosePriority(priority: Int?) {
        edit { it.copy(priority = priority) }
        pop()
    }

    fun closePicker() = pop()

    /** ADD, or SAVE: an edit with nothing changed just closes. */
    fun submit() {
        if (draft.title.isBlank()) return
        if (editing && !hasChanges()) {
            _uiState.update { it.copy(closed = true) }
            return
        }
        _uiState.update { it.copy(result = it.draft) }
    }

    /** The form's back: an edit with unsaved changes asks first; anything else just closes. */
    fun requestClose() {
        if (hasChanges()) _uiState.update { it.copy(confirmingDiscard = true) } else _uiState.update { it.copy(closed = true) }
    }

    fun discardChanges() = _uiState.update { it.copy(confirmingDiscard = false, closed = true) }

    fun keepEditing() = _uiState.update { it.copy(confirmingDiscard = false) }

    // back closes "Discard changes?" (keep editing), then the top picker, then asks before
    // dropping an edit's changes. The SDK asks this on the screen's own goBack too, so a close
    // already decided on (ADD, SAVE, Discard) goes through.
    override fun onBackPressed(): Boolean {
        val state = _uiState.value
        if (state.result != null || state.closed) return false
        when {
            state.confirmingDiscard -> keepEditing()
            state.pickers.isNotEmpty() -> pop()
            hasChanges() -> _uiState.update { it.copy(confirmingDiscard = true) }
            else -> return false
        }
        return true
    }
}

/** The form's row values, for the screen and tests. */
internal fun projectValue(draft: TaskDraft, lookups: Lookups): String {
    val project = lookups.project(draft.projectId)?.name ?: return NOT_SET
    val section = lookups.section(draft.sectionId)?.name ?: return project
    return "$project / $section"
}

internal fun assigneeValue(draft: TaskDraft, lookups: Lookups): String {
    val id = draft.assigneeId ?: return "Unassigned"
    return if (id == lookups.user?.id) "Me" else lookups.collaborator(id)?.fullName ?: "Unassigned"
}

internal const val NOT_SET = "Not set"

/**
 * Add a task: + opens this with the keyboard up for the title (NEXT), then the form for the
 * picks, then ADD. The title is still read by Todoist's quick add; picks win over it.
 * Returns the [TaskDraft] to the home screen, which queues it.
 */
class AddTaskScreen(
    sealedActivity: SealedLightActivity,
    private val lookups: Lookups,
) : TasksScreen<TaskDraft, AddTaskViewModel>(sealedActivity) {

    override val viewModelClass: Class<AddTaskViewModel>
        get() = AddTaskViewModel::class.java

    override fun createViewModel() = AddTaskViewModel(lookups)

    @Composable
    override fun Content() {
        val state by viewModel.uiState.collectAsState()

        LaunchedEffect(Unit) {
            if (!viewModel.titlePrompted) {
                viewModel.titlePrompted = true
                editFormTitle(viewModel, first = true)
            }
        }
        LaunchedEffect(state.result, state.closed) {
            state.result?.let { goBack(it) } ?: if (state.closed) goBack() else Unit
        }

        TaskFormContent(
            heading = "New task",
            submitLabel = "ADD",
            state = state,
            viewModel = viewModel,
            lookups = lookups,
            onBack = { goBack() },
            onTitle = { editFormTitle(viewModel, first = false) },
            onDescription = { editFormDescription(viewModel) },
            onNewLabel = { newFormLabel(viewModel) },
        )
    }
}

/**
 * Edit a task: the add form's rows, filled in from the task ([initial], see [editDraftOf]), with
 * SAVE. Back with unsaved changes asks "Discard changes?". Returns the final [TaskDraft] only when
 * something changed; the detail screen works out what (see [taskEditOf]).
 */
class EditTaskScreen(
    sealedActivity: SealedLightActivity,
    private val lookups: Lookups,
    private val initial: TaskDraft,
) : TasksScreen<TaskDraft, AddTaskViewModel>(sealedActivity) {

    override val viewModelClass: Class<AddTaskViewModel>
        get() = AddTaskViewModel::class.java

    override fun createViewModel() = AddTaskViewModel(lookups, initial)

    @Composable
    override fun Content() {
        val state by viewModel.uiState.collectAsState()

        LaunchedEffect(state.result, state.closed) {
            state.result?.let { goBack(it) } ?: if (state.closed) goBack() else Unit
        }

        TaskFormContent(
            heading = "Edit task",
            submitLabel = "SAVE",
            state = state,
            viewModel = viewModel,
            lookups = lookups,
            onBack = viewModel::requestClose,
            onTitle = { editFormTitle(viewModel, first = false) },
            onDescription = { editFormDescription(viewModel) },
            onNewLabel = { newFormLabel(viewModel) },
        )
    }
}

/** The title editor. [first]: the add form's opening prompt (NEXT), where backing out with nothing typed cancels. */
private fun LightScreen<TaskDraft, AddTaskViewModel>.editFormTitle(viewModel: AddTaskViewModel, first: Boolean) {
    TasksOnScreen.steppingOut()
    editText(
        title = "Task",
        text = viewModel.uiState.value.draft.title,
        singleLine = true,
        submitLabel = if (first) "NEXT" else "SAVE",
    ) { result ->
        when {
            result is LightTextEditResult.Submitted && result.text.isNotBlank() -> viewModel.setTitle(result.text)
            // backing out of the first title, with nothing typed, cancels the add
            first && viewModel.uiState.value.draft.title.isBlank() -> goBack()
        }
    }
}

private fun LightScreen<TaskDraft, AddTaskViewModel>.editFormDescription(viewModel: AddTaskViewModel) {
    TasksOnScreen.steppingOut()
    editText(
        title = "Description",
        text = viewModel.uiState.value.draft.description,
        submitLabel = "SAVE",
    ) { result ->
        if (result is LightTextEditResult.Submitted) viewModel.setDescription(result.text)
    }
}

private fun LightScreen<TaskDraft, AddTaskViewModel>.newFormLabel(viewModel: AddTaskViewModel) {
    TasksOnScreen.steppingOut()
    editText(title = "New label", text = "", singleLine = true, autoCapitalize = false, submitLabel = "ADD") { result ->
        if (result is LightTextEditResult.Submitted) viewModel.addLabel(result.text)
    }
}

/** The form, with the open picker (or "Discard changes?") drawn over it. Shared by New task and Edit task. */
@Composable
private fun TaskFormContent(
    heading: String,
    submitLabel: String,
    state: AddTaskUiState,
    viewModel: AddTaskViewModel,
    lookups: Lookups,
    onBack: () -> Unit,
    onTitle: () -> Unit,
    onDescription: () -> Unit,
    onNewLabel: () -> Unit,
) {
    val themeColors by LightThemeController.colors.collectAsState()
    LightTheme(colors = themeColors) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LightThemeTokens.colors.background),
        ) {
            TaskForm(
                heading = heading,
                submitLabel = submitLabel,
                draft = state.draft,
                lookups = lookups,
                showAssignee = viewModel.assignees().isNotEmpty(),
                onBack = onBack,
                onTitle = onTitle,
                onDescription = onDescription,
                onSubmit = viewModel::submit,
                viewModel = viewModel,
            )

            when (val picker = state.pickers.lastOrNull()) {
                null -> Unit
                Picker.Project -> ProjectPicker(
                    lookups,
                    state.draft.projectId,
                    viewModel::chooseProject,
                    viewModel::closePicker,
                    // a task is always in some project
                    allowNotSet = !viewModel.editing,
                )
                is Picker.Section -> SectionPicker(
                    lookups.sectionsOf(picker.projectId),
                    state.draft.sectionId,
                    viewModel::chooseSection,
                    viewModel::closePicker,
                )
                Picker.Due -> DuePicker(
                    due = state.draft.due,
                    today = LocalDate.now(),
                    onDate = viewModel::openDate,
                    onTime = viewModel::openTime,
                    onRepeat = viewModel::openRepeat,
                    onClear = viewModel::clearDue,
                    onDone = viewModel::closePicker,
                )
                is Picker.Date -> DatePicker(
                    month = picker.month,
                    selected = state.draft.due?.localDate,
                    today = LocalDate.now(),
                    onChoose = viewModel::chooseDate,
                    onChangeMonth = viewModel::changeMonth,
                    onBack = viewModel::closePicker,
                )
                Picker.Time -> TimePicker(
                    initial = state.draft.due?.localTime,
                    onSet = viewModel::chooseTime,
                    onBack = viewModel::closePicker,
                )
                Picker.Repeat -> RepeatPicker(
                    date = state.draft.due?.localDate ?: LocalDate.now(),
                    selected = state.draft.due?.repeat ?: Repeat.Never,
                    existing = viewModel.existingRepeat,
                    onChoose = viewModel::chooseRepeat,
                    onBack = viewModel::closePicker,
                )
                Picker.Assignee -> AssigneePicker(
                    assignees = viewModel.assignees(),
                    meId = lookups.user?.id,
                    selected = state.draft.assigneeId,
                    onChoose = viewModel::chooseAssignee,
                    onBack = viewModel::closePicker,
                )
                Picker.Labels -> LabelsPicker(
                    choices = viewModel.labelChoices(),
                    checked = state.draft.labels.toSet(),
                    onToggle = viewModel::toggleLabel,
                    onNew = onNewLabel,
                    onDone = viewModel::closePicker,
                )
                Picker.Priority -> PriorityPicker(
                    selected = state.draft.priority,
                    allowNotSet = !viewModel.editing,
                    onChoose = viewModel::choosePriority,
                    onBack = viewModel::closePicker,
                )
            }

            if (state.confirmingDiscard) {
                DiscardChanges(onDiscard = viewModel::discardChanges, onKeepEditing = viewModel::keepEditing)
            }
        }
    }
}

@Composable
private fun TaskForm(
    heading: String,
    submitLabel: String,
    draft: TaskDraft,
    lookups: Lookups,
    showAssignee: Boolean,
    onBack: () -> Unit,
    onTitle: () -> Unit,
    onDescription: () -> Unit,
    onSubmit: () -> Unit,
    viewModel: AddTaskViewModel,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack, contentDescription = "Cancel"),
            center = LightTopBarCenter.Text(heading),
            modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
        )
        LightScrollView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp()),
        ) {
            // links read as text here; the editor gets the title as typed
            FormRow("Title", plainText(readableText(draft.title)).ifBlank { "Tap to type" }, onTitle)
            FormRow("Project", projectValue(draft, lookups), viewModel::openProject)
            FormRow("Due", draft.due?.let { formatDueChoice(it, LocalDate.now()) } ?: NOT_SET, viewModel::openDue)
            FormRow("Priority", draft.priority?.let(::priorityName) ?: NOT_SET, viewModel::openPriority)
            if (showAssignee) FormRow("Assignee", assigneeValue(draft, lookups), viewModel::openAssignee)
            FormRow("Labels", draft.labels.joinToString(", ").ifEmpty { "None" }, viewModel::openLabels)
            FormRow("Description", plainText(readableText(draft.description), blocks = true).ifBlank { "None" }, onDescription, maxLines = 2)
        }
        LightBottomBar(
            items = listOf(
                null,
                LightBarButton.Text(text = submitLabel, enabled = draft.title.isNotBlank(), onClick = onSubmit),
                null,
            ),
        )
    }
}

/** Over the Edit task form when back is pressed with unsaved changes; back keeps editing. */
@Composable
private fun DiscardChanges(onDiscard: () -> Unit, onKeepEditing: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onKeepEditing, contentDescription = "Keep editing"),
            center = LightTopBarCenter.Text(DISCARD_TITLE),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        listOf("Discard" to onDiscard, "Keep editing" to onKeepEditing).forEach { (label, onClick) ->
            LightText(
                text = label,
                variant = LightTextVariant.Heading,
                modifier = Modifier
                    .fillMaxWidth()
                    .lightClickable(onClick = onClick)
                    .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.75f.gridUnitsAsDp()),
            )
        }
    }
}

internal const val DISCARD_TITLE = "Discard changes?"

@Composable
internal fun FormRow(label: String, value: String, onClick: () -> Unit, maxLines: Int = 1) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 0.4f.gridUnitsAsDp()),
    ) {
        LightText(text = label, variant = LightTextVariant.Detail, lighten = true)
        LightText(text = value, variant = LightTextVariant.Copy, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

/** "Not synced" detail lines for a queued add's picks; names come from the cached [lookups]. */
internal fun draftLines(draft: TaskDraft, lookups: Lookups, today: LocalDate): List<Pair<String, String>> = buildList {
    if (draft.projectId != null) add("Project" to projectValue(draft, lookups))
    draft.due?.let { add("Due" to formatDueChoice(it, today)) }
    draft.priority?.let { add("Priority" to priorityName(it)) }
    if (draft.assigneeId != null) add("Assignee" to assigneeValue(draft, lookups))
    if (draft.labels.isNotEmpty()) add("Labels" to draft.labels.joinToString(", "))
    if (draft.description.isNotBlank()) add("Description" to draft.description)
}

internal fun twoDigits(n: Int) = String.format(Locale.US, "%02d", n)
