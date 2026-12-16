package com.runningcoach.data

/** Asynchronous access to one account's preferences; updates must not overwrite a concurrent change. */
interface PreferencesAccess {
    suspend fun load(): AppPreferences

    suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences
}

interface ScopedPreferencesAccess : PreferencesAccess {
    /** Reads only the named safety partitions and remote resources; callers must not use other partitions. */
    suspend fun loadScoped(resources: Set<String>): AppPreferences

    /** Updates only the named partitions, after checking their overlapping reservations. */
    suspend fun updateScoped(
        resources: Set<String>,
        transform: (AppPreferences) -> AppPreferences,
    ): AppPreferences
}

suspend fun PreferencesAccess.loadScoped(resources: Set<String>): AppPreferences =
    if (this is ScopedPreferencesAccess) loadScoped(resources) else load()

suspend fun PreferencesAccess.updateScoped(
    resources: Set<String>,
    transform: (AppPreferences) -> AppPreferences,
): AppPreferences = if (this is ScopedPreferencesAccess) updateScoped(resources, transform) else update(transform)

object PreferenceResources {
    fun athlete(id: String): String {
        require(id.isNotBlank())
        return "preferences:athlete:$id"
    }

    fun plan(id: String): String {
        require(id.isNotBlank())
        return "preferences:plan:$id"
    }

    const val DISPLAY = "preferences:display"
}

/** Safety history is unavailable or changed concurrently; the operation must be reviewed again. */
class PreferencesAccessException(
    message: String,
    cause: Throwable? = null,
    val missing: Boolean = false,
) : Exception(message, cause)
