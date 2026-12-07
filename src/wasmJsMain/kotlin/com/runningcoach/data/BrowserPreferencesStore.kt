package com.runningcoach.data

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json

/**
 * Browser preferences are deliberately stricter than desktop's legacy reader: any change or loss during decoding
 * rejects the record. A missing record is returned as null, never silently replaced with empty safety history. This
 * cannot prove that a well-formed record contains the complete history; callers must establish that separately.
 */
internal class BrowserPreferencesStore(
    databaseName: String,
) {
    private val records = BrowserRecordStore(databaseName)

    data class Snapshot(
        val revision: String,
        val preferences: AppPreferences,
        val pending: String? = null,
    )

    suspend fun load(ownerId: String): Snapshot? {
        require(ownerId.isNotBlank())
        val snapshot = records.load() ?: return null
        if (snapshot.pending != null) throw BrowserPendingWriteException()
        val preferences = BrowserPreferencesCodec.decode(snapshot.payload, ownerId)
        return Snapshot(snapshot.revision, preferences)
    }

    /** Loads only the exact pending intent owned by the active guarded write. */
    suspend fun loadPending(
        ownerId: String,
        intent: String,
    ): Snapshot {
        require(ownerId.isNotBlank() && intent.isNotBlank())
        val snapshot = records.load() ?: throw BrowserPendingWriteException()
        if (snapshot.pending != intent) throw BrowserPendingWriteException()
        return Snapshot(snapshot.revision, BrowserPreferencesCodec.decode(snapshot.payload, ownerId), intent)
    }

    /**
     * Only call after independently establishing that creating a new record will not discard needed history.
     * A false result means a record already exists and must be loaded and checked instead.
     */
    suspend fun createAfterHistoryVerified(preferences: AppPreferences): Boolean =
        records.create(BrowserPreferencesCodec.encode(preferences))

    /** A false result means the snapshot is stale or missing; the caller must reload instead of overwriting it. */
    suspend fun replace(
        snapshot: Snapshot,
        preferences: AppPreferences,
    ): Boolean {
        require(snapshot.preferences.ownerAthleteId == preferences.ownerAthleteId) { "Cannot change preference owner" }
        val payload = BrowserPreferencesCodec.encode(preferences)
        return if (snapshot.pending == null) {
            records.replace(snapshot.revision, payload)
        } else {
            records.replacePending(snapshot.revision, payload, snapshot.pending)
        }
    }
}

internal class BrowserPendingWriteException : Exception("An earlier browser write must be reconciled before continuing")

/**
 * Version 1 stores only this encoder's exact output. Re-encoding before use catches unknown or missing fields, legacy
 * transformations that discard history, duplicate keys and non-canonical input. Future formats need explicit migrations.
 */
internal object BrowserPreferencesCodec {
    private val json = Json { encodeDefaults = true }

    fun encode(preferences: AppPreferences): String {
        val normalized = preferences.withAwayPeriodIds()
        validate(normalized, requireNotNull(normalized.ownerAthleteId))
        return json.encodeToString(AppPreferences.serializer(), normalized)
    }

    fun decode(
        payload: String,
        ownerId: String,
    ): AppPreferences {
        val preferences = json.decodeFromString(AppPreferences.serializer(), payload)
        require(json.encodeToString(AppPreferences.serializer(), preferences) == payload) {
            "Browser preferences are not a canonical, lossless version 1 record"
        }
        validate(preferences, ownerId)
        return preferences
    }

    private fun validate(
        preferences: AppPreferences,
        ownerId: String,
    ) {
        require(ownerId.isNotBlank() && preferences.ownerAthleteId == ownerId) { "Browser preferences owner does not match" }
        preferences.athletes.forEach { (athleteId, settings) ->
            require(athleteId.isNotBlank()) { "Browser athlete identity is invalid" }
            val awayIds = settings.awayPeriods.map { it.id }
            require(awayIds.all { !it.isNullOrBlank() } && awayIds.distinct().size == awayIds.size) {
                "Browser away-period identifiers are invalid"
            }
            require(settings.awayPeriods.all { validRange(it.first, it.last) }) { "Browser away-period dates are invalid" }
            require(settings.manualRaceResults.all { isValidStoredDate(it.date) }) { "Browser race-result date is invalid" }
            require(
                settings.injuryReports.all { report ->
                    isValidStoredDate(report.startDate) && (report.resolvedOn == null || isValidStoredDate(report.resolvedOn))
                },
            ) { "Browser injury-report date is invalid" }
        }
        preferences.plans.forEach { (key, plan) ->
            require(key == plan.folderId.toString() && plan.ownerId == ownerId && plan.athleteId.isNotBlank()) {
                "Browser plan identity is invalid"
            }
            require(plan.movedEvents.values.all { it.athleteId.isNotBlank() }) { "Moved event has no athlete" }
            require(plan.movedWorkouts.values.all(::isValidStoredDate)) { "Moved workout has an invalid date" }
            require(plan.acceptedDeviations.all(::validDeviation)) { "Accepted deviation is invalid" }
            require(listOfNotNull(plan.raceDate, plan.requestedStartDate, plan.builtOn).all(::isValidStoredDate)) {
                "Browser plan date is invalid"
            }
            require(plan.stretches.all { validRange(it.first, it.last) }) { "Browser plan stretch is invalid" }
            require(plan.runCaps?.keys?.all(::isValidStoredDate) != false) { "Browser plan run-cap date is invalid" }
            require(plan.realignedLayoff?.let { validRange(it.first, it.last) } != false) { "Browser realignment dates are invalid" }
            require(plan.goalBeforeLayoff?.let { validRange(it.layoffStart, it.layoffLast ?: it.layoffStart) } != false) {
                "Browser goal layoff dates are invalid"
            }
            require(
                plan.deletedWorkouts.values.all {
                    it.athleteId.isNotBlank() &&
                        isValidStoredDate(it.date) &&
                        it.state in DeletionState.ALL &&
                        it.accepted.all(::validDeviation)
                },
            ) { "Deleted workout is invalid" }
        }
    }

    private fun validDeviation(deviation: AcceptedDeviationRecord): Boolean =
        isValidStoredDate(deviation.date) &&
            (deviation.weekMonday == null || isValidStoredDate(deviation.weekMonday)) &&
            deviation.targets.values.all(::isValidStoredDate)

    private fun validRange(
        first: String,
        last: String,
    ): Boolean = isValidStoredDate(first) && isValidStoredDate(last) && LocalDate.parse(first) <= LocalDate.parse(last)
}
