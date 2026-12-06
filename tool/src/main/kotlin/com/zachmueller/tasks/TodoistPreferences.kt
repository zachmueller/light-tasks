package com.zachmueller.tasks

import androidx.datastore.preferences.core.stringPreferencesKey

/**
 * DataStore keys for the tool's single shared Preferences store (named
 * `DEFAULT_DATASTORE` by the SDK). Same pattern as the weather example's
 * `WeatherPreferences`.
 */
internal object TodoistPreferences {
    /** The Todoist API token pasted by the user. */
    val API_TOKEN = stringPreferencesKey("api_token")

    /** JSON-encoded cache of the last successful Upcoming fetch (for offline). */
    val TASKS_JSON = stringPreferencesKey("tasks_json")

    /** JSON-encoded project id → name map from the last successful fetch. */
    val PROJECT_NAMES_JSON = stringPreferencesKey("project_names_json")
}
