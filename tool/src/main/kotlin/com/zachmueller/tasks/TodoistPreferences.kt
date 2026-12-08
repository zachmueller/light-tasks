package com.zachmueller.tasks

import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

/**
 * DataStore keys for the tool's single shared Preferences store (named
 * `DEFAULT_DATASTORE` by the SDK). Same pattern as the weather example's
 * `WeatherPreferences`.
 */
internal object TodoistPreferences {
    /**
     * The Todoist API token in plaintext, as versions before [API_TOKEN_ENCRYPTED] saved it. Only
     * read so [TokenStore] can encrypt it and remove it; never written.
     */
    val API_TOKEN = stringPreferencesKey("api_token")

    /** The Todoist API token, encrypted with a Keystore key. Read and write it through [TokenStore] only. */
    val API_TOKEN_ENCRYPTED = stringPreferencesKey("api_token_encrypted")

    /** JSON-encoded cache of the last successful Upcoming fetch (for offline). */
    val TASKS_JSON = stringPreferencesKey("tasks_json")

    /**
     * When the fetch behind [TASKS_JSON] was made (epoch millis), by the home screen or the
     * background sync: Upcoming doesn't refetch on showing again within [REFRESH_THROTTLE] of it.
     */
    val LAST_FETCH_MILLIS = longPreferencesKey("last_fetch_millis")

    /** JSON-encoded project id → name map; superseded by [LOOKUPS_JSON], read only as a fallback. */
    val PROJECT_NAMES_JSON = stringPreferencesKey("project_names_json")

    /** JSON-encoded [Lookups] (projects, sections, labels, collaborators) from the last successful sync. */
    val LOOKUPS_JSON = stringPreferencesKey("lookups_json")

    /** JSON-encoded project id → its tasks, from the last fetch of each project opened (for offline). */
    val PROJECT_TASKS_JSON = stringPreferencesKey("project_tasks_json")

    /** JSON-encoded task id → its comments, saved each time a task's detail screen loads them (for offline). */
    val COMMENTS_JSON = stringPreferencesKey("comments_json")
}
