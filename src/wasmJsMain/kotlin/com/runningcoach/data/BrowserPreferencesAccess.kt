package com.runningcoach.data

import com.runningcoach.app.WriteReservations
import kotlinx.coroutines.currentCoroutineContext

/**
 * Requires an existing, independently verified safety record. A missing record refuses the update, and so does a stale
 * revision unless only partitions the update neither reserves nor declares moved on meanwhile; then it is applied again
 * to the fresh record. A failed or cancelled transaction may have committed and must be read back before retrying.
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
        var previous = snapshot(resources)
        while (true) {
            val next = transform(previous.preferences)
            val replaced =
                try {
                    store.replace(previous, next, resources)
                } catch (e: IllegalArgumentException) {
                    throw PreferencesAccessException("Browser safety history cannot be saved; review the operation again", e)
                } catch (e: BrowserStorageException) {
                    throw PreferencesAccessException("Browser storage could not save safety history; check the result before retrying", e)
                }
            if (replaced) return next.withAwayPeriodIds()
            previous = rebased(previous, resources)
                ?: throw PreferencesAccessException("Browser preferences changed since they were read; review the operation again")
        }
    }

    /**
     * The fresh record to apply a scoped update to again, once its write found [previous]'s revision gone: only while the
     * partitions that moved on are ones it neither reserves nor declares, which other writes may change meanwhile (each
     * refusal means one was stored). Null when one of its own moved on, or for an update of the whole record.
     */
    private suspend fun rebased(
        previous: BrowserPreferencesStore.Snapshot,
        resources: Set<String>?,
    ): BrowserPreferencesStore.Snapshot? {
        val declared = resources ?: previous.scopedIntent?.resources?.toSet() ?: return null
        if ("*" in declared) return null
        val fresh = snapshot(resources)
        val moved = BrowserPreferenceResources.changed(previous.preferences, fresh.preferences)
        return fresh.takeIf { "*" !in moved && moved.none { m -> declared.any { WriteReservations.conflicts(m, it) } } }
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
        return snapshot ?: throw PreferencesAccessException("Browser safety history is missing; writes cannot continue", missing = true)
    }
}
