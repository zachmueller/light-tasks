package com.zachmueller.tasks

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

class TodoistTextTest {
    private val today = LocalDate.of(2026, 12, 7)
    private val utc = ZoneId.of("UTC")
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun linkBecomesItsTextWithTheMarkTouchingIt() {
        assertEquals("Read the spec↗ first", readableText("Read [the spec](https://example.com/spec) first"))
        assertEquals("Notes↗", readableText("[Notes](obsidian://open?vault=Main&file=Notes%2FToday)"))
    }

    @Test
    fun everyLinkInTheTextIsReplaced() {
        assertEquals("a↗ and b↗.", readableText("[a](https://a.example) and [b](https://b.example)."))
    }

    @Test
    fun plainTextAndBareUrlsAreLeftAlone() {
        assertEquals("Buy milk", readableText("Buy milk"))
        assertEquals("See https://example.com/a/b", readableText("See https://example.com/a/b"))
        assertEquals("[not a link] (really)", readableText("[not a link] (really)"))
        assertEquals("**bold** stays", readableText("**bold** stays"))
    }

    @Test
    fun urlsWithParenthesesOrAngleBracketsAreWholeLinks() {
        assertEquals("Light↗ wiki", readableText("[Light](https://en.wikipedia.org/wiki/Light_(disambiguation)) wiki"))
        assertEquals("doc↗", readableText("[doc](<file:///My Docs/a.pdf>)"))
    }

    @Test
    fun imagesAndEmptyLabelsStillReadAsLinks() {
        assertEquals("diagram↗", readableText("![diagram](https://example.com/d.png)"))
        assertEquals("https://example.com↗", readableText("[](https://example.com)"))
    }

    @Test
    fun commentsKeepTheirOrderAndDropDeletedOnes() {
        val comments = json.decodeFromString<CommentPage>(
            """
            {"results": [
              {"id": "1", "content": "See [the plan](https://x.example)", "posted_at": "2026-12-06T16:05:00Z",
               "is_deleted": false},
              {"id": "2", "content": "gone", "is_deleted": true},
              {"id": "3", "content": "", "posted_at": "2026-12-07T09:00:00.123456Z",
               "file_attachment": {"file_name": "Receipt.pdf", "file_type": "application/pdf",
                                   "file_url": "https://files.example/r.pdf", "resource_type": "file"}}
            ], "next_cursor": null}
            """,
        ).results

        assertEquals(
            listOf(
                CommentView(posted = "Yesterday, 4:05 PM", text = "See the plan↗", attachment = null),
                CommentView(posted = "Today, 9:00 AM", text = "", attachment = "Receipt.pdf"),
            ),
            commentViews(comments, today, utc),
        )
    }

    @Test
    fun linkAttachmentsFallBackToTheirTitleThenUrl() {
        val withTitle = TodoistComment(fileAttachment = TodoistAttachment(resourceType = "url", title = "Recipe", url = "https://r.example"))
        val urlOnly = TodoistComment(fileAttachment = TodoistAttachment(resourceType = "url", url = "https://r.example"))
        val nameless = TodoistComment(fileAttachment = TodoistAttachment())
        assertEquals(
            listOf("Recipe", "https://r.example", "Attachment"),
            commentViews(listOf(withTitle, urlOnly, nameless), today, utc).map { it.attachment },
        )
    }

    @Test
    fun emptyCommentsAreDropped() {
        assertEquals(emptyList(), commentViews(listOf(TodoistComment(content = "  ")), today, utc))
    }

    @Test
    fun postedAtNamesOlderDaysAndYears() {
        assertEquals("Thu, Dec 3, 8:00 AM", formatPostedAt("2026-12-03T08:00:00Z", today, utc))
        assertEquals("Mar 1, 2025, 8:00 AM", formatPostedAt("2025-03-01T08:00:00Z", today, utc))
    }

    @Test
    fun cachingCommentsKeepsTheLatestOpenedTasks() {
        val a = listOf(TodoistComment(id = "a1"))
        val b = listOf(TodoistComment(id = "b1"), TodoistComment(id = "b2", isDeleted = true))
        val cache = withCachedComments(withCachedComments(emptyMap(), "A", a, max = 2), "B", b, max = 2)
        assertEquals(listOf("A", "B"), cache.keys.toList())
        assertEquals(listOf("b1"), cache.getValue("B").map { it.id })

        // reopening A makes it the newest, so C pushes out B
        val reopened = withCachedComments(cache, "A", emptyList(), max = 2)
        val full = withCachedComments(reopened, "C", a, max = 2)
        assertEquals(listOf("A", "C"), full.keys.toList())
        // no comments is remembered too, so offline shows nothing rather than a message
        assertEquals(emptyList(), full.getValue("A"))
    }

    @Test
    fun upcomingRowsShowReadableTitles() {
        val task = TodoistTask(id = "1", content = "Call [Sam](tel:555)", due = TodoistDue(date = "2026-12-07"))
        val row = buildUpcomingSections(listOf(task), today, utc).single().rows.single()
        assertEquals("Call Sam↗", row.content)
    }
}
