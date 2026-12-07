package com.zachmueller.tasks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.dp
import com.thelightphone.sdk.ui.LightThemeTokens

/**
 * A folder outline for the bottom bar (LightIcons has none). Drawn on the same 30.4 × 30.67
 * canvas and with about the same line weight as LightOS's + icon, so the two sit evenly side by
 * side. `LightBarButton.Icon` doesn't tint, so it's drawn in the theme's content colour.
 */
@Composable
internal fun rememberFolderIconPainter(): Painter {
    val color = LightThemeTokens.colors.content
    val vector = remember(color) { folderIcon(color) }
    return rememberVectorPainter(vector)
}

private fun folderIcon(color: Color): ImageVector =
    ImageVector.Builder(
        name = "folder",
        defaultWidth = 30.4.dp,
        defaultHeight = 30.67.dp,
        viewportWidth = 30.4f,
        viewportHeight = 30.67f,
    ).path(
        stroke = SolidColor(color),
        strokeLineWidth = 2f,
        strokeLineJoin = StrokeJoin.Round,
    ) {
        // tab on the top left, then the body
        moveTo(5f, 7.5f)
        horizontalLineTo(11.5f)
        lineTo(13.5f, 10f)
        horizontalLineTo(25.4f)
        verticalLineTo(23.5f)
        horizontalLineTo(5f)
        close()
    }.build()
