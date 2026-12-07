package com.runningcoach.web

import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsRead
import com.runningcoach.app.WriteReservations
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.PreferenceResources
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
    suspend fun start(
        athleteId: String,
        folderId: Long,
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
            if (existing != null) {
                return@runOrBusy if (existing.ownerId == session.ownerId && existing.athleteId == athleteId) {
                    BrowserPlanHistoryResult.Existing
                } else {
                    BrowserPlanHistoryResult.Refused("This plan's browser history belongs to another athlete.")
                }
            }
            val folder = session.ownerFolders().firstOrNull { it.id == folderId }
            val shared =
                (
                    PlanDetailsBlock.read(
                        folder?.description,
                        session.ownerId,
                        athleteId,
                        folderId,
                    ) as? PlanDetailsRead.Found
                )?.record
            if (shared == null ||
                shared.external ||
                shared.requestedStartDate == null ||
                shared.runsPerWeek == null ||
                shared.basis == null ||
                shared.walksCounted == null ||
                shared.planType == PlanType.RACE.name &&
                (shared.raceDate == null || shared.raceDistanceMeters == null)
            ) {
                return@runOrBusy BrowserPlanHistoryResult.Refused(
                    "Plan details are unavailable. Edit this plan in the desktop app before editing it on the web.",
                )
            }
            if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The selected athlete changed. Open the workout again.")
            }
            val preferences = (previous ?: AppPreferences(ownerAthleteId = session.ownerId))
            val next = preferences.copy(plans = preferences.plans + ("$folderId" to shared.copy(browserHistoryStartedOn = "$today")))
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
