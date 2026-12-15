package com.runningcoach.app

import com.runningcoach.data.loadScoped
import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.CheckNames
import com.runningcoach.domain.CheckResult
import com.runningcoach.domain.CheckStatus
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanVerifier
import com.runningcoach.domain.RunSpikeGuard
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VerificationInput
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import kotlinx.datetime.LocalDate

/** Reads a just-written folder back from intervals.icu with GET requests only and verifies it. */
class VerificationRunner(
    private val session: VerificationSession,
) {
    /**
     * Verifies the owner's folder [folderId] against what was written; [athleteId]'s calendar is read only when the folder is the applied plan. A folder no longer listed fails `workout-count` and
     * skips every other check. A folder is verified as external unless its stored plan record's origin is generated,
     * and from the record's start date, when it has one (SPEC AC 136), with the record's moved workouts, [athleteId]'s
     * mapped events, the deviations it stores (move SPEC AC 106, 118, 134) and, left out, its deleted workouts.
     */
    suspend fun run(
        folderId: Long,
        expectedWorkoutCount: Int,
        method: TrainingMethod?,
        raceDate: LocalDate?,
        scope: VerificationScope,
        athleteId: String,
    ): VerificationReport {
        val folder = session.ownerFolders().firstOrNull { it.id == folderId } ?: return folderNotFound(folderId)
        val workouts = session.folderWorkouts(folderId)
        val planDto = session.verificationTrainingPlan(athleteId)
        val today = session.verificationToday(planDto)
        val applied = AppliedPlanRef(planDto.trainingPlanId, planDto.trainingPlanStartDate?.let(kotlinx.datetime.LocalDate::parse))
        val futureEvents =
            if (applied.trainingPlanId == folderId) session.verificationFutureEvents(today, athleteId) else null
        val resources = preferenceReadResources(athleteId, session.verificationOwnerId, folderId)
        val prefs = session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        val record = prefs.plans[folderId.toString()]
        val intent = record?.takeUnless { it.external }?.let(DtoMapping::planIntent) ?: PlanIntent.NONE
        val basisRuns =
            record
                ?.basis
                ?.let(DtoMapping::progressionBasis)
                ?.recentRuns
                .orEmpty()
        val runHistory = method?.let { RunSpikeGuard.withPostRace(basisRuns, intent, it.volumeUnit) } ?: basisRuns
        return PlanVerifier.verify(
            VerificationInput(
                folder = folder,
                workouts = workouts,
                expectedWorkoutCount = expectedWorkoutCount,
                method = method,
                appliedPlan = applied,
                requestedStartDate = record?.requestedStartDate?.let(kotlinx.datetime.LocalDate::parse),
                raceDate = raceDate,
                futureEvents = futureEvents,
                today = today,
                scope = scope,
                external = record?.external ?: true,
                intent = intent,
                movedWorkoutIds = record?.movedWorkouts?.keys.orEmpty(),
                movedEvents = record?.movedEventsOf(athleteId, futureEvents.orEmpty().map { it.id }).orEmpty(),
                acceptedDeviations = record?.let(DtoMapping::acceptedDeviations).orEmpty(),
                distanceUnit = record.planUnit,
                walksCounted = record.walksCountedIn,
                deletedWorkoutIds = record?.recordedDeletions.orEmpty(),
                runHistory = runHistory,
            ),
        )
    }

    private fun folderNotFound(folderId: Long): VerificationReport {
        val detail = "folder $folderId not found"
        val skipped =
            listOf(
                CheckNames.START_ALIGNMENT,
                CheckNames.ID_ORDER,
                CheckNames.TITLE,
                CheckNames.DURATION,
                CheckNames.PACE_TARGET,
                CheckNames.LONG_RUN,
                CheckNames.RUN_SPIKES,
                CheckNames.RACE_DATE,
                CheckNames.CALENDAR,
            ).map { CheckResult(it, CheckStatus.SKIPPED, detail) }
        return VerificationReport(listOf(CheckResult(CheckNames.WORKOUT_COUNT, CheckStatus.FAIL, detail)) + skipped)
    }
}
