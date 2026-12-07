package com.runningcoach.web

import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType

internal sealed interface BrowserPlanHistoryResult {
    data object Started : BrowserPlanHistoryResult

    data object Existing : BrowserPlanHistoryResult

    data object Busy : BrowserPlanHistoryResult

    data class Refused(
        val message: String,
    ) : BrowserPlanHistoryResult
}

/**
 * Starts partial local history only after the user has seen the notice. This is not a claim about changes on other
 * devices or before browser data was cleared. The guarded fresh reads also reject incomplete shared plan intent.
 */
internal class BrowserPlanHistory(
    private val session: BrowserCalendarSession,
    private val store: BrowserPreferencesStore,
) {
    suspend fun available(
        athleteId: String,
        folderId: Long,
    ): Boolean = details(athleteId, folderId) != null

    suspend fun owned(folderId: Long): Boolean = session.ownerFolders().singleOrNull { it.id == folderId }?.athleteId == session.ownerId

    private suspend fun details(
        athleteId: String,
        folderId: Long,
    ): PlanRecord? {
        val folder = session.ownerFolders().singleOrNull { it.id == folderId }
        val shared =
            (
                PlanDetailsBlock.read(
                    folder?.description?.takeIf { folder.athleteId == session.ownerId },
                    session.ownerId,
                    athleteId,
                    folderId,
                ) as? PlanDetailsRead.Found
            )?.record
        return shared?.takeIf {
            !it.external &&
                it.requestedStartDate != null &&
                it.runsPerWeek != null &&
                it.basis != null &&
                it.walksCounted != null &&
                (it.planType != PlanType.RACE.name || it.raceDate != null && it.raceDistanceMeters != null)
        }
    }

    suspend fun start(
        athleteId: String,
        folderId: Long,
        externalMethod: MethodId? = null,
    ): BrowserPlanHistoryResult {
        val epoch = session.selectionEpoch
        return session.writes.runOrBusy(athleteId, BrowserPlanHistoryResult.Busy) {
            if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The selected athlete changed. Open the workout again.")
            }
            val plan = session.verificationTrainingPlan(athleteId)
            if (plan.trainingPlanId != folderId) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The applied plan changed. Refresh the calendar.")
            }
            val today =
                session.analysisAthleteToday(plan)
                    ?: return@runOrBusy BrowserPlanHistoryResult.Refused("Set your time zone in intervals.icu before editing.")
            val resources = setOf(PreferenceResources.plan("$folderId"), WriteReservations.plan(session.ownerId, folderId))
            val snapshot = store.load(session.ownerId, resources)
            val previous = snapshot?.preferences
            val existing = previous?.plans?.get("$folderId")
            if (existing != null && (existing.ownerId != session.ownerId || existing.athleteId != athleteId)) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("This plan's browser history belongs to another athlete.")
            }
            val shared = details(athleteId, folderId)
            if (shared == null && (existing == null && externalMethod == null || !owned(folderId))) {
                return@runOrBusy BrowserPlanHistoryResult.Refused(
                    "Plan details are unavailable or the folder is not owned by this account.",
                )
            }
            if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The selected athlete changed. Open the workout again.")
            }
            if (existing != null && (shared == null || !existing.external)) return@runOrBusy BrowserPlanHistoryResult.Existing
            val chosen =
                if (existing != null && shared != null) {
                    shared.copy(
                        movedEvents = existing.movedEvents,
                        movedWorkouts = existing.movedWorkouts,
                        acceptedDeviations = existing.acceptedDeviations,
                        deletedWorkouts = existing.deletedWorkouts,
                        browserHistoryStartedOn = existing.browserHistoryStartedOn,
                    )
                } else {
                    shared
                        ?: PlanRecord(folderId, session.ownerId, athleteId, checkNotNull(externalMethod).name, origin = PlanOrigin.EXTERNAL)
                }
            val preferences = previous ?: AppPreferences(ownerAthleteId = session.ownerId)
            val next =
                preferences.copy(
                    plans =
                        preferences.plans +
                            ("$folderId" to chosen.copy(browserHistoryStartedOn = chosen.browserHistoryStartedOn ?: "$today")),
                )
            val saved =
                if (snapshot == null) {
                    store.createAfterHistoryVerified(next)
                } else {
                    store.replace(snapshot, next, resources)
                }
            if (saved) BrowserPlanHistoryResult.Started else BrowserPlanHistoryResult.Refused("Browser history changed. Try again.")
        }
    }
}
