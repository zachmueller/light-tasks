package com.zachmueller.tasks

import kotlinx.serialization.json.Json
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectTasksTest {
    private val today = LocalDate.of(2026, 12, 7) // a Monday
    private val zone = ZoneId.of("America/Los_Angeles")

    private val sections = listOf(
        TodoistSection(id = "later", name = "Later", projectId = "p", sectionOrder = 2),
        TodoistSection(id = "now", name = "Now", projectId = "p", sectionOrder = 1),
        TodoistSection(id = "empty", name = "Empty", projectId = "p", sectionOrder = 3),
    )

    private fun task(
        id: String,
        order: Int,
        section: String? = null,
        parent: String? = null,
        due: String? = null,
    ) = TodoistTask(
        id = id,
        content = id,
        projectId = "p",
        sectionId = section,
        parentId = parent,
        childOrder = order,
        due = due?.let { TodoistDue(date = it) },
    )

    private fun build(tasks: List<TodoistTask>, pending: List<PendingAction> = emptyList()) =
        buildProjectSections(tasks, sections, pending, today, zone)

    @Test
    fun `unsectioned tasks come first, then sections in order, empty ones left out`() {
        val result = build(
            listOf(
                task("b", 2, section = "later"),
                task("a", 1, section = "now"),
                task("loose", 1),
            ),
        )
        assertEquals(listOf(null, "Now", "Later"), result.map { it.header })
        assertEquals(listOf("loose"), result[0].rows.map { it.task.id })
    }

    @Test
    fun `no unsectioned group when every task has a section`() {
        val result = build(listOf(task("a", 1, section = "now")))
        assertEquals(listOf("Now"), result.map { it.header })
    }

    @Test
    fun `tasks in an unknown section go with the unsectioned ones`() {
        val result = build(listOf(task("a", 1, section = "archived"), task("b", 2)))
        assertEquals(1, result.size)
        assertNull(result[0].header)
        assertEquals(listOf("a", "b"), result[0].rows.map { it.task.id })
    }

    @Test
    fun `rows follow Todoist's manual order`() {
        val result = build(listOf(task("third", 3), task("first", 1), task("second", 2)))
        assertEquals(listOf("first", "second", "third"), result[0].rows.map { it.task.id })
    }

    @Test
    fun `sub-tasks sit under their parent, indented, in their own order`() {
        val result = build(
            listOf(
                task("parent", 1),
                task("other", 2),
                task("child2", 2, parent = "parent"),
                task("child1", 1, parent = "parent"),
                task("grandchild", 1, parent = "child1"),
            ),
        )
        val rows = result.single().rows
        assertEquals(listOf("parent", "child1", "grandchild", "child2", "other"), rows.map { it.task.id })
        assertEquals(listOf(0, 1, 2, 1, 0), rows.map { it.depth })
    }

    @Test
    fun `a sub-task whose parent isn't in the group shows at the top level`() {
        val rows = build(listOf(task("orphan", 1, parent = "gone"))).single().rows
        assertEquals(listOf("orphan" to 0), rows.map { it.task.id to it.depth })
    }

    @Test
    fun `a parent loop still lists every task`() {
        val rows = build(listOf(task("a", 1, parent = "b"), task("b", 2, parent = "a"))).single().rows
        assertEquals(setOf("a", "b"), rows.map { it.task.id }.toSet())
    }

    @Test
    fun `dated rows get a short label, undated ones none`() {
        val rows = build(
            listOf(
                task("undated", 1),
                task("today", 2, due = "2026-12-07"),
                task("timed", 3, due = "2026-12-11T17:00:00"),
            ),
        ).single().rows
        assertEquals(listOf(null, "Today", "Fri 12/11"), rows.map { it.dueLabel })
    }

    @Test
    fun `queued completions are marked`() {
        val done = task("done", 1)
        val rows = build(
            listOf(done, task("open", 2)),
            pending = listOf(PendingAction.Complete(id = "q", task = done, createdAtMillis = 0)),
        ).single().rows
        assertEquals(listOf(true, false), rows.map { it.completionPending })
    }

    @Test
    fun `short due labels`() {
        fun label(date: String) = formatShortDue(TodoistDue(date = date), today, zone)
        assertEquals("Yesterday", label("2026-12-06"))
        assertEquals("Today", label("2026-12-07"))
        assertEquals("Tomorrow", label("2026-12-08"))
        assertEquals("Mon 11/2", label("2026-11-02"))
        assertEquals("1/4/27", label("2027-01-04"))
        // a zoned time converts to the device zone first (07:30Z is the evening before in LA)
        assertEquals("Today", label("2026-12-08T07:30:00Z"))
        assertNull(formatShortDue(null, today, zone))
    }

    @Test
    fun `project title`() {
        assertEquals("Errands", projectTitle("Errands", offline = false, refreshing = false))
        assertEquals("Errands…", projectTitle("Errands", offline = false, refreshing = true))
        assertEquals("Errands (offline)", projectTitle("Errands", offline = true, refreshing = true))
    }

    @Test
    fun `task json carries its section, parent and order`() {
        val decoded = Json { ignoreUnknownKeys = true }.decodeFromString<TodoistTask>(
            """{"id": "t", "content": "x", "section_id": "s", "parent_id": "p", "child_order": 4}""",
        )
        assertEquals("s", decoded.sectionId)
        assertEquals("p", decoded.parentId)
        assertEquals(4, decoded.childOrder)
        assertTrue(decoded.due == null)
    }
}
