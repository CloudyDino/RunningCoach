package com.runningcoach.data

/** Asynchronous access to one account's preferences; updates must not overwrite a concurrent change. */
interface PreferencesAccess {
    suspend fun load(): AppPreferences

    suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences
}

/** Safety history is unavailable or changed concurrently; the operation must be reviewed again. */
class PreferencesAccessException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
