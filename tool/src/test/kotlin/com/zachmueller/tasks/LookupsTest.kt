package com.zachmueller.tasks

import kotlinx.serialization.json.Json
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LookupsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private val sync = json.decodeFromString<SyncResponse>(
        """
        {
          "sync_token": "abc", "full_sync": true,
          "projects": [
            {"id": "work", "name": "Work", "child_order": 2, "is_shared": true},
            {"id": "inbox", "name": "Inbox", "child_order": 5, "inbox_project": true},
            {"id": "home", "name": "Home", "child_order": 1},
            {"id": "garden", "name": "Garden", "parent_id": "home", "child_order": 1},
            {"id": "old", "name": "Old", "is_archived": true},
            {"id": "orphan", "name": "Orphan", "parent_id": "old", "child_order": 9}
          ],
          "sections": [
            {"id": "s2", "name": "Later", "project_id": "work", "section_order": 2},
            {"id": "s1", "name": "Now", "project_id": "work", "section_order": 1},
            {"id": "s3", "name": "Gone", "project_id": "work", "is_deleted": true}
          ],
          "labels": [
            {"id": "l2", "name": "phone", "item_order": 2},
            {"id": "l1", "name": "errands", "item_order": 1},
            {"id": "l3", "name": "deleted", "is_deleted": true}
          ],
          "collaborators": [
            {"id": "u1", "full_name": "Zach", "email": "z@example.com"},
            {"id": "u3", "full_name": "Bea", "email": "b@example.com"},
            {"id": "u2", "full_name": "Al", "email": "a@example.com"},
            {"id": "u4", "full_name": "Invited", "email": "i@example.com"}
          ],
          "collaborator_states": [
            {"project_id": "work", "user_id": "u1", "state": "active"},
            {"project_id": "work", "user_id": "u3", "state": "active"},
            {"project_id": "work", "user_id": "u2", "state": "active"},
            {"project_id": "work", "user_id": "u4", "state": "invited"},
            {"project_id": "work", "user_id": "u5", "state": "active", "is_deleted": true}
          ],
          "user": {"id": "u1", "full_name": "Zach"}
        }
        """,
    )
    private val lookups = Lookups.from(sync)

    @Test
    fun projectsAreInboxFirstThenATreeInTodoistOrder() {
        assertEquals(
            listOf("Inbox" to 0, "Home" to 0, "Garden" to 1, "Work" to 0, "Orphan" to 0),
            lookups.orderedProjects().map { it.project.name to it.depth },
        )
    }

    @Test
    fun sectionsAreInOrderWithoutDeletedOnes() {
        assertEquals(listOf("Now", "Later"), lookups.sectionsOf("work").map { it.name })
        assertTrue(lookups.sectionsOf("home").isEmpty())
        assertTrue(lookups.sectionsOf(null).isEmpty())
    }

    @Test
    fun assigneesAreTheActiveMembersMeFirst() {
        assertEquals(listOf("Zach", "Al", "Bea"), lookups.assigneesOf("work").map { it.fullName })
        assertTrue(lookups.assigneesOf("home").isEmpty())
        assertTrue(lookups.assigneesOf(null).isEmpty())
    }

    @Test
    fun labelsAreInTodoistOrderWithoutDeletedOnes() {
        assertEquals(listOf("errands", "phone"), lookups.labelNames())
    }

    @Test
    fun theCacheRoundTrips() {
        assertEquals(lookups, json.decodeFromString<Lookups>(json.encodeToString(lookups)))
    }

    @Test
    fun formValuesUseNames() {
        assertEquals("Work / Now", projectValue(TaskDraft(projectId = "work", sectionId = "s1"), lookups))
        assertEquals(NOT_SET, projectValue(TaskDraft(), lookups))
        assertEquals("Me", assigneeValue(TaskDraft(assigneeId = "u1"), lookups))
        assertEquals("Bea", assigneeValue(TaskDraft(assigneeId = "u3"), lookups))
    }

    // the form's rules

    private fun form() = AddTaskViewModel(lookups, today = { LocalDate.of(2026, 12, 7) })

    @Test
    fun aProjectWithSectionsAsksForOne() {
        val vm = form()
        vm.openProject()
        vm.chooseProject("work")
        assertEquals(listOf<Picker>(Picker.Section("work")), vm.uiState.value.pickers)
        vm.chooseSection("s2")
        assertTrue(vm.uiState.value.pickers.isEmpty())
        assertEquals("s2", vm.uiState.value.draft.sectionId)
    }

    @Test
    fun changingProjectDropsAnAssigneeWhoIsntInIt() {
        val vm = form()
        vm.openProject(); vm.chooseProject("work"); vm.chooseSection(null)
        vm.openAssignee(); vm.chooseAssignee("u3")
        vm.openProject(); vm.chooseProject("home")
        assertNull(vm.uiState.value.draft.assigneeId)
        assertTrue(vm.assignees().isEmpty())
    }

    @Test
    fun dueOpensTheCalendarFirstAndATimeAloneMeansToday() {
        val vm = form()
        vm.openDue()
        assertEquals(listOf(Picker.Due, Picker.Date(java.time.YearMonth.of(2026, 12))), vm.uiState.value.pickers)
        vm.closePicker() // back from the calendar to Due, still no date
        vm.openTime()
        vm.chooseTime(java.time.LocalTime.of(17, 30))
        assertEquals(DueChoice("2026-12-07", "17:30"), vm.uiState.value.draft.due)
        assertEquals(listOf<Picker>(Picker.Due), vm.uiState.value.pickers)
        assertTrue(vm.onBackPressed())
        assertFalse(vm.onBackPressed())
    }

    @Test
    fun aNewLabelIsCheckedAndCreatedOnlyIfTodoistLacksIt() {
        val vm = form()
        vm.addLabel("@Phone") // exists as "phone"
        vm.addLabel("waiting")
        assertEquals(listOf("phone", "waiting"), vm.uiState.value.draft.labels)
        assertEquals(listOf("waiting"), vm.uiState.value.draft.newLabels)
        assertEquals(listOf("errands", "phone", "waiting"), vm.labelChoices())
        vm.toggleLabel("waiting")
        assertTrue(vm.uiState.value.draft.newLabels.isEmpty())
    }

    @Test
    fun addNeedsATitle() {
        val vm = form()
        vm.submit()
        assertNull(vm.uiState.value.result)
        vm.setTitle("  Call mom ")
        vm.submit()
        assertEquals("Call mom", vm.uiState.value.result?.title)
    }
}
