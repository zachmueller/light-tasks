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
 * Bare URLs are left exactly as typed. [readableText] leaves other markdown (bold, italics…) in
 * place; [styledText] then turns it into styles (or [plainText] just drops its syntax).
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

/** An inline style from markdown emphasis. */
enum class Emphasis { Bold, Italic, Strikethrough, Code }

/** [style] on [text]'s characters from [start] (inclusive) to [end] (exclusive). */
data class StyledSpan(val start: Int, val end: Int, val style: Emphasis)

/** Text with its markdown syntax removed, and where each style applies. */
data class StyledText(val text: String, val spans: List<StyledSpan> = emptyList())

/**
 * Inline markdown, earliest match first; at one position the first alternative wins:
 * 1 `code`, 2 ~~strike~~, 3 ***bold italic***, 4 **bold**, 5 __bold__, 6 *italic*, 7 _italic_.
 * Emphasis needs text right inside its markers (`5 * 3 * 2` stays as is) and stays on one line.
 * Underscores don't count inside a word, so `snake_case_name` stays as is.
 */
private val INLINE_MARKDOWN = Regex(
    listOf(
        """`([^`\n]+)`""",
        """~~(?=\S)([^\n]*?\S)~~""",
        """\*\*\*(?=\S)([^\n]*?\S)\*\*\*""",
        """\*\*(?=\S)([^\n]*?\S)\*\*""",
        """(?<![\p{L}\p{N}_])__(?=\S)([^\n]*?\S)__(?![\p{L}\p{N}_])""",
        """\*(?=[^\s*])([^\n]*?[^\s*])\*(?!\*)""",
        """(?<![\p{L}\p{N}_])_(?=[^\s_])([^\n]*?[^\s_])_(?![\p{L}\p{N}_])""",
    ).joinToString("|"),
)

private val INLINE_STYLES: List<Set<Emphasis>> = listOf(
    setOf(Emphasis.Code),
    setOf(Emphasis.Strikethrough),
    setOf(Emphasis.Bold, Emphasis.Italic),
    setOf(Emphasis.Bold),
    setOf(Emphasis.Bold),
    setOf(Emphasis.Italic),
    setOf(Emphasis.Italic),
)

// line-level markdown, read only in descriptions and comments ([styledText]'s `blocks`)
private val CODE_FENCE = Regex("""^\s*(```|~~~).*$""")
private val HEADING = Regex("""^\s{0,3}#{1,6}\s+(.*?)(?:\s+#+)?\s*$""")
private val BULLET = Regex("""^(\s*)[-*+]\s+""")
private val QUOTE = Regex("""^\s{0,3}>\s?""")

/** Shown in place of a `-`, `*` or `+` list marker. */
internal const val BULLET_MARK = "•"

// `\*` etc. is a literal character: swapped for a private-use stand-in while parsing, then back
private const val ESCAPABLE = """\`*_~#>[]()+-"""
private const val ESCAPE_BASE = '\uE000'

private fun isEscapeStandIn(c: Char) = c in ESCAPE_BASE..<ESCAPE_BASE + ESCAPABLE.length

private fun hideEscapes(text: String): String {
    if ('\\' !in text) return text
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val next = text.getOrNull(i + 1)
        val index = if (text[i] == '\\' && next != null) ESCAPABLE.indexOf(next) else -1
        if (index >= 0) {
            out.append(ESCAPE_BASE + index)
            i += 2
        } else {
            out.append(text[i])
            i++
        }
    }
    return out.toString()
}

// one character for one, so the spans still line up
private fun restoreEscapes(text: String): String =
    if (text.none(::isEscapeStandIn)) text
    else String(CharArray(text.length) { i -> text[i].let { if (isEscapeStandIn(it)) ESCAPABLE[it - ESCAPE_BASE] else it } })

/**
 * [markdown] as styled text: emphasis and `code` become [StyledSpan]s and their markers go.
 * With [blocks] (descriptions and comments, not titles) lines are read too: `# Heading` → bold
 * text, `- item` → `• item`, `> quote` → italic text, and code fences are dropped (the lines in
 * between are code, as typed). Anything else, links included (see [readableText]), is unchanged.
 */
fun styledText(markdown: String, blocks: Boolean = false): StyledText {
    val source = hideEscapes(markdown)
    val out = StringBuilder()
    val spans = mutableListOf<StyledSpan>()

    fun appendInline(text: String) {
        var last = 0
        for (match in INLINE_MARKDOWN.findAll(text)) {
            out.append(text, last, match.range.first)
            val group = (1..INLINE_STYLES.size).first { match.groups[it] != null }
            val inner = match.groupValues[group]
            val styles = INLINE_STYLES[group - 1]
            val start = out.length
            // nothing inside `code` is markdown
            if (Emphasis.Code in styles) out.append(inner) else appendInline(inner)
            styles.forEach { spans += StyledSpan(start, out.length, it) }
            last = match.range.last + 1
        }
        out.append(text, last, text.length)
    }

    if (!blocks) {
        appendInline(source)
    } else {
        var inFence = false
        var first = true
        for (line in source.split('\n')) {
            if (CODE_FENCE.matches(line)) {
                inFence = !inFence
                continue
            }
            if (!first) out.append('\n')
            first = false
            val start = out.length
            // a heading's or quote's style covers its whole line, on top of what's inside it
            val lineStyle: Emphasis? = when {
                inFence -> {
                    out.append(line)
                    Emphasis.Code
                }
                HEADING.matches(line) -> {
                    appendInline(HEADING.matchEntire(line)!!.groupValues[1])
                    Emphasis.Bold
                }
                QUOTE.containsMatchIn(line) -> {
                    appendInline(line.replaceFirst(QUOTE, ""))
                    Emphasis.Italic
                }
                else -> {
                    val bullet = BULLET.find(line)
                    if (bullet != null) {
                        out.append(bullet.groupValues[1]).append(BULLET_MARK).append(' ')
                        appendInline(line.substring(bullet.range.last + 1))
                    } else {
                        appendInline(line)
                    }
                    null
                }
            }
            if (lineStyle != null) spans += StyledSpan(start, out.length, lineStyle)
        }
    }
    val kept = spans.filter { it.end > it.start }.sortedWith(compareBy({ it.start }, { it.end }))
    return StyledText(restoreEscapes(out.toString()), kept)
}

/** [markdown] with its emphasis (and, with [blocks], line) syntax dropped: for plain-text places. */
fun plainText(markdown: String, blocks: Boolean = false): String = styledText(markdown, blocks).text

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
