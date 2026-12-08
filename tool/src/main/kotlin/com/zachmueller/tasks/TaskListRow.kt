package com.zachmueller.tasks

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable

/**
 * A task row in Upcoming or a project: [mark] (○ / ● / ⊘, see [completionMark]) on the left as its
 * own button when [onMarkTap] is set, like Todoist's checkbox, then [text]; tapping the text (or a
 * mark that isn't a button) runs [onClick]. Long text wraps under itself, not under the mark.
 * [text] may hold markdown emphasis, shown styled (see [MarkdownText]). [completionPending] strikes
 * the text through and lightens it.
 */
@Composable
fun TaskListRow(
    mark: String?,
    text: String,
    completionPending: Boolean,
    onClick: () -> Unit,
    onMarkTap: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier.fillMaxWidth()) {
        if (mark != null) {
            LightText(
                text = mark,
                variant = LightTextVariant.Copy,
                modifier = Modifier
                    .lightClickable(onClick = onMarkTap ?: onClick)
                    // the padding is inside the click area: a bigger target than the glyph
                    .padding(vertical = 0.4f.gridUnitsAsDp())
                    .padding(end = 0.5f.gridUnitsAsDp()),
            )
        }
        MarkdownText(
            markdown = text,
            variant = LightTextVariant.Copy,
            strikethrough = completionPending,
            lighten = completionPending,
            modifier = Modifier
                .weight(1f)
                .lightClickable(onClick = onClick)
                .padding(vertical = 0.4f.gridUnitsAsDp()),
        )
    }
}

/** What [MarkTap] means as a result for the task's owner (the home screen's view model). */
fun MarkTap.asResult(): TaskDetailResult = when (this) {
    MarkTap.Complete -> TaskDetailResult.CompletedFromList
    MarkTap.Undo -> TaskDetailResult.UndoComplete
}
