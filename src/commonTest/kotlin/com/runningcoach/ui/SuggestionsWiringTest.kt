package com.runningcoach.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SuggestionsWiringTest {
    @Test
    fun realignUsesTheEpochOfTheDisplayedAnalysis() {
        assertEquals(7L, realignSelectionEpoch(stateEpoch = 7L, holderEpoch = 8L))
        assertEquals(8L, realignSelectionEpoch(stateEpoch = null, holderEpoch = 8L))
    }

    @Test
    fun recoveryBusyLocksAndUnlocksTheSession() {
        val busy = MutableStateFlow(false)
        val lock = LockState(listOf(suggestionsRecoveryLock(busy)))

        assertFalse(lock.isLocked())
        busy.value = true
        assertTrue(lock.isLocked())
        busy.value = false
        assertFalse(lock.isLocked())
    }

    @Test
    fun recoveryRefreshKeepsTheSuggestionsBodyReadyWhileShowingItsLoadingState() {
        val availability =
            suggestionsAvailability(
                gateReady = true,
                setupIsCurrent = true,
                holderLoading = false,
                gateBusy = false,
                recoveryBusy = true,
            )

        assertTrue(availability.contentReady)
        assertTrue(availability.loading)
    }

    @Test
    fun suggestionsSetupRefreshesHistoryAndRecoveryOnceBeforeReady() =
        runTest {
            val steps = mutableListOf<String>()
            val gate =
                object : PlanHistoryGate {
                    override val partialHistory = false
                    override val state = MutableStateFlow(PlanHistoryGateState(ready = true))

                    override suspend fun refresh(athleteId: String) {
                        steps += "gate:$athleteId"
                    }

                    override suspend fun confirm(
                        athleteId: String,
                        method: com.runningcoach.domain.MethodId?,
                    ) = Unit
                }
            val recovery =
                object : SuggestionsRecovery {
                    override val busy: StateFlow<Boolean> = MutableStateFlow(false)

                    override suspend fun refresh() {
                        steps += "recovery"
                    }
                }

            refreshSuggestionsSetup(
                gate,
                recovery,
                athleteId = "runner",
                selectionIsCurrent = { true },
                onReady = { steps += "ready" },
            )

            assertEquals(listOf("gate:runner", "recovery", "ready"), steps)
        }

    @Test
    fun recoveryMarksSuggestionsStaleOnlyAfterTheActionAndCurrentAthleteRefresh() =
        runTest {
            val actionFinished = CompletableDeferred<Unit>()
            val steps = mutableListOf<String>()
            var selectionIsCurrent = true
            val action =
                backgroundScope.launch {
                    afterSuggestionsRecoveryAction(
                        action = {
                            steps += "action"
                            actionFinished.await()
                            steps += "action-finished"
                        },
                        selectionIsCurrent = { selectionIsCurrent },
                        refresh = { steps += "refresh" },
                        markStale = { steps += "stale" },
                    )
                }
            runCurrent()

            assertEquals(listOf("action"), steps)
            actionFinished.complete(Unit)
            action.join()
            assertEquals(listOf("action", "action-finished", "refresh", "stale"), steps)

            steps.clear()
            selectionIsCurrent = false
            afterSuggestionsRecoveryAction(
                action = { steps += "action" },
                selectionIsCurrent = { selectionIsCurrent },
                refresh = { steps += "refresh" },
                markStale = { steps += "stale" },
                markStaleWhenSelectionMoved = true,
            )
            assertEquals(listOf("action", "stale"), steps)
        }
}
