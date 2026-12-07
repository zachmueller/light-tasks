package com.zachmueller.tasks

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Pure, Android-free: one project's tasks as the project view lists them (unit-tested in
 * ProjectTasksTest). Mirrors Todoist's project view: tasks in no section first, then each
 * section in order; within each, Todoist's manual order with sub-tasks under their parent.
 */

/** A task row in a project; [depth] indents sub-tasks under their parent. */
data class ProjectRow(
    val task: TodoistTask,
    val depth: Int,
    /** "Today", "Fri 12/11", …; null for undated tasks. */
    val dueLabel: String?,
    /** Completed on this phone, not yet synced: shown struck through, with UNDO on its detail. */
    val completionPending: Boolean = false,
)

/** Rows under a section heading; [header] is null for the tasks in no section (listed first). */
data class ProjectSection(
    val header: String?,
    val rows: List<ProjectRow>,
)

private val SHORT_DUE_FORMAT = DateTimeFormatter.ofPattern("EEE M/d", Locale.US)
private val SHORT_DUE_OTHER_YEAR_FORMAT = DateTimeFormatter.ofPattern("M/d/yy", Locale.US)

/**
 * [tasks] (all of one project's) grouped under [sections] (that project's). Empty sections are
 * left out; a task whose section isn't known (archived, or lookups not fetched yet) goes with
 * the unsectioned ones, and a sub-task whose parent isn't in the same group shows at the top level.
 */
fun buildProjectSections(
    tasks: List<TodoistTask>,
    sections: List<TodoistSection>,
    pending: List<PendingAction>,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
    /** This project: a task an edit moves elsewhere leaves the list straight away. */
    projectId: String? = null,
): List<ProjectSection> {
    // queued reschedules and edits show straight away
    val tasks = withPendingChanges(tasks, pending, zone)
        .filter { projectId == null || it.projectId == null || it.projectId == projectId }
    val completing = pending.filterIsInstance<PendingAction.Complete>().map { it.task.id }.toSet()
    val knownSections = sections.map { it.id }.toSet()
    val bySection = tasks.groupBy { it.sectionId?.takeIf { id -> id in knownSections } }

    fun rowsOf(group: List<TodoistTask>): List<ProjectRow> {
        val ids = group.map { it.id }.toSet()
        val children = group.groupBy { task -> task.parentId?.takeIf { it in ids && it != task.id } }
        val out = mutableListOf<ProjectRow>()
        val placed = mutableSetOf<String>()
        fun place(task: TodoistTask, depth: Int) {
            if (!placed.add(task.id)) return
            out += ProjectRow(task, depth, formatShortDue(task.due, today, zone), task.id in completing)
            children[task.id].orEmpty().sortedWith(MANUAL_ORDER).forEach { place(it, depth + 1) }
        }
        children[null].orEmpty().sortedWith(MANUAL_ORDER).forEach { place(it, 0) }
        // a parent loop (shouldn't happen) would hide its tasks: list them at the top level
        group.filter { it.id !in placed }.sortedWith(MANUAL_ORDER).forEach { place(it, 0) }
        return out
    }

    val unsectioned = bySection[null].orEmpty()
    return buildList {
        if (unsectioned.isNotEmpty()) add(ProjectSection(header = null, rows = rowsOf(unsectioned)))
        sections.sortedBy { it.sectionOrder }.forEach { section ->
            val group = bySection[section.id].orEmpty()
            if (group.isNotEmpty()) add(ProjectSection(header = section.name, rows = rowsOf(group)))
        }
    }
}

private val MANUAL_ORDER = compareBy<TodoistTask> { it.childOrder }.thenBy { it.content.lowercase(Locale.US) }

/** The date in front of a task in the project view: "Yesterday", "Today", "Tomorrow", "Fri 12/11", "1/4/27". */
fun formatShortDue(due: TodoistDue?, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): String? {
    val (date, _) = due?.let { parseDueDate(it.date, zone) } ?: return null
    return when {
        date == today.minusDays(1) -> "Yesterday"
        date == today -> "Today"
        date == today.plusDays(1) -> "Tomorrow"
        date.year == today.year -> date.format(SHORT_DUE_FORMAT)
        else -> date.format(SHORT_DUE_OTHER_YEAR_FORMAT)
    }
}

/** A project screen's title: its name, then "(offline)" if the fetch failed or "…" while one runs. */
fun projectTitle(name: String, offline: Boolean, refreshing: Boolean): String = when {
    offline -> "$name (offline)"
    refreshing -> "$name…"
    else -> name
}
