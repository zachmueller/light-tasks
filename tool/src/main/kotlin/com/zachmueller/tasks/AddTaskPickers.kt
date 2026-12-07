package com.zachmueller.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightBottomBarItem
import com.thelightphone.sdk.ui.LightIcon
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightLazyScrollView
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth

/*
 * The add form's pickers, drawn over it by AddTaskScreen. A selected item is drawn inverted
 * (light on dark, or the reverse), the same way everywhere.
 */

/** A full-screen picker: back + title on top, [bottomBar] (if any) at the bottom. */
@Composable
private fun PickerFrame(
    title: String,
    onBack: () -> Unit,
    bottomBar: List<LightBottomBarItem?>? = null,
    scroll: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack, contentDescription = "Back"),
            center = LightTopBarCenter.Text(title),
            modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
        )
        val body = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp())
        if (scroll) LightScrollView(modifier = body, content = content) else Column(modifier = body, content = content)
        bottomBar?.let { LightBottomBar(items = it) }
    }
}

/** One choice in a list; [selected] is drawn inverted, [depth] indents sub-projects. */
@Composable
private fun ChoiceRow(text: String, selected: Boolean, onClick: () -> Unit, depth: Int = 0) {
    val colors = LightThemeTokens.colors
    LightText(
        text = text,
        variant = LightTextVariant.Copy,
        color = if (selected) colors.background else null,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .padding(start = (depth * 1f).gridUnitsAsDp())
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .then(if (selected) Modifier.background(colors.content) else Modifier)
            .padding(horizontal = 0.25f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
    )
}

@Composable
private fun EmptyNote(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Detail,
        lighten = true,
        modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
    )
}

@Composable
internal fun ProjectPicker(
    lookups: Lookups,
    selected: String?,
    onChoose: (String?) -> Unit,
    onBack: () -> Unit,
    allowNotSet: Boolean = true,
) {
    PickerFrame(title = "Project", onBack = onBack) {
        if (allowNotSet) ChoiceRow(NOT_SET, selected == null, { onChoose(null) })
        val projects = lookups.orderedProjects()
        projects.forEach { (project, depth) ->
            ChoiceRow(project.name, project.id == selected, { onChoose(project.id) }, depth)
        }
        if (projects.isEmpty()) EmptyNote(NO_LOOKUPS_NOTE)
    }
}

@Composable
internal fun SectionPicker(sections: List<TodoistSection>, selected: String?, onChoose: (String?) -> Unit, onBack: () -> Unit) {
    PickerFrame(title = "Section", onBack = onBack) {
        ChoiceRow("No section", selected == null, { onChoose(null) })
        sections.forEach { ChoiceRow(it.name, it.id == selected, { onChoose(it.id) }) }
    }
}

@Composable
internal fun DuePicker(
    due: DueChoice?,
    today: LocalDate,
    onDate: () -> Unit,
    onTime: () -> Unit,
    onRepeat: () -> Unit,
    onClear: () -> Unit,
    onDone: () -> Unit,
) {
    PickerFrame(
        title = "Due",
        onBack = onDone,
        bottomBar = listOf(
            LightBarButton.Text(text = "CLEAR", onClick = onClear),
            null,
            LightBarButton.Text(text = "DONE", onClick = onDone),
        ),
    ) {
        FormRow("Date", due?.let { formatDayWithYear(it.localDate, today) } ?: NOT_SET, onDate)
        FormRow("Time", due?.localTime?.let(::formatTime) ?: "All day", onTime)
        FormRow("Repeat", repeatLabel(due?.repeat ?: Repeat.Never, due?.localDate ?: today, due?.existingRepeat), onRepeat)
    }
}

@Composable
internal fun DatePicker(
    month: YearMonth,
    selected: LocalDate?,
    today: LocalDate,
    onChoose: (LocalDate) -> Unit,
    onChangeMonth: (Long) -> Unit,
    onBack: () -> Unit,
    title: String = "Date",
    bottomBar: List<LightBottomBarItem?>? = null,
) {
    PickerFrame(title = title, onBack = onBack, bottomBar = bottomBar, scroll = false) {
        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 0.5f.gridUnitsAsDp())) {
            quickDates(today).forEach { (label, date) ->
                LightText(
                    text = label,
                    variant = LightTextVariant.Detail,
                    underline = true,
                    align = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .lightClickable(onClick = { onChoose(date) })
                        .padding(vertical = 0.4f.gridUnitsAsDp()),
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MonthArrow("‹", "Previous month") { onChangeMonth(-1) }
            LightText(
                text = monthTitle(month),
                variant = LightTextVariant.Copy,
                align = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            MonthArrow("›", "Next month") { onChangeMonth(1) }
        }
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 0.25f.gridUnitsAsDp())) {
            listOf("S", "M", "T", "W", "T", "F", "S").forEach {
                LightText(text = it, variant = LightTextVariant.Detail, lighten = true, align = TextAlign.Center, modifier = Modifier.weight(1f))
            }
        }
        monthGrid(month).forEach { week ->
            Row(modifier = Modifier.fillMaxWidth()) {
                week.forEach { day -> DayCell(day, day == selected, day == today, day != null && day < today) { day?.let(onChoose) } }
            }
        }
    }
}

@Composable
private fun RowScope.MonthArrow(symbol: String, description: String, onClick: () -> Unit) {
    LightText(
        text = symbol,
        variant = LightTextVariant.Heading,
        align = TextAlign.Center,
        modifier = Modifier
            .width(3f.gridUnitsAsDp())
            .lightClickable(onClickLabel = description, onClick = onClick)
            .padding(vertical = 0.25f.gridUnitsAsDp()),
    )
}

@Composable
private fun RowScope.DayCell(day: LocalDate?, selected: Boolean, isToday: Boolean, past: Boolean, onClick: () -> Unit) {
    val colors = LightThemeTokens.colors
    Box(
        modifier = Modifier
            .weight(1f)
            .height(2f.gridUnitsAsDp())
            .then(if (day != null) Modifier.lightClickable(onClick = onClick) else Modifier)
            .then(if (selected) Modifier.background(colors.content) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (day != null) {
            LightText(
                text = day.dayOfMonth.toString(),
                variant = LightTextVariant.Copy,
                align = TextAlign.Center,
                underline = isToday,
                lighten = past && !selected,
                color = if (selected) colors.background else null,
            )
        }
    }
}

private const val WHEEL_ITEM_UNITS = 2f

/** Hours 1–12, minutes 00–59 and AM/PM, side by side; SET applies, CLEAR makes it all day. */
@Composable
internal fun TimePicker(initial: LocalTime?, onSet: (LocalTime?) -> Unit, onBack: () -> Unit) {
    val (h0, m0, pm0) = twelveHourOf(initial ?: LocalTime.of(9, 0))
    var hour by remember { mutableIntStateOf(h0) }
    var minute by remember { mutableIntStateOf(m0) }
    var pm by remember { mutableStateOf(pm0) }

    PickerFrame(
        title = formatTime(timeOf(hour, minute, pm)),
        onBack = onBack,
        scroll = false,
        bottomBar = listOf(
            LightBarButton.Text(text = "CLEAR", onClick = { onSet(null) }),
            null,
            LightBarButton.Text(text = "SET", onClick = { onSet(timeOf(hour, minute, pm)) }),
        ),
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            Wheel(values = (1..12).map { it.toString() }, selectedIndex = hour - 1, onSelect = { hour = it + 1 })
            Spacer(Modifier.width(0.5f.gridUnitsAsDp()))
            Wheel(values = (0..59).map(::twoDigits), selectedIndex = minute, onSelect = { minute = it })
            Spacer(Modifier.width(0.5f.gridUnitsAsDp()))
            Column(modifier = Modifier.weight(1f)) {
                listOf(false to "AM", true to "PM").forEach { (isPm, label) ->
                    WheelItem(label, selected = pm == isPm) { pm = isPm }
                }
            }
        }
    }
}

/** A scrolling column of values; opens with the selected one in view. */
@Composable
private fun RowScope.Wheel(values: List<String>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = (selectedIndex - 2).coerceAtLeast(0))
    LightLazyScrollView(
        modifier = Modifier.weight(1f).fillMaxSize(),
        listState = listState,
        uniformItemHeightGridUnits = WHEEL_ITEM_UNITS,
    ) {
        itemsIndexed(values) { index, value -> WheelItem(value, index == selectedIndex) { onSelect(index) } }
    }
}

@Composable
private fun WheelItem(text: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LightThemeTokens.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(WHEEL_ITEM_UNITS.gridUnitsAsDp())
            .lightClickable(onClick = onClick)
            .then(if (selected) Modifier.background(colors.content) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = text,
            variant = LightTextVariant.Heading,
            align = TextAlign.Center,
            color = if (selected) colors.background else null,
        )
    }
}

@Composable
internal fun RepeatPicker(
    date: LocalDate,
    selected: Repeat,
    onChoose: (Repeat) -> Unit,
    onBack: () -> Unit,
    /** An edited repeating task's own pattern, offered first so it can be kept (or picked again). */
    existing: String? = null,
) {
    PickerFrame(title = "Repeat", onBack = onBack) {
        if (existing != null) {
            ChoiceRow(repeatLabel(Repeat.Existing, date, existing), selected == Repeat.Existing, { onChoose(Repeat.Existing) })
        }
        Repeat.presets.forEach { ChoiceRow(repeatLabel(it, date), it == selected, { onChoose(it) }) }
    }
}

/** P1 (urgent) to P4 (normal); "Not set" first when adding, so the title (or P4) decides. */
@Composable
internal fun PriorityPicker(selected: Int?, allowNotSet: Boolean, onChoose: (Int?) -> Unit, onBack: () -> Unit) {
    PickerFrame(title = "Priority", onBack = onBack) {
        if (allowNotSet) ChoiceRow(NOT_SET, selected == null, { onChoose(null) })
        PRIORITY_CHOICES.forEach { (label, value) -> ChoiceRow(label, value == selected, { onChoose(value) }) }
    }
}

@Composable
internal fun AssigneePicker(
    assignees: List<TodoistCollaborator>,
    meId: String?,
    selected: String?,
    onChoose: (String?) -> Unit,
    onBack: () -> Unit,
) {
    PickerFrame(title = "Assignee", onBack = onBack) {
        ChoiceRow("Unassigned", selected == null, { onChoose(null) })
        assignees.forEach {
            val name = if (it.id == meId) "Me" else it.fullName.ifBlank { it.email }
            ChoiceRow(name, it.id == selected, { onChoose(it.id) })
        }
    }
}

/** A checklist of labels, "New label…" first; DONE (or back) returns to the form. */
@Composable
internal fun LabelsPicker(
    choices: List<String>,
    checked: Set<String>,
    onToggle: (String) -> Unit,
    onNew: () -> Unit,
    onDone: () -> Unit,
) {
    PickerFrame(
        title = "Labels",
        onBack = onDone,
        bottomBar = listOf(null, LightBarButton.Text(text = "DONE", onClick = onDone), null),
    ) {
        LightText(
            text = "New label…",
            variant = LightTextVariant.Copy,
            underline = true,
            modifier = Modifier
                .fillMaxWidth()
                .lightClickable(onClick = onNew)
                .padding(vertical = 0.5f.gridUnitsAsDp()),
        )
        choices.forEach { name ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .lightClickable(onClick = { onToggle(name) })
                    .padding(vertical = 0.4f.gridUnitsAsDp()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LightIcon(
                    icon = if (name in checked) LightIcons.SELECT_ON else LightIcons.SELECT_OFF,
                    contentDescription = if (name in checked) "Checked" else "Not checked",
                )
                Spacer(Modifier.width(0.5f.gridUnitsAsDp()))
                LightText(text = name, variant = LightTextVariant.Copy, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (choices.isEmpty()) EmptyNote("No labels yet.")
    }
}

private const val NO_LOOKUPS_NOTE = "No projects yet. They load once Tasks reaches Todoist."
