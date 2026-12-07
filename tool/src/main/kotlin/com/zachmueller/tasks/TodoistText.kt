package com.zachmueller.tasks

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Pure, Android-free text handling for what Todoist stores as markdown (unit-tested).
 *
 * Links can't be opened on the phone, so a markdown link shows as its readable text with
 * [LINK_MARK] touching it: `Read [the spec](https://…) first` → `Read the spec↗ first`.
 * Bare URLs are left exactly as typed. Other markdown (bold, italics…) is left alone too.
 */

/** Put right after a link's text, with no space, to show there's a link behind it. */
internal const val LINK_MARK = "↗"

/**
 * `[text](url)`, also `![alt](url)` (an image is a link here too) and `[text](<url with spaces>)`.
 * The url may hold one level of balanced parentheses, as Wikipedia links do.
 */
private val MARKDOWN_LINK = Regex("""!?\[([^\[\]]*)]\((<[^<>\n]*>|(?:[^()\s]|\([^()\s]*\))*)\)""")

/** [text] with every markdown link replaced by its readable text plus [LINK_MARK]. */
fun readableText(text: String): String {
    if ('[' !in text) return text
    return MARKDOWN_LINK.replace(text) { match ->
        val label = match.groupValues[1].trim()
        // `[](url)` has nothing readable but the url itself
        val shown = label.ifEmpty { match.groupValues[2].removeSurrounding("<", ">") }
        shown + LINK_MARK
    }
}

/**
 * Todoist's own rule: a task whose title starts with this can't be completed. Its apps hide the
 * prefix and the checkbox; here the prefix is hidden too and the task has no COMPLETE.
 */
internal const val UNCOMPLETABLE_PREFIX = "* "

/** In front of a completable task's title, where Todoist's checkbox would be. */
internal const val COMPLETABLE_MARK = "○"

/** In front of an uncompletable task's title: a "disabled" checkbox. */
internal const val UNCOMPLETABLE_MARK = "⊘"

/** A completable task completed here and not yet synced: a ticked checkbox. */
internal const val COMPLETION_PENDING_MARK = "●"

/** False for a task titled `* …`, which Todoist doesn't let you complete. */
fun isCompletable(content: String): Boolean = !content.startsWith(UNCOMPLETABLE_PREFIX)

/**
 * The mark in front of a task titled [content]: ● while its completion waits to sync
 * ([completionPending]), else ○, or ⊘ if it can't be completed.
 */
fun completionMark(content: String, completionPending: Boolean = false): String = when {
    completionPending -> COMPLETION_PENDING_MARK
    isCompletable(content) -> COMPLETABLE_MARK
    else -> UNCOMPLETABLE_MARK
}

/** What tapping a row's mark does; the rest of the row opens the task. */
enum class MarkTap { Complete, Undo }

/** ○ completes, ● takes the queued completion back; ⊘ is no button (null: it opens the task). */
fun markTap(content: String, completionPending: Boolean): MarkTap? = when {
    completionPending -> MarkTap.Undo
    isCompletable(content) -> MarkTap.Complete
    else -> null
}

/** A task's title as shown: Todoist's `* ` prefix hidden, links made readable. */
fun taskTitle(content: String): String = readableText(content.removePrefix(UNCOMPLETABLE_PREFIX))

/** One comment as the detail screen shows it; nothing in it can be opened from the phone. */
data class CommentView(
    /** When it was posted, e.g. "Yesterday, 4:05 PM"; null if Todoist's timestamp didn't parse. */
    val posted: String?,
    /** The comment's text with links made readable; blank for an attachment-only comment. */
    val text: String,
    /** The attachment's file name (or a link attachment's title or url), if it has one. */
    val attachment: String?,
)

private val COMMENT_DAY_FORMAT = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val COMMENT_OLD_DAY_FORMAT = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

/** A task's comments for the detail screen, oldest first as Todoist sends them; deleted ones dropped. */
fun commentViews(comments: List<TodoistComment>, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): List<CommentView> =
    comments
        .filterNot { it.isDeleted }
        .map { comment ->
            CommentView(
                posted = comment.postedAt?.let { formatPostedAt(it, today, zone) },
                text = readableText(comment.content.trim()),
                attachment = comment.fileAttachment?.displayName(),
            )
        }
        .filter { it.text.isNotBlank() || it.attachment != null }

/** The most tasks whose comments are kept for offline; the least recently opened go first. */
internal const val MAX_CACHED_COMMENT_TASKS = 200

/**
 * [cache] with [taskId]'s latest [comments], moved to the end as the most recently opened (an
 * empty list is kept too: it means "no comments" offline). Beyond [max] tasks the oldest drop.
 */
internal fun withCachedComments(
    cache: Map<String, List<TodoistComment>>,
    taskId: String,
    comments: List<TodoistComment>,
    max: Int = MAX_CACHED_COMMENT_TASKS,
): Map<String, List<TodoistComment>> {
    val updated = LinkedHashMap(cache)
    updated.remove(taskId)
    updated[taskId] = comments.filterNot { it.isDeleted }
    return updated.entries.toList().takeLast(max).associate { it.key to it.value }
}

internal fun formatPostedAt(postedAt: String, today: LocalDate, zone: ZoneId): String? {
    val (date, time) = parseDueDate(postedAt, zone) ?: return null
    val day = when {
        date == today -> "Today"
        date == today.minusDays(1) -> "Yesterday"
        date.year == today.year -> date.format(COMMENT_DAY_FORMAT)
        else -> date.format(COMMENT_OLD_DAY_FORMAT)
    }
    return time?.let { "$day, ${formatTime(it)}" } ?: day
}

private fun TodoistAttachment.displayName(): String =
    listOf(fileName, title, url).firstOrNull { !it.isNullOrBlank() }?.trim() ?: "Attachment"
