package com.runningcoach.app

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
    fun invalidInitialAthleteListsAreRejected() {
        assertFailsWith<IllegalArgumentException> { AthleteSelection("owner", listOf("runner")) }
        assertFailsWith<IllegalArgumentException> { AthleteSelection("owner", listOf("owner", "owner")) }
    }
}
