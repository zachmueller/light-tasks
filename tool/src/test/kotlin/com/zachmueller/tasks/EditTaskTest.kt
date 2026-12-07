package com.zachmueller.tasks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EditTaskTest {
    private val newYork = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 12, 7) // a Monday

    private val task = TodoistTask(
        id = "t1",
        content = "Call the dentist",
        description = "Ask about Friday",
        projectId = "home",
        labels = listOf("phone"),
        priority = 3,
        due = TodoistDue(date = "2026-12-08T17:00:00", string = "Dec 8 5pm"),
    )

    private val weekly = task.copy(
        due = TodoistDue(date = "2026-12-08", string = "every other tue", isRecurring = true, lang = "en"),
    )

    private fun edit(from: TodoistTask, change: (TaskDraft) -> TaskDraft): TaskEdit {
        val initial = editDraftOf(from, newYork)
        return taskEditOf(from, initial, change(initial), newYork)
    }

    private fun json(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    // the form's starting point

    @Test
    fun `the form starts with everything the task has`() {
        assertEquals(
            TaskDraft(
                title = "Call the dentist",
                description = "Ask about Friday",
                projectId = "home",
                due = DueChoice("2026-12-08", "17:00"),
                labels = listOf("phone"),
                priority = 3,
            ),
            editDraftOf(task, newYork),
        )
    }

    @Test
    fun `a repeating task keeps its own pattern`() {
        assertEquals(
            DueChoice("2026-12-08", repeat = Repeat.Existing, existingRepeat = "every other tue"),
            editDraftOf(weekly, newYork).due,
        )
        assertEquals("Tomorrow · every other tue", formatDueChoice(editDraftOf(weekly, newYork).due!!, today))
    }

    @Test
    fun `a fixed time shows in the phone's zone`() {
        val fixed = task.copy(due = TodoistDue(date = "2026-12-08T22:00:00Z", timezone = "America/New_York"))
        assertEquals(DueChoice("2026-12-08", "17:00"), editDraftOf(fixed, newYork).due)
    }

    // what changed

    @Test
    fun `nothing changed means an empty edit`() {
        assertTrue(edit(task) { it }.isEmpty)
        // label order and stray spaces don't count as changes
        val initial = editDraftOf(task.copy(labels = listOf("a", "b")), newYork)
        assertFalse(draftChanged(initial, initial.copy(labels = listOf("b", "a"), title = "Call the dentist ")))
        assertTrue(draftChanged(initial, initial.copy(priority = 4)))
    }

    @Test
    fun `only changed fields are sent`() {
        assertEquals(TaskEdit(content = "Call Dr. Lee"), edit(task) { it.copy(title = "Call Dr. Lee") })
        assertEquals(TaskEdit(description = ""), edit(task) { it.copy(description = "") })
        assertEquals(TaskEdit(priority = 4), edit(task) { it.copy(priority = 4) })
        assertEquals(TaskEdit(assignee = AssigneeEdit(null)), edit(task.copy(assigneeId = "u2")) { it.copy(assigneeId = null) })
    }

    @Test
    fun `labels go as the whole new list, with new ones to create`() {
        assertEquals(
            TaskEdit(labels = listOf("phone", "Health"), newLabels = listOf("Health")),
            edit(task) { it.copy(labels = it.labels + "Health", newLabels = listOf("Health")) },
        )
        assertEquals(TaskEdit(labels = emptyList()), edit(task) { it.copy(labels = emptyList()) })
    }

    @Test
    fun `a new project or section is a move`() {
        assertEquals(TaskEdit(move = TaskMove("work", "s1")), edit(task) { it.copy(projectId = "work", sectionId = "s1") })
        assertEquals(TaskEdit(move = TaskMove("work")), edit(task) { it.copy(projectId = "work") })
        // out of a section, same project
        assertEquals(TaskEdit(move = TaskMove("home")), edit(task.copy(sectionId = "s9")) { it.copy(sectionId = null) })
    }

    // due dates

    @Test
    fun `clearing the date sends no date`() {
        assertEquals(DueEdit(null), edit(task) { it.copy(due = null) }.due)
    }

    @Test
    fun `a one-off keeps its time when only the date moves`() {
        val due = edit(task) { it.copy(due = it.due!!.copy(date = "2026-12-11")) }.due!!
        assertEquals(DueEdit(TodoistDue(date = "2026-12-11T17:00:00")), due)
    }

    @Test
    fun `a new time is floating, unless the task's time was fixed`() {
        val floating = edit(task) { it.copy(due = it.due!!.copy(time = "09:30")) }.due!!
        assertEquals("2026-12-08T09:30:00", floating.due!!.date)

        val fixed = task.copy(due = TodoistDue(date = "2026-12-08T22:00:00Z", timezone = "America/New_York"))
        val moved = edit(fixed) { it.copy(due = it.due!!.copy(time = "09:30")) }.due!!
        // 9:30 AM in New York is 14:30 UTC in December
        assertEquals(TodoistDue(date = "2026-12-08T14:30:00Z", timezone = "America/New_York"), moved.due)
    }

    @Test
    fun `a time on an all-day task`() {
        val allDay = task.copy(due = TodoistDue(date = "2026-12-08"))
        assertEquals("2026-12-08T17:00:00", edit(allDay) { it.copy(due = it.due!!.copy(time = "17:00")) }.due!!.due!!.date)
        assertEquals("2026-12-08", edit(task) { it.copy(due = it.due!!.copy(time = null)) }.due!!.due!!.date)
    }

    @Test
    fun `moving a repeating task keeps its pattern, like Reschedule`() {
        val due = edit(weekly) { it.copy(due = it.due!!.copy(date = "2026-12-10")) }.due!!
        assertEquals(DueEdit(weekly.due!!.copy(date = "2026-12-10")), due)
    }

    @Test
    fun `a preset repeat goes as a phrase for Todoist to read`() {
        val due = edit(task) { it.copy(due = it.due!!.copy(repeat = Repeat.Weekly)) }.due!!
        assertTrue(due.parse)
        assertEquals("every tue at 17:00 starting on Dec 8 2026", due.due!!.string)
        assertTrue(due.due!!.isRecurring)
    }

    @Test
    fun `ending a repeat goes as a one-off phrase`() {
        val due = edit(weekly) { it.copy(due = it.due!!.copy(repeat = Repeat.Never)) }.due!!
        assertTrue(due.parse)
        assertEquals("Dec 8 2026", due.due!!.string)
        assertFalse(due.due!!.isRecurring)
    }

    // shown straight away

    @Test
    fun `the edited task shows its changes`() {
        val child = task.copy(parentId = "p0")
        val edited = child.withEdit(
            TaskEdit(
                content = "New",
                priority = 4,
                labels = emptyList(),
                assignee = AssigneeEdit("u2"),
                move = TaskMove("work", "s1"),
                due = DueEdit(null),
            ),
        )
        assertEquals(
            child.copy(content = "New", priority = 4, labels = emptyList(), assigneeId = "u2", projectId = "work", sectionId = "s1", parentId = null, due = null),
            edited,
        )
    }

    @Test
    fun `queued edits apply after earlier reschedules`() {
        val reschedule = PendingAction.Reschedule("r", task, TodoistDue(date = "2026-12-09"), createdAtMillis = 1)
        val editAction = PendingAction.Edit("e", task, TaskEdit(content = "Renamed"), createdAtMillis = 2)
        val shown = withPendingChanges(listOf(task), listOf(editAction, reschedule), newYork).single()
        assertEquals("Renamed", shown.content)
        assertEquals("2026-12-09", shown.due!!.date)
    }

    @Test
    fun `an undated task given a date shows on Upcoming`() {
        val undated = task.copy(due = null)
        val dated = PendingAction.Edit("e", undated, TaskEdit(due = DueEdit(TodoistDue(date = "2026-12-09"))), 1)
        assertEquals(listOf("t1"), withPendingChanges(emptyList(), listOf(dated), newYork, addMissingUntil = today.plusDays(30)).map { it.id })
        assertEquals(emptyList(), withPendingChanges(emptyList(), listOf(dated), newYork))
    }

    @Test
    fun `a task moved to another project leaves that project's list`() {
        val here = task.copy(projectId = "p")
        val moved = PendingAction.Edit("e", here, TaskEdit(move = TaskMove("work")), 1)
        val sections = buildProjectSections(listOf(here), emptyList(), listOf(moved), today, newYork, projectId = "p")
        assertTrue(sections.isEmpty())
    }

    // sending

    @Test
    fun `commands go labels first, then the move, then one update`() {
        val edit = TaskEdit(
            content = "New",
            labels = listOf("phone", "Health"),
            newLabels = listOf("Health"),
            move = TaskMove("work", "s1"),
            assignee = AssigneeEdit(null),
            due = DueEdit(null),
        )
        val commands = editCommands("t1", edit, actionId = "a1")
        assertEquals(listOf("label_add", "item_move", "item_update"), commands.map { it.json["type"]!!.jsonPrimitive.content })
        assertEquals(listOf(true, false, false), commands.map { it.optional })
        // stable uuids, so a resend is skipped by Todoist
        assertEquals(commands.map { it.uuid }, editCommands("t1", edit, actionId = "a1").map { it.uuid })

        val move = commands[1].json["args"]!!.jsonObject
        assertEquals("s1", move["section_id"]!!.jsonPrimitive.content)
        assertNull(move["project_id"])

        val update = commands[2].json["args"]!!.jsonObject
        assertEquals("New", update["content"]!!.jsonPrimitive.content)
        assertEquals(listOf("phone", "Health"), update["labels"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonNull, update["responsible_uid"])
        assertEquals(JsonNull, update["due"])
        assertNull(update["description"])
    }

    @Test
    fun `a move alone sends no update`() {
        val commands = editCommands("t1", TaskEdit(move = TaskMove("work")), actionId = "a1")
        assertEquals(listOf("item_move"), commands.map { it.json["type"]!!.jsonPrimitive.content })
        assertEquals("work", commands[0].json["args"]!!.jsonObject["project_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `due objects are a phrase alone, or the date with a kept repeat`() {
        val parsed = updateArgs("t1", TaskEdit(due = DueEdit(TodoistDue(date = "x", string = "every day", isRecurring = true, lang = "en"), parse = true)))!!
        assertEquals(json("""{"string":"every day","lang":"en"}"""), parsed["due"])

        val kept = updateArgs("t1", TaskEdit(due = DueEdit(weekly.due!!.copy(date = "2026-12-10"))))!!
        assertEquals(json("""{"date":"2026-12-10","string":"every other tue","is_recurring":true,"lang":"en"}"""), kept["due"])
    }

    @Test
    fun `a refused new label doesn't fail the edit, a refused update does`() {
        val commands = editCommands("t1", TaskEdit(labels = listOf("x"), newLabels = listOf("x")), actionId = "a1")
        val (label, update) = commands
        val labelRefused = json(
            """{"sync_status":{"${label.uuid}":{"error":"exists","http_code":400},"${update.uuid}":"ok"}}""",
        )
        assertNull(editCommandsError(labelRefused, commands))

        val updateRefused = json(
            """{"sync_status":{"${label.uuid}":"ok","${update.uuid}":{"error":"Item not found","http_code":404}}}""",
        )
        assertEquals(SendFailure.Rejected, classifySendFailure(editCommandsError(updateRefused, commands)!!))

        // no status at all: retried (the uuids make that safe)
        val missing = json("""{"sync_status":{}}""")
        assertEquals(SendFailure.Transient, classifySendFailure(editCommandsError(missing, commands)!!))
    }

    // the form in edit mode

    private val lookups = Lookups(
        projects = listOf(TodoistProject(id = "home", name = "Home"), TodoistProject(id = "work", name = "Work")),
    )

    private fun form(from: TodoistTask = task) = AddTaskViewModel(lookups, editDraftOf(from, newYork), today = { today })

    @Test
    fun `back without changes just closes, as does SAVE`() {
        val vm = form()
        assertFalse(vm.onBackPressed())
        vm.submit()
        assertTrue(vm.uiState.value.closed)
        assertNull(vm.uiState.value.result)
    }

    @Test
    fun `back with changes asks first`() {
        val vm = form()
        vm.openPriority()
        vm.choosePriority(4)
        assertTrue(vm.onBackPressed())
        assertTrue(vm.uiState.value.confirmingDiscard)
        // back again keeps editing
        assertTrue(vm.onBackPressed())
        assertFalse(vm.uiState.value.confirmingDiscard)
        vm.requestClose()
        vm.discardChanges()
        assertTrue(vm.uiState.value.closed)
        assertNull(vm.uiState.value.result)
        // the SDK asks onBackPressed on the screen's own goBack: Discard must get through
        assertFalse(vm.onBackPressed())
    }

    @Test
    fun `back closes an open picker before asking`() {
        val vm = form()
        vm.setTitle("Changed")
        vm.openLabels()
        assertTrue(vm.onBackPressed())
        assertTrue(vm.uiState.value.pickers.isEmpty())
        assertFalse(vm.uiState.value.confirmingDiscard)
    }

    @Test
    fun `save returns the changed draft`() {
        val vm = form()
        vm.setTitle("Call Dr. Lee")
        vm.submit()
        assertEquals("Call Dr. Lee", vm.uiState.value.result?.title)
        // SAVE closes the screen through goBack, which asks onBackPressed: no "Discard changes?"
        assertFalse(vm.onBackPressed())
        assertFalse(vm.uiState.value.confirmingDiscard)
    }

    @Test
    fun `the own repeat can be picked again after a preset`() {
        val vm = form(weekly)
        assertEquals("every other tue", vm.existingRepeat)
        vm.openRepeat(); vm.chooseRepeat(Repeat.Daily)
        vm.openRepeat(); vm.chooseRepeat(Repeat.Existing)
        assertEquals(DueChoice("2026-12-08", repeat = Repeat.Existing, existingRepeat = "every other tue"), vm.uiState.value.draft.due)
        assertFalse(vm.hasChanges())
    }

    @Test
    fun `a new time on the form is kept`() {
        val vm = form()
        vm.openDue(); vm.openTime(); vm.chooseTime(LocalTime.of(9, 30))
        assertEquals(DueChoice("2026-12-08", "09:30"), vm.uiState.value.draft.due)
    }

    @Test
    fun `adding has no starting values and never asks`() {
        val vm = AddTaskViewModel(lookups, today = { today })
        assertFalse(vm.editing)
        vm.setTitle("New")
        assertFalse(vm.onBackPressed())
    }

    // priority when adding

    @Test
    fun `a picked priority goes with the add`() {
        val draft = TaskDraft(title = "x", priority = 4)
        assertTrue(draft.hasPicks)
        assertEquals(4, draft.updateRequest(emptyList(), newYork).priority)
        assertNull(TaskDraft(title = "x").updateRequest(emptyList(), newYork).priority)
        assertEquals(listOf("P1", "P2", "P3", "P4"), PRIORITY_CHOICES.map { priorityName(it.second) })
    }

    // the detail screen

    @Test
    fun `details show the section and the assignee`() {
        val lines = detailLines(task, projectName = "Home", today = today, sectionName = "Errands", assigneeName = "Me")
        assertEquals("Home / Errands", lines.toMap()["Project"])
        assertEquals("Me", lines.toMap()["Assignee"])
        assertIs<List<Pair<String, String>>>(detailLines(task, projectName = null, today = today))
    }
}
