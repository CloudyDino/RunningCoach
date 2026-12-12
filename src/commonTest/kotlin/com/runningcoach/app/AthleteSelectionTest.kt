package com.runningcoach.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AthleteSelectionTest {
    @Test
    fun selectionEpochDetectsAwayAndBackAndRemovalOfTheSelectedAthlete() {
        val selection = AthleteSelection("owner", listOf("owner", "runner", "other"))
        assertEquals(0L, selection.selectionEpoch)
        selection.select("runner")
        selection.select("owner")
        assertEquals(2L, selection.selectionEpoch)
        selection.select("owner")
        assertEquals(2L, selection.selectionEpoch)
        selection.select("runner")
        selection.setCoached(listOf("other", "other", "owner"))
        assertEquals(listOf("owner", "other"), selection.athletes.value)
        assertEquals("owner", selection.selectedAthleteId.value)
        assertEquals(4L, selection.selectionEpoch)
        assertFailsWith<IllegalArgumentException> { selection.select("runner") }
    }

    @Test
    fun selectionChangesRetainAQuickAwayAndBackTransition() =
        runTest {
            val selection = AthleteSelection("owner", listOf("owner", "runner"))
            val observed = mutableListOf<AthleteSelectionChange>()
            val collector =
                launch {
                    selection.selectionChanges
                        .drop(1)
                        .take(2)
                        .toList(observed)
                }
            runCurrent()

            selection.select("runner")
            selection.select("owner")
            runCurrent()

            assertEquals(listOf(AthleteSelectionChange("runner", 1), AthleteSelectionChange("owner", 2)), observed)
            collector.cancel()
        }

    @Test
    fun sustainedSelectionChangesKeepTheNewestEpochForASlowCollector() =
        runTest {
            val selection = AthleteSelection("owner", listOf("owner", "runner"))
            val release = CompletableDeferred<Unit>()
            val observed = mutableListOf<AthleteSelectionChange>()
            val collector =
                launch {
                    selection.selectionChanges
                        .drop(1)
                        .collect { change ->
                            if (observed.isEmpty()) release.await()
                            observed += change
                        }
                }
            runCurrent()

            repeat(24) { selection.select(if (it % 2 == 0) "runner" else "owner") }
            release.complete(Unit)
            runCurrent()

            assertEquals(24L, observed.last().epoch)
            assertEquals("owner", observed.last().athleteId)
            collector.cancel()
        }

    @Test
    fun invalidInitialAthleteListsAreRejected() {
        assertFailsWith<IllegalArgumentException> { AthleteSelection("owner", listOf("runner")) }
        assertFailsWith<IllegalArgumentException> { AthleteSelection("owner", listOf("owner", "owner")) }
    }
}
