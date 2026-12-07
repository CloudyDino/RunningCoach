package com.runningcoach.data

import kotlinx.coroutines.currentCoroutineContext

/**
 * Requires an existing, independently verified safety record. A stale revision or missing record refuses the update;
 * a failed or cancelled transaction may have committed and must be read back before retrying.
 */
internal class BrowserPreferencesAccess(
    private val store: BrowserPreferencesStore,
    private val ownerId: String,
) : ScopedPreferencesAccess {
    init {
        require(ownerId.isNotBlank())
    }

    override suspend fun load(): AppPreferences = snapshot().preferences

    override suspend fun loadScoped(resources: Set<String>): AppPreferences = snapshot(resources).preferences

    override suspend fun update(transform: (AppPreferences) -> AppPreferences): AppPreferences = updateWithScope(null, transform)

    override suspend fun updateScoped(
        resources: Set<String>,
        transform: (AppPreferences) -> AppPreferences,
    ): AppPreferences = updateWithScope(resources, transform)

    private suspend fun updateWithScope(
        resources: Set<String>?,
        transform: (AppPreferences) -> AppPreferences,
    ): AppPreferences {
        val previous = snapshot(resources)
        val next = transform(previous.preferences)
        val replaced =
            try {
                store.replace(previous, next, resources)
            } catch (e: IllegalArgumentException) {
                throw PreferencesAccessException("Browser safety history cannot be saved; review the operation again", e)
            } catch (e: BrowserStorageException) {
                throw PreferencesAccessException("Browser storage could not save safety history; check the result before retrying", e)
            }
        if (!replaced) {
            throw PreferencesAccessException("Browser preferences changed since they were read; review the operation again")
        }
        return next.withAwayPeriodIds()
    }

    private suspend fun snapshot(resources: Set<String>? = null): BrowserPreferencesStore.Snapshot {
        val snapshot =
            try {
                val context = currentCoroutineContext()[BrowserPendingWriteContext]
                when {
                    context?.scopedIntent != null ->
                        store.loadScoped(ownerId, context.scopedIntent, resources ?: context.scopedIntent.resources.toSet())
                    context?.intent != null -> store.loadPending(ownerId, context.intent)
                    else -> store.load(ownerId, resources ?: setOf("*"))
                }
            } catch (e: IllegalArgumentException) {
                throw PreferencesAccessException("Browser safety history is invalid; writes cannot continue", e)
            } catch (e: BrowserStorageException) {
                throw PreferencesAccessException("Browser storage is unavailable or invalid; safety history cannot be read", e)
            } catch (e: BrowserPendingWriteException) {
                throw PreferencesAccessException("An earlier browser write must be reconciled before continuing", e)
            }
        return snapshot ?: throw PreferencesAccessException("Browser safety history is missing; writes cannot continue")
    }
}
