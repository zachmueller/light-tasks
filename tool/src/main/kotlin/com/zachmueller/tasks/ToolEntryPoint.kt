package com.zachmueller.tasks

import android.util.Log
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightAlert
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.shared.LightServerData
import kotlinx.coroutines.flow.StateFlow

@EntryPoint
object ToolEntryPoint : LightEntryPoint {
    override suspend fun onToolCreate(
        serverData: StateFlow<LightServerData?>,
    ) {
        serverData.collect {
            Log.d("ToolEntryPoint", "Current LightOS registration data: $it")
        }
    }

    /**
     * A reminder (or snooze) fired, and LightOS is bringing Tasks forward. Pinning and buzzing
     * need a screen, so the home screen does both when it next shows and then cancels the alert
     * (which also stops LightOS bringing Tasks back). Returning false keeps the alert until then,
     * so it isn't lost if the process dies first.
     */
    override suspend fun onAlert(alert: LightAlert): Boolean {
        Log.d("ToolEntryPoint", "alert fired: ${alert.id}")
        ReminderAlertSignal.raise(alert.id)
        return false
    }
}
