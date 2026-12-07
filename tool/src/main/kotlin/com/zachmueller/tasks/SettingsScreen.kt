package com.zachmueller.tasks

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.LightWork
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private const val TAG = "Settings"

/** Returned to the home screen so it can react to changes that affect it. */
sealed class SettingsResult {
    data object TokenChanged : SettingsResult()
}

class SettingsViewModel(
    private val dataStore: DataStore<Preferences>,
    private val onSyncIntervalChanged: (SyncInterval) -> Unit,
) : LightViewModel<SettingsResult>() {
    private val store = ReminderStore(dataStore)
    private val tokens = TokenStore(dataStore)

    val snoozeMode: StateFlow<SnoozeMode> =
        store.snoozeMode.stateIn(viewModelScope, SharingStarted.Eagerly, SnoozeMode.DEFAULT)
    val syncInterval: StateFlow<SyncInterval> =
        store.syncInterval.stateIn(viewModelScope, SharingStarted.Eagerly, SyncInterval.DEFAULT)

    var tokenChanged = false
        private set

    fun cycleSnoozeMode() {
        viewModelScope.launch { store.setSnoozeMode(snoozeMode.value.next(SnoozeMode.entries)) }
    }

    fun cycleSyncInterval() {
        val next = syncInterval.value.next(SyncInterval.entries)
        viewModelScope.launch {
            store.setSyncInterval(next)
            onSyncIntervalChanged(next)
        }
    }

    fun setToken(raw: String) {
        val value = raw.trim()
        if (value.isEmpty()) return
        tokenChanged = true
        viewModelScope.launch {
            runCatching { tokens.save(value) }.onFailure { Log.w(TAG, "couldn't save the token", it) }
        }
    }
}

class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<SettingsResult, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel(lightContext.dataStore) { interval ->
        LightWork.enqueuePeriodic(lightContext, SYNC_JOB_KEY, interval.duration)
    }

    // every way out (top bar back or the system back) reports a token change
    override fun goBack(result: SettingsResult?) {
        super.goBack(result ?: SettingsResult.TokenChanged.takeIf { viewModel.tokenChanged })
    }

    private fun close() = goBack(null)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val snoozeMode by viewModel.snoozeMode.collectAsState()
        val syncInterval by viewModel.syncInterval.collectAsState()

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = ::close,
                        contentDescription = "Back",
                    ),
                    center = LightTopBarCenter.Text("Settings"),
                    modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                )
                Column(modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp())) {
                    SettingRow(label = "Snooze", value = snoozeMode.label, onClick = viewModel::cycleSnoozeMode)
                    SettingRow(label = "Sync every", value = syncInterval.label, onClick = viewModel::cycleSyncInterval)
                    SettingRow(label = "Todoist token", value = "Change") {
                        editText(
                            title = "Todoist API Token",
                            text = "",
                            password = true,
                            submitLabel = "SAVE",
                        ) { result ->
                            if (result is LightTextEditResult.Submitted) viewModel.setToken(result.text)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingRow(label: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(text = label, variant = LightTextVariant.Detail)
        LightText(text = value, variant = LightTextVariant.Heading)
    }
}
