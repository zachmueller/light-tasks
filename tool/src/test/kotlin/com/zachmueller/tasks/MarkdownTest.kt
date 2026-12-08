package com.zachmueller.tasks

import kotlin.test.Test
import kotlin.test.assertEquals

/** Todoist's markdown shown styled, or as plain text without its syntax. */
class MarkdownTest {
    private fun spans(markdown: String, blocks: Boolean = false) =
        styledText(markdown, blocks).spans.map { Triple(it.start, it.end, it.style) }

    private fun styled(markdown: String, blocks: Boolean = false): String {
        // marks each styled stretch, e.g. "a <Bold:b> c", to compare text and styles in one go
        val text = styledText(markdown, blocks)
        val out = StringBuilder()
        for (i in 0..text.text.length) {
            // close inner spans first, then open outer ones first
            text.spans.filter { it.end == i && it.start < i }.sortedByDescending { it.start }.forEach { out.append('>') }
            text.spans.filter { it.start == i }.sortedByDescending { it.end }.forEach { out.append("<${it.style}:") }
            if (i < text.text.length) out.append(text.text[i])
        }
        return out.toString()
    }

    @Test
    fun boldItalicsStrikethroughAndCodeLoseTheirMarkers() {
        assertEquals("Call <Bold:Mom> now", styled("Call **Mom** now"))
        assertEquals("<Bold:Mom>", styled("__Mom__"))
        assertEquals("a <Italic:quick> note", styled("a *quick* note"))
        assertEquals("a <Italic:quick> note", styled("a _quick_ note"))
        assertEquals("<Strikethrough:old> new", styled("~~old~~ new"))
        assertEquals("run <Code:npm i>", styled("run `npm i`"))
    }

    @Test
    fun boldItalicIsBoth() {
        assertEquals(
            listOf(Triple(0, 4, Emphasis.Bold), Triple(0, 4, Emphasis.Italic)),
            spans("***both***").sortedBy { it.third },
        )
        assertEquals("both", plainText("***both***"))
    }

    @Test
    fun emphasisNests() {
        assertEquals("<Bold:very <Italic:much> so>", styled("**very _much_ so**"))
        assertEquals("<Italic:a <Bold:b> c>", styled("*a **b** c*"))
    }

    @Test
    fun nothingInsideCodeIsMarkdown() {
        assertEquals("<Code:**not bold**>", styled("`**not bold**`"))
    }

    @Test
    fun loneOrSpacedMarkersStayAsTyped() {
        listOf(
            "5 * 3 * 2",
            "snake_case_name",
            "file_name_v2.txt",
            "** not bold **",
            "a ~~ b ~~ c",
            "price: 2*",
            "Buy milk",
            "",
        ).forEach { assertEquals(it, plainText(it), it) }
        assertEquals(emptyList(), spans("snake_case_name"))
    }

    @Test
    fun escapedMarkersAreLiteral() {
        assertEquals("*not italic*", plainText("""\*not italic\*"""))
        assertEquals("a \\ b", plainText("""a \\ b"""))
        assertEquals("<Bold:2*3>", styled("""**2\*3**"""))
    }

    @Test
    fun emphasisStaysOnOneLine() {
        assertEquals("*one\ntwo*", plainText("*one\ntwo*"))
    }

    @Test
    fun linksAreReadableAndStyledInside() {
        assertEquals("<Bold:the spec↗>", styled(readableText("**[the spec](https://example.com)**")))
        assertEquals("<Bold:spec>↗", styled(readableText("[**spec**](https://example.com)")))
    }

    @Test
    fun titlesDoNotReadLineMarkdown() {
        assertEquals("# not a heading", plainText("# not a heading"))
        assertEquals("- dash", plainText("- dash"))
    }

    @Test
    fun descriptionsReadHeadingsListsQuotesAndCodeFences() {
        val description = """
            ## Packing
            - socks
            * **shoes**
              + laces
            > be early
            ```kotlin
            val x = 1
            ```
            done
        """.trimIndent()
        assertEquals(
            "<Bold:Packing>\n• socks\n• <Bold:shoes>\n  • laces\n<Italic:be early>\n<Code:val x = 1>\ndone",
            styled(description, blocks = true),
        )
    }

    @Test
    fun headingsDropClosingHashes() {
        assertEquals("Title", plainText("# Title ##", blocks = true))
    }

    @Test
    fun numberedListsAndPlainLinesAreUnchanged() {
        val text = "1. first\n2. second\n\nplain"
        assertEquals(text, plainText(text, blocks = true))
    }
}
