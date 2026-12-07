package com.zachmueller.tasks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.LightThemeTokens

/**
 * A calendar outline for Reschedule (LightIcons has none): a page with a header line and two
 * binding rings. Same canvas, line weight and colour handling as [rememberFolderIconPainter], so it
 * sits evenly beside LightOS's own icons in the bottom bar.
 */
@Composable
internal fun rememberCalendarIconPainter(): Painter {
    val color = LightThemeTokens.colors.content
    val vector = remember(color) { calendarIcon(color) }
    return rememberVectorPainter(vector)
}

private fun calendarIcon(color: Color): ImageVector =
    ImageVector.Builder(
        name = "calendar",
        defaultWidth = 30.4.dp,
        defaultHeight = 30.67.dp,
        viewportWidth = 30.4f,
        viewportHeight = 30.67f,
    ).path(
        stroke = SolidColor(color),
        strokeLineWidth = 2f,
        strokeLineJoin = StrokeJoin.Round,
    ) {
        // the page
        moveTo(5.5f, 8.5f)
        horizontalLineTo(24.9f)
        verticalLineTo(24.5f)
        horizontalLineTo(5.5f)
        close()
        // the header line
        moveTo(5.5f, 13f)
        horizontalLineTo(24.9f)
    }.path(
        stroke = SolidColor(color),
        strokeLineWidth = 2f,
        strokeLineCap = StrokeCap.Round,
    ) {
        // the rings, poking above the page
        moveTo(10.5f, 6f)
        verticalLineTo(10.5f)
        moveTo(19.9f, 6f)
        verticalLineTo(10.5f)
    }.build()
