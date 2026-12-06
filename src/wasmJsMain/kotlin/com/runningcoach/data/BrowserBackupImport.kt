package com.runningcoach.data

import com.runningcoach.app.BrowserWriteGuard
import com.runningcoach.app.BrowserWriteResources

/** Authorization freshly read from intervals.icu for the connected account. */
internal data class BrowserAuthorization(
    val ownerId: String,
    val athleteIds: Set<String>,
)

/**
 * Import boundary: review precedes confirmation; after confirmation, lock the affected resources and recheck
 * authorization before attempting the revision-checked transaction. Network and UI integration supply [authorize].
 */
internal class BrowserBackupImport(
    private val backup: BrowserPreferencesBackup,
    private val guard: BrowserWriteGuard,
    private val authorize: suspend () -> BrowserAuthorization,
) {
    enum class Result { IMPORTED, BUSY, STALE }

    suspend fun review(
        file: String,
        ownerId: String,
    ): BrowserPreferencesBackup.Review {
        val access = authorize()
        check(access.ownerId == ownerId) { "Connected account does not match the backup owner" }
        return backup.review(file, ownerId, access.athleteIds)
    }

    suspend fun importAfterConfirmation(review: BrowserPreferencesBackup.Review.Ready): Result {
        val resources =
            setOf(BrowserWriteResources.ownerLibrary(review.ownerId)) +
                (review.athleteIds + review.ownerId).map(BrowserWriteResources::athlete)
        return guard.runOrBusy(resources, Result.BUSY) {
            val access = authorize()
            check(access.ownerId == review.ownerId && review.ownerId in access.athleteIds) {
                "Connected account changed since backup review"
            }
            check(review.athleteIds.all { it in access.athleteIds }) { "Athlete access changed since backup review" }
            if (backup.importAfterConfirmation(review)) Result.IMPORTED else Result.STALE
        }
    }
}
