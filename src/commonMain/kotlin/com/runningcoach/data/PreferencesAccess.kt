package com.runningcoach.data

/** Asynchronous access to one account's preferences; updates must not overwrite a concurrent change. */
interface PreferencesAccess {
    suspend fun load(): AppPreferences

    suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences
}
