package com.thelightphone.todoist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightFullscreenModal
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextInputEditor
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, TodoistViewModel>(sealedActivity) {

    override val viewModelClass: Class<TodoistViewModel>
        get() = TodoistViewModel::class.java

    override fun createViewModel(): TodoistViewModel = TodoistViewModel(lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        val keyboardOptionsFlow = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                when (val mode = state.mode) {
                    is TodoistMode.TokenInput -> {
                        // State lives inside the branch so it starts empty each
                        // time this screen is shown.
                        val tokenFieldState = rememberTextFieldState("")
                        LightTextInputEditor(
                            title = "Todoist API Token",
                            editorKey = "token",
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            state = tokenFieldState,
                            onSubmit = viewModel::submitToken,
                            onBack = { },
                            submitLabel = "SAVE",
                            submitIcon = LightIcons.ACCEPT,
                            showBackButton = false,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    is TodoistMode.Loading -> {
                        CenteredMessage(title = "Todoist", message = "Loading…")
                    }

                    is TodoistMode.AddTask -> {
                        // Fresh, empty field on each visit (the branch leaves
                        // composition after a task is added or cancelled).
                        val taskFieldState = rememberTextFieldState("")
                        LightTextInputEditor(
                            title = "Add Task",
                            editorKey = "add-${state.addTaskSession}",
                            keyboardOptionsFlow = keyboardOptionsFlow,
                            state = taskFieldState,
                            onSubmit = viewModel::submitTask,
                            onBack = viewModel::cancelAddTask,
                            submitLabel = "ADD",
                            submitIcon = LightIcons.ACCEPT,
                            showBackButton = true,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    is TodoistMode.Upcoming -> {
                        UpcomingContent(
                            sections = mode.sections,
                            onAdd = viewModel::openAddTask,
                        )
                    }
                }

                state.errorModal?.let { message ->
                    LightFullscreenModal(
                        message = message,
                        onClose = viewModel::dismissError,
                    )
                }
            }
        }
    }
}

@Composable
private fun UpcomingContent(
    sections: List<UpcomingSection>,
    onAdd: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            center = LightTopBarCenter.Text("Upcoming"),
            modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
        )

        if (sections.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
                contentAlignment = Alignment.Center,
            ) {
                LightText(
                    text = "Nothing scheduled.\nAdd a task to get started.",
                    variant = LightTextVariant.Copy,
                    align = TextAlign.Center,
                    lighten = true,
                )
            }
        } else {
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(start = 1f.gridUnitsAsDp()),
            ) {
                sections.forEach { section ->
                    LightText(
                        text = section.header.uppercase(),
                        variant = LightTextVariant.Detail,
                        lighten = true,
                        modifier = Modifier.padding(
                            top = 1f.gridUnitsAsDp(),
                            bottom = 0.25f.gridUnitsAsDp(),
                        ),
                    )
                    section.rows.forEach { row ->
                        TaskRow(row)
                    }
                }
            }
        }

        LightBottomBar(
            items = listOf(
                LightBarButton.LightIcon(
                    icon = LightIcons.ADD,
                    onClick = onAdd,
                    contentDescription = "Add task",
                ),
            ),
        )
    }
}

@Composable
private fun TaskRow(row: UpcomingRow) {
    val label = buildString {
        row.timeLabel?.let { append(it).append("  ") }
        append(row.content)
    }
    LightText(
        text = label,
        variant = LightTextVariant.Copy,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 0.4f.gridUnitsAsDp()),
    )
}

@Composable
private fun CenteredMessage(title: String, message: String) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            center = LightTopBarCenter.Text(title),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 1f.gridUnitsAsDp()),
            contentAlignment = Alignment.Center,
        ) {
            LightText(
                text = message,
                variant = LightTextVariant.Copy,
                align = TextAlign.Center,
                lighten = true,
            )
        }
    }
}
