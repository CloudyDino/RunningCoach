package com.runningcoach.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WriteCoordinatorCommonTest {
    @Test
    fun writesAreExclusivePerAthleteAndCancellationReleasesTheSlot() =
        runTest {
            val coordinator = WriteCoordinator()
            val entered = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val first =
                async {
                    coordinator.runOrBusy("i1", false) {
                        entered.complete(Unit)
                        hold.await()
                        true
                    }
                }
            entered.await()
            assertEquals(setOf("i1"), coordinator.inFlight.value)
            assertFalse(coordinator.close())
            assertFalse(coordinator.runOrBusy("i1", false) { true })
            assertTrue(coordinator.runOrBusy("i2", false) { true })
            first.cancelAndJoin()
            assertTrue(coordinator.inFlight.value.isEmpty())
            assertEquals(2L, coordinator.finishedWrites.value)
            assertTrue(coordinator.close())
            assertFalse(coordinator.runOrBusy("i1", false) { true })
            coordinator.reopen()
            assertTrue(coordinator.runOrBusy("i1", false) { true })
        }
}
