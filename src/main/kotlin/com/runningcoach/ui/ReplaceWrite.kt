package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.RevisionService
import com.runningcoach.app.prefsIo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Reads what applying a revision of the plan [ctx] analysed replaces for [athleteId] now ([RevisionService.replacing]);
 * one that failed, or found that plan no longer applied, reads as none, so the card's Apply stays off.
 */
internal suspend fun RevisionService.replaceRead(
    ctx: AcceptContext,
    athleteId: String,
): ReplaceRead = ReplaceRead(athleteId, stoppable({}) { replacing(ctx, athleteId) } as? CreateResult.NeedsReplaceConfirmation)

/** Whether a write for the selected athlete is in flight (SPEC AC 101). */
internal fun AthleteSession.writingFlow(): Flow<Boolean> = combine(writes.inFlight, selectedAthleteId) { ids, id -> id in ids }

/**
 * Stores [fingerprint] among [athleteId]'s rejected suggestions, so later analyses omit that card (AC 96, SPEC AC 147);
 * throws `PreferencesException` when the preferences file cannot be written.
 */
internal suspend fun AthleteSession.rejectFingerprint(
    athleteId: String,
    fingerprint: String,
) {
    services.prefsIo("use") { store ->
        store.update { p -> p.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + fingerprint) } }
    }
}
