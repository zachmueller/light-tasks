package com.zachmueller.tasks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp

/** What happened to a queued add; nothing is returned on a plain back. */
sealed class PendingAddResult {
    /** Drop it from the queue without sending it. */
    data object Removed : PendingAddResult()

    /** Todoist turned it down: send it again. */
    data object Retry : PendingAddResult()
}

class PendingAddViewModel : LightViewModel<PendingAddResult>()

internal const val PENDING_ADD_STATUS = "Not synced yet. Todoist will read the date from the text when it syncs."

/** A task added on the phone that Todoist hasn't accepted yet, opened from NOT SYNCED. */
class PendingAddScreen(
    sealedActivity: SealedLightActivity,
    private val add: PendingAction.Add,
) : LightScreen<PendingAddResult, PendingAddViewModel>(sealedActivity) {

    override val viewModelClass: Class<PendingAddViewModel>
        get() = PendingAddViewModel::class.java

    override fun createViewModel(): PendingAddViewModel = PendingAddViewModel()

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        leftButton = LightBarButton.LightIcon(
                            icon = LightIcons.BACK,
                            onClick = { goBack() },
                            contentDescription = "Back",
                        ),
                        center = LightTopBarCenter.Text("Not synced"),
                        modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                    )

                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        LightText(
                            text = add.text,
                            variant = LightTextVariant.Heading,
                            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                        )
                        LightText(
                            text = add.failure ?: PENDING_ADD_STATUS,
                            variant = LightTextVariant.Copy,
                            lighten = true,
                        )
                    }

                    LightBottomBar(
                        items = listOf(
                            LightBarButton.Text(text = "REMOVE", onClick = { goBack(PendingAddResult.Removed) }),
                            null,
                            if (add.failure != null) {
                                LightBarButton.Text(text = "RETRY", onClick = { goBack(PendingAddResult.Retry) })
                            } else {
                                null
                            },
                        ),
                    )
                }
            }
        }
    }
}
