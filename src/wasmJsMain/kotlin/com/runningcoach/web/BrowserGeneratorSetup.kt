package com.runningcoach.web

import com.runningcoach.app.preferenceReadResources
import com.runningcoach.data.AppPreferences
import com.runningcoach.data.BrowserPendingWriteException
import com.runningcoach.data.BrowserPreferencesStore
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.MethodId
import com.runningcoach.ui.GENERATOR_TIME_ZONE_REQUIRED
import com.runningcoach.ui.PlanHistoryGate
import com.runningcoach.ui.PlanHistoryGateState
import com.runningcoach.ui.readLoadErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class BrowserGeneratorSetup(
    private val session: BrowserSession,
    private val store: BrowserPreferencesStore,
    private val history: BrowserPlanHistory,
    private val loadError: (IntervalsApiException) -> String = { readLoadErrorText(it) },
) : PlanHistoryGate {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(PlanHistoryGateState())
    override val state = mutable.asStateFlow()
    override val partialHistory = true

    override suspend fun refresh(athleteId: String) =
        mutex.withLock {
            runOperation(athleteId) { inspect(athleteId) }
        }

    override suspend fun confirm(
        athleteId: String,
        method: MethodId?,
    ) = mutex.withLock {
        val reviewed = mutable.value
        if (reviewed.athleteId != athleteId || !reviewed.needsHistory || reviewed.needsMethod && method == null) return@withLock
        runOperation(athleteId) {
            val result =
                if (reviewed.folderId != null) {
                    history.start(athleteId, reviewed.folderId, method)
                } else {
                    startWithoutAppliedPlan(athleteId)
                }
            when (result) {
                BrowserPlanHistoryResult.Started, BrowserPlanHistoryResult.Existing -> inspect(athleteId)
                BrowserPlanHistoryResult.Busy -> mutable.update { it.copy(error = "Another change is in progress. Try again.") }
                is BrowserPlanHistoryResult.Refused -> mutable.update { it.copy(error = result.message) }
            }
        }
    }

    private suspend fun inspect(athleteId: String) {
        val epoch = session.selectionEpoch
        val plan = session.verificationTrainingPlan(athleteId)
        if (session.analysisAthleteToday(plan) == null) {
            if (session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) {
                mutable.value = PlanHistoryGateState(athleteId, error = GENERATOR_TIME_ZONE_REQUIRED)
            }
            return
        }
        val planId = plan.trainingPlanId
        val resources = preferenceReadResources(athleteId, session.ownerId, planId)
        var preferences = store.load(session.ownerId, resources)?.preferences
        var record = planId?.let { preferences?.plans?.get("$it") }
        if (planId != null && record?.external == true && record.ownerId == session.ownerId && record.athleteId == athleteId) {
            try {
                if (history.start(athleteId, planId) == BrowserPlanHistoryResult.Started) {
                    preferences = store.load(session.ownerId, resources)?.preferences ?: preferences
                    record = preferences?.plans?.get("$planId")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                println("Plan details refresh failed: ${e::class.simpleName}")
            }
        }
        if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) return
        val next =
            when {
                record != null && (record.ownerId != session.ownerId || record.athleteId != athleteId) ->
                    PlanHistoryGateState(athleteId, error = "This plan's browser history belongs to another athlete.")
                planId == null && preferences != null || record != null -> PlanHistoryGateState(athleteId, ready = true)
                planId == null -> PlanHistoryGateState(athleteId, needsHistory = true)
                history.available(athleteId, planId) -> PlanHistoryGateState(athleteId, needsHistory = true, folderId = planId)
                history.owned(planId) ->
                    PlanHistoryGateState(athleteId, needsHistory = true, needsMethod = true, folderId = planId)
                else ->
                    PlanHistoryGateState(athleteId, error = "This plan's details are unavailable; browser history cannot be started.")
            }
        if (session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) mutable.value = next
    }

    private suspend fun startWithoutAppliedPlan(athleteId: String): BrowserPlanHistoryResult {
        val epoch = session.selectionEpoch
        return session.writes.runOrBusy(athleteId, BrowserPlanHistoryResult.Busy) {
            if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The selected athlete changed. Try again.")
            }
            if (session.verificationTrainingPlan(athleteId).trainingPlanId != null) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The applied plan changed. Reload before continuing.")
            }
            if (session.selectedAthleteId.value != athleteId || session.selectionEpoch != epoch) {
                return@runOrBusy BrowserPlanHistoryResult.Refused("The selected athlete changed. Try again.")
            }
            if (store.createAfterHistoryVerified(AppPreferences(ownerAthleteId = session.ownerId))) {
                BrowserPlanHistoryResult.Started
            } else {
                val existing = store.load(session.ownerId, preferenceReadResources(athleteId, session.ownerId, null))
                if (existing != null &&
                    session.verificationTrainingPlan(athleteId).trainingPlanId == null &&
                    session.selectedAthleteId.value == athleteId &&
                    session.selectionEpoch == epoch
                ) {
                    BrowserPlanHistoryResult.Existing
                } else {
                    BrowserPlanHistoryResult.Refused("The applied plan or browser history changed. Reload before continuing.")
                }
            }
        }
    }

    private suspend fun runOperation(
        athleteId: String,
        block: suspend () -> Unit,
    ) {
        mutable.update {
            if (it.athleteId ==
                athleteId
            ) {
                it.copy(busy = true, error = null)
            } else {
                PlanHistoryGateState(athleteId, busy = true)
            }
        }
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: BrowserPendingWriteException) {
            mutable.update {
                PlanHistoryGateState(
                    athleteId,
                    error = "A plan write is pending. Check the unfinished writes before creating a plan.",
                    pendingWrite = true,
                )
            }
        } catch (e: IntervalsApiException) {
            mutable.update { PlanHistoryGateState(athleteId, error = loadError(e)) }
        } catch (e: Exception) {
            println("Generator setup failed: ${e::class.simpleName}")
            mutable.update {
                PlanHistoryGateState(athleteId, error = "Could not check browser plan history. Try again.")
            }
        } finally {
            mutable.update { it.copy(busy = false) }
        }
    }
}
