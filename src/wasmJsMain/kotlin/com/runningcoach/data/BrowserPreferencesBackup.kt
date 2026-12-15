package com.runningcoach.data

import com.runningcoach.app.BrowserWriteGuard
import com.runningcoach.app.BrowserWriteResources
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Authorization freshly read from intervals.icu for the connected account. */
internal data class BrowserAuthorization(
    val ownerId: String,
    val athleteIds: Set<String>,
)

/**
 * Credential-free backup and all-or-nothing import preparation. A backup can be stale; neither its timestamp nor its
 * contents establish complete or current history. The caller must review it and resolve that uncertainty before writes.
 */
internal class BrowserPreferencesBackup(
    private val store: BrowserPreferencesStore,
) {
    sealed interface Review {
        val exportedAt: Instant

        data class Conflict(
            override val exportedAt: Instant,
            val planIds: List<String>,
            val athleteIds: List<String>,
        ) : Review

        class Ready internal constructor(
            override val exportedAt: Instant,
            val ownerId: String,
            val planIds: List<String>,
            val athleteIds: List<String>,
            internal val source: BrowserPreferencesBackup,
            internal val previous: BrowserPreferencesStore.Snapshot?,
            internal val result: AppPreferences,
        ) : Review
    }

    fun export(
        snapshot: BrowserPreferencesStore.Snapshot,
        exportedAt: Instant,
    ): String {
        val ownerId = requireNotNull(snapshot.preferences.ownerAthleteId)
        val payload = BrowserPreferencesCodec.encode(snapshot.preferences)
        val validated = BrowserPreferencesCodec.decode(payload, ownerId)
        return json.encodeToString(Envelope(FORMAT, VERSION, exportedAt.toString(), validated))
    }

    suspend fun review(
        backup: String,
        ownerId: String,
        authorizedAthletes: Set<String>,
    ): Review {
        require(ownerId in authorizedAthletes) { "Backup owner is not authorized" }
        val envelope = json.decodeFromString<Envelope>(backup)
        require(envelope.format == FORMAT && envelope.version == VERSION) { "Unsupported browser backup format" }
        require(
            json.encodeToString(envelope) == backup ||
                RetiredBasisFields.canonicalButRetired(json, json.encodeToJsonElement(Envelope.serializer(), envelope), backup),
        ) { "Browser backup is not canonical or contains lost data" }
        val exportedAt = Instant.parse(envelope.exportedAt)
        val payload = json.encodeToString(AppPreferences.serializer(), envelope.preferences)
        val imported = BrowserPreferencesCodec.decode(payload, ownerId)
        val athleteIds =
            (
                imported.athletes.keys +
                    imported.coachedAthleteIds +
                    imported.athleteNames.keys +
                    imported.plans.values.flatMap { plan ->
                        listOf(plan.athleteId) +
                            plan.movedEvents.values.map { it.athleteId } +
                            plan.deletedWorkouts.values.map { it.athleteId }
                    }
            ).toSet()
        require(athleteIds.all { it.isNotBlank() && it in authorizedAthletes }) { "Backup contains unauthorized athletes" }
        val current = store.load(ownerId)
        val existing = current?.preferences
        val planConflicts =
            imported.plans.keys
                .filter { it in existing?.plans.orEmpty() && imported.plans[it] != existing?.plans?.get(it) }
                .sorted()
        val athleteConflicts =
            imported.athletes.keys
                .filter { it in existing?.athletes.orEmpty() && imported.athletes[it] != existing?.athletes?.get(it) }
                .sorted()
        if (planConflicts.isNotEmpty() || athleteConflicts.isNotEmpty()) {
            return Review.Conflict(exportedAt, planConflicts, athleteConflicts)
        }

        // Only whole, non-conflicting plan and athlete records are added to an existing browser.
        val result =
            existing?.copy(
                plans = existing.plans + imported.plans,
                athletes = existing.athletes + imported.athletes,
            ) ?: imported
        return Review.Ready(
            exportedAt,
            ownerId,
            imported.plans.keys.sorted(),
            athleteIds.sorted(),
            this,
            current,
            result,
        )
    }

    /**
     * Call only after explicit confirmation and while holding the relevant cross-tab guard, after revalidating athlete
     * access. False means storage changed since review; review again. If cancelled or storage fails, read back before retrying.
     */
    private suspend fun writeReviewedImport(review: Review.Ready): Boolean {
        require(review.source === this) { "Import review belongs to another store" }
        return review.previous?.let { store.replace(it, review.result) }
            ?: store.createAfterHistoryVerified(review.result)
    }

    /**
     * Review precedes confirmation; after confirmation, lock the affected resources and recheck authorization before
     * attempting the revision-checked transaction. Network and UI integration supply [authorize].
     */
    class Import(
        private val backup: BrowserPreferencesBackup,
        private val guard: BrowserWriteGuard,
        private val authorize: suspend () -> BrowserAuthorization,
    ) {
        enum class Result { IMPORTED, BUSY, STALE }

        suspend fun review(
            file: String,
            ownerId: String,
        ): Review {
            val access = authorize()
            check(access.ownerId == ownerId) { "Connected account does not match the backup owner" }
            return backup.review(file, ownerId, access.athleteIds)
        }

        suspend fun importAfterConfirmation(review: Review.Ready): Result {
            val resources =
                setOf(BrowserWriteResources.ownerLibrary(review.ownerId)) +
                    (review.athleteIds + review.ownerId).map(BrowserWriteResources::athlete)
            return guard.runOrBusy(resources, Result.BUSY) {
                val access = authorize()
                check(access.ownerId == review.ownerId && review.ownerId in access.athleteIds) {
                    "Connected account changed since backup review"
                }
                check(review.athleteIds.all { it in access.athleteIds }) { "Athlete access changed since backup review" }
                if (backup.writeReviewedImport(review)) Result.IMPORTED else Result.STALE
            }
        }
    }

    @Serializable
    private data class Envelope(
        val format: String,
        val version: Int,
        val exportedAt: String,
        val preferences: AppPreferences,
    )

    private companion object {
        const val FORMAT = "RunningCoach browser preferences"
        const val VERSION = 1
        val json = Json { encodeDefaults = true }
    }
}
