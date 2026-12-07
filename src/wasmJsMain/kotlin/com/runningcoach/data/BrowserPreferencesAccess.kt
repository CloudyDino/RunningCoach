package com.runningcoach.data

/**
 * Requires an existing, independently verified safety record. A stale revision or missing record refuses the update;
 * a failed or cancelled transaction may have committed and must be read back before retrying.
 */
internal class BrowserPreferencesAccess(
    private val store: BrowserPreferencesStore,
    private val ownerId: String,
) : PreferencesAccess {
    init {
        require(ownerId.isNotBlank())
    }

    override suspend fun load(): AppPreferences = snapshot().preferences

    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences {
        val previous = snapshot()
        val next = transform(previous.preferences)
        if (!store.replace(previous, next)) {
            throw PreferencesAccessException("Browser preferences changed since they were read; review the operation again")
        }
        return next.withAwayPeriodIds()
    }

    private suspend fun snapshot(): BrowserPreferencesStore.Snapshot =
        store.load(ownerId) ?: throw PreferencesAccessException("Browser safety history is missing; writes cannot continue")
}
