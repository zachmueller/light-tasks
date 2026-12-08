package com.zachmueller.tasks

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.designVerticalPxToSp

/**
 * [LightText] for text that may hold markdown ([markdown], see [styledText]): bold, italics,
 * strikethrough and code show styled, without their markers. Text with no styles is drawn by
 * [LightText] itself; styled text by [BasicText] with the same typography and colours, since
 * [LightText] takes only a plain string.
 */
@Composable
fun MarkdownText(
    markdown: String,
    variant: LightTextVariant,
    modifier: Modifier = Modifier,
    /** Also read headings, lists, quotes and code fences (descriptions and comments). */
    blocks: Boolean = false,
    lighten: Boolean = false,
    strikethrough: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    val styled = remember(markdown, blocks) { styledText(markdown, blocks) }
    if (styled.spans.isEmpty()) {
        LightText(
            text = styled.text,
            variant = variant,
            modifier = modifier,
            lighten = lighten,
            strikethrough = strikethrough,
            maxLines = maxLines,
            overflow = overflow,
        )
        return
    }
    val colors = LightThemeTokens.colors
    val style = lightTextStyle(variant).copy(
        color = if (lighten) colors.contentSecondary else colors.content,
        textDecoration = if (strikethrough) TextDecoration.LineThrough else null,
    )
    BasicText(
        text = remember(styled) { styled.toAnnotatedString() },
        modifier = modifier,
        style = style,
        maxLines = maxLines,
        overflow = overflow,
    )
}

private fun StyledText.toAnnotatedString(): AnnotatedString {
    val builder = AnnotatedString.Builder(text)
    spans.forEach { span -> builder.addStyle(span.style.spanStyle(), span.start, span.end) }
    return builder.toAnnotatedString()
}

private fun Emphasis.spanStyle(): SpanStyle = when (this) {
    Emphasis.Bold -> SpanStyle(fontWeight = FontWeight.Bold)
    Emphasis.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
    Emphasis.Strikethrough -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    Emphasis.Code -> SpanStyle(fontFamily = FontFamily.Monospace)
}

/** The style [LightText] gives [variant]: the theme's, scaled to the screen's height as it does. */
@Composable
private fun lightTextStyle(variant: LightTextVariant): TextStyle {
    val t = LightThemeTokens.typography
    val base = when (variant) {
        LightTextVariant.Title -> t.title
        LightTextVariant.Subtitle -> t.subtitle
        LightTextVariant.Heading -> t.heading
        LightTextVariant.Subheading -> t.subheading
        LightTextVariant.Copy -> t.copy
        LightTextVariant.Button -> t.button
        LightTextVariant.Paragraph -> t.paragraph
        LightTextVariant.ParagraphWide -> t.paragraphWide
        LightTextVariant.Detail -> t.detail
        LightTextVariant.Fine -> t.fine
        LightTextVariant.Superfine -> t.superfine
        LightTextVariant.Micro -> t.micro
    }
    return base.copy(
        fontSize = base.fontSize.scaled(),
        lineHeight = base.lineHeight.scaled(),
        letterSpacing = base.letterSpacing.scaled(),
    )
}

@Composable
private fun TextUnit.scaled(): TextUnit = if (this == TextUnit.Unspecified) this else value.designVerticalPxToSp()
