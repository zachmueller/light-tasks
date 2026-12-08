package com.zachmueller.tasks

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeViewTest {
    private val today = LocalDate.of(2026, 12, 9)
    private val utc = ZoneId.of("UTC")

    private fun task(id: String, dueDate: String?) =
        TodoistTask(id = id, content = "Task $id", due = dueDate?.let { TodoistDue(date = it) })

    private val tasks = listOf(
        task("overdue", "2026-12-01"),
        task("today", "2026-12-09"),
        task("todayTimed", "2026-12-09T17:00:00Z"),
        task("tomorrow", "2026-12-10"),
        task("nextWeek", "2026-12-16"),
        task("undated", null),
    )

    @Test
    fun todayKeepsOverdueAndTodayOnly() {
        assertEquals(
            listOf("overdue", "today", "todayTimed"),
            tasksInView(tasks, HomeView.Today, today, utc).map { it.id },
        )
    }

    @Test
    fun upcomingKeepsEverything() {
        assertEquals(tasks, tasksInView(tasks, HomeView.Upcoming, today, utc))
    }

    @Test
    fun todaySectionsAreOverdueThenToday() {
        val sections = buildUpcomingSections(tasksInView(tasks, HomeView.Today, today, utc), today, utc)
        assertEquals(listOf("Overdue", "Today"), sections.map { it.header })
    }

    @Test
    fun todayUsesThePhonesZoneForTimedTasks() {
        // 02:00 UTC on the 10th is still the 9th in New York
        val lateEvening = task("late", "2026-12-10T02:00:00Z")
        val newYork = ZoneId.of("America/New_York")
        assertEquals(listOf("late"), tasksInView(listOf(lateEvening), HomeView.Today, today, newYork).map { it.id })
        assertEquals(emptyList(), tasksInView(listOf(lateEvening), HomeView.Today, today, utc).map { it.id })
    }

    @Test
    fun defaultsToTodayAndReadsStoredValues() {
        assertEquals(HomeView.Today, HomeView.DEFAULT)
        assertEquals(HomeView.Today, HomeView.fromStorage(null))
        assertEquals(HomeView.Today, HomeView.fromStorage("something else"))
        assertEquals(HomeView.Upcoming, HomeView.fromStorage("upcoming"))
        assertEquals(HomeView.Upcoming, HomeView.Today.other)
        assertEquals(HomeView.Today, HomeView.Upcoming.other)
    }

    @Test
    fun titleNamesTheView() {
        assertEquals("Today", homeTitle(HomeView.Today, offline = false, toSync = 0, refreshing = false))
        assertEquals("Today (offline)", homeTitle(HomeView.Today, offline = true, toSync = 0, refreshing = false))
        assertEquals("Today · 1 to sync", homeTitle(HomeView.Today, offline = false, toSync = 1, refreshing = false))
    }

    /** Runs [block] on a fresh tracker and returns how many reopens it reported. */
    private fun countReopens(block: OpenTracker.() -> Unit): Int = runBlocking {
        val tracker = OpenTracker()
        var count = 0
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            tracker.reopened.collect { count++ }
        }
        tracker.block()
        collector.cancel()
        count
    }

    @Test
    fun firstShowIsNotAReopen() {
        assertEquals(0, countReopens { shown() })
    }

    @Test
    fun leavingAndComingBackIsAReopen() {
        assertEquals(2, countReopens { shown(); left(); shown(); left(); shown() })
    }

    @Test
    fun movingBetweenScreensIsNotAReopen() {
        // every Tasks screen reports itself shown as you navigate
        assertEquals(0, countReopens { shown(); shown(); shown() })
    }

    @Test
    fun comingBackFromTheKeyboardIsNotAReopen() {
        assertEquals(0, countReopens { shown(); steppingOut(); left(); shown() })
    }

    @Test
    fun steppingOutOnlyCoversTheNextReturn() {
        assertEquals(1, countReopens { shown(); steppingOut(); left(); shown(); left(); shown() })
    }

    @Test
    fun theSdksOwnKeyboardDoesNotSwallowTheNextReopen() {
        // no keyboard app: Tasks never leaves, and the next screen shown clears the trip
        assertEquals(1, countReopens { shown(); steppingOut(); shown(); left(); shown() })
    }
}
