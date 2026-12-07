package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.VolumeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanRecordAnalysisTest {
    private val plan =
        PlanRecord(folderId = 1, ownerId = "owner", athleteId = "athlete", method = "unknown")

    @Test
    fun `revision requires a matching owner and athlete and an applied plan`() {
        assertEquals(Revisable.NOT_BUILT_HERE, revisable(null, true, "athlete", "owner"))
        assertEquals(Revisable.NOT_APPLIED, revisable(plan, false, "athlete", "owner"))
        assertEquals(Revisable.OTHER_ATHLETE, revisable(plan, true, "other", "owner"))
        assertEquals(Revisable.OTHER_ATHLETE, revisable(plan, true, "athlete", "other"))
        assertEquals(Revisable.YES, revisable(plan, true, "athlete", "owner"))
    }

    @Test
    fun `legacy records preserve units and realignment eligibility`() {
        assertEquals(DistanceUnit.MI, plan.planUnit)
        assertEquals(true, plan.walksCountedIn)
        assertNull(plan.realignInput)
        assertNull(plan.copy(origin = PlanOrigin.EXTERNAL).realignInput)
        assertNull(plan.copy(runDays = listOf("MONDAY"), longRunDay = "MONDAY").realignInput)
        assertEquals(1, runsPerWeek(plan.copy(runsPerWeek = 0), null))
    }

    @Test
    fun `built ceiling takes precedence only for generated plans`() {
        val settings = AthleteSettings(volumeCeilingMeters = 20000.0)
        assertEquals(30000.0, planCeiling(settings, VolumeUnit.DISTANCE_M, null, false, plan.copy(peakCeiling = 30000.0), true))
        assertEquals(
            20000.0,
            planCeiling(settings, VolumeUnit.DISTANCE_M, null, false, plan.copy(peakCeiling = 30000.0, origin = PlanOrigin.EXTERNAL), true),
        )
    }
}
