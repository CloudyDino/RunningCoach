package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class PlanRecoveryTest {
    @Test
    fun eachNewOutcomeOfAnUnfinishedPlanWriteReloadsThePlanBuilderOnce() =
        runTest {
            val recovery = MutableStateFlow(PlanRecoveryState("a", result = CreateResult.Busy))
            var reloads = 0
            backgroundScope.launch { followPlanRecovery(recovery) { reloads++ } }
            runCurrent()
            // The outcome already shown when the page opened is no new one.
            assertEquals(0, reloads)

            recovery.value = PlanRecoveryState("a", result = CreateResult.Failure("preflight", "checked"))
            runCurrent()
            recovery.value = recovery.value.copy(busy = true)
            runCurrent()
            recovery.value = PlanRecoveryState("a")
            runCurrent()

            assertEquals(1, reloads)
        }
}
