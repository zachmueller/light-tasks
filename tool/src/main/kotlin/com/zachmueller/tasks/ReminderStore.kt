package com.zachmueller.tasks

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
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

    /**
     * Tasks' own schedule: the ids ([ReminderAlert.alertId]) of reminders and snoozes still to
     * ring. Planned by [ReminderSync], rung by [ReminderDelivery].
     */
    suspend fun scheduledIds(): Set<String> = decode(dataStore.data.first()[SCHEDULE_JSON]) ?: emptySet()

    suspend fun schedule(ids: Collection<String>) = editSchedule { it + ids }

    suspend fun unschedule(ids: Collection<String>) = editSchedule { it - ids.toSet() }

    /** Removes and returns what is due at [nowMillis], in one edit, so nothing is delivered twice. */
    suspend fun takeDue(nowMillis: Long): List<ReminderAlert> {
        var due = emptyList<ReminderAlert>()
        dataStore.edit { prefs ->
            val current = decode<Set<String>>(prefs[SCHEDULE_JSON]) ?: emptySet()
            due = firedAlerts(current, nowMillis)
            if (due.isNotEmpty()) prefs[SCHEDULE_JSON] = json.encodeToString(current - due.map { it.alertId }.toSet())
        }
        return due
    }

    private suspend fun editSchedule(transform: (Set<String>) -> Set<String>) {
        dataStore.edit { prefs ->
            val current = decode<Set<String>>(prefs[SCHEDULE_JSON]) ?: emptySet()
            prefs[SCHEDULE_JSON] = json.encodeToString(transform(current))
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

    val checkInterval: Flow<ReminderCheckInterval> =
        dataStore.data.map { ReminderCheckInterval.fromStorage(it[CHECK_MINUTES]) }

    suspend fun setCheckInterval(interval: ReminderCheckInterval) {
        dataStore.edit { it[CHECK_MINUTES] = interval.minutes }
    }

    val homeView: Flow<HomeView> = dataStore.data.map { HomeView.fromStorage(it[HOME_VIEW]) }.distinctUntilChanged()

    suspend fun setHomeView(view: HomeView) {
        dataStore.edit { it[HOME_VIEW] = view.storageValue }
    }

    /**
     * The account's automatic reminder minutes (null: off) and user id, as last fetched; null
     * if never fetched.
     */
    suspend fun autoReminder(): Pair<Int?, String>? {
        val prefs = dataStore.data.first()
        val minutes = prefs[AUTO_REMINDER_MINUTES] ?: return null
        return minutes.takeIf { it >= 0 } to prefs[USER_ID].orEmpty()
    }

    suspend fun setAutoReminder(minutes: Int?, userId: String) {
        dataStore.edit {
            it[AUTO_REMINDER_MINUTES] = minutes?.takeIf { m -> m >= 0 } ?: -1
            it[USER_ID] = userId
        }
    }

    /** Whether Tasks has asked for notification permission on its own (it asks once). */
    suspend fun askedForNotifications(): Boolean = dataStore.data.first()[ASKED_NOTIFICATIONS] == true

    suspend fun setAskedForNotifications() {
        dataStore.edit { it[ASKED_NOTIFICATIONS] = true }
    }

    private inline fun <reified T> decode(raw: String?): T? =
        raw?.let { runCatching { json.decodeFromString<T>(it) }.getOrNull() }

    private companion object {
        val PINS_JSON = stringPreferencesKey("reminder_pins_json")
        val FIRED_ALERTS_JSON = stringPreferencesKey("reminder_fired_alerts_json")
        val ALERT_TASKS_JSON = stringPreferencesKey("reminder_alert_tasks_json")
        val SNOOZE_MODE = stringPreferencesKey("setting_snooze_mode")
        val SYNC_MINUTES = intPreferencesKey("setting_sync_minutes")
        val SCHEDULE_JSON = stringPreferencesKey("reminder_schedule_json")
        val CHECK_MINUTES = intPreferencesKey("setting_check_minutes")
        val HOME_VIEW = stringPreferencesKey("setting_home_view")
        val ASKED_NOTIFICATIONS = booleanPreferencesKey("asked_post_notifications")
        val AUTO_REMINDER_MINUTES = intPreferencesKey("todoist_auto_reminder_minutes")
        val USER_ID = stringPreferencesKey("todoist_user_id")
    }
}
