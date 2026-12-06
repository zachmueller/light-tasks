package com.zachmueller.tasks

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days

/** Reminder state and settings, kept in the tool's shared DataStore. */
class ReminderStore(private val dataStore: DataStore<Preferences>) {
    private val json = Json { ignoreUnknownKeys = true }

    val pins: Flow<List<Pin>> = dataStore.data.map { decode(it[PINS_JSON]) ?: emptyList() }

    suspend fun currentPins(): List<Pin> = pins.first()

    suspend fun addPins(new: List<Pin>) = editPins { addPins(it, new) }

    suspend fun removePin(taskId: String) = editPins { pins -> pins.filterNot { it.taskId == taskId } }

    /** Replaces pinned task snapshots with fresher copies, and drops pins for tasks in [gone]. */
    suspend fun refreshPins(latest: Map<String, TodoistTask>, gone: Set<String>) = editPins { pins ->
        pins.filterNot { it.taskId in gone }.map { pin -> latest[pin.taskId]?.let { pin.copy(task = it) } ?: pin }
    }

    private suspend fun editPins(transform: (List<Pin>) -> List<Pin>) {
        dataStore.edit { prefs ->
            val current = decode<List<Pin>>(prefs[PINS_JSON]) ?: emptyList()
            prefs[PINS_JSON] = json.encodeToString(transform(current))
        }
    }

    /** Alert ids that have already fired (and been pinned) on this phone, pruned after a week. */
    suspend fun firedAlertIds(): Set<String> = decode(dataStore.data.first()[FIRED_ALERTS_JSON]) ?: emptySet()

    suspend fun markFired(alertIds: Collection<String>, nowMillis: Long) {
        dataStore.edit { prefs ->
            val current = decode<Set<String>>(prefs[FIRED_ALERTS_JSON]) ?: emptySet()
            val cutoff = nowMillis - 7.days.inWholeMilliseconds
            val kept = (current + alertIds).filter { id ->
                (ReminderAlert.parse(id)?.fireAtMillis ?: 0L) >= cutoff
            }.toSet()
            prefs[FIRED_ALERTS_JSON] = json.encodeToString(kept)
        }
    }

    /** The task behind each scheduled alert, so a fired alert can be pinned without a fetch. */
    suspend fun alertTasks(): Map<String, TodoistTask> = decode(dataStore.data.first()[ALERT_TASKS_JSON]) ?: emptyMap()

    suspend fun putAlertTasks(tasks: Collection<TodoistTask>, replace: Boolean) {
        dataStore.edit { prefs ->
            val current = if (replace) emptyMap() else decode<Map<String, TodoistTask>>(prefs[ALERT_TASKS_JSON]) ?: emptyMap()
            prefs[ALERT_TASKS_JSON] = json.encodeToString(current + tasks.associateBy { it.id })
        }
    }

    val snoozeMode: Flow<SnoozeMode> = dataStore.data.map { SnoozeMode.fromStorage(it[SNOOZE_MODE]) }

    suspend fun setSnoozeMode(mode: SnoozeMode) {
        dataStore.edit { it[SNOOZE_MODE] = mode.storageValue }
    }

    val syncInterval: Flow<SyncInterval> = dataStore.data.map { SyncInterval.fromStorage(it[SYNC_MINUTES]) }

    suspend fun setSyncInterval(interval: SyncInterval) {
        dataStore.edit { it[SYNC_MINUTES] = interval.minutes }
    }

    private inline fun <reified T> decode(raw: String?): T? =
        raw?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private companion object {
        val PINS_JSON = stringPreferencesKey("reminder_pins_json")
        val FIRED_ALERTS_JSON = stringPreferencesKey("reminder_fired_alerts_json")
        val ALERT_TASKS_JSON = stringPreferencesKey("reminder_alert_tasks_json")
        val SNOOZE_MODE = stringPreferencesKey("setting_snooze_mode")
        val SYNC_MINUTES = intPreferencesKey("setting_sync_minutes")
    }
}
