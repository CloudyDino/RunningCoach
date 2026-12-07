package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PendingPlanWriteTest {
    private val write =
        PendingPlanWrite(
            id = "w",
            athleteId = "i1",
            ownerId = "i0",
            folderName = "Plan",
            folderStart = LocalDate(2027, 1, 4),
            startDate = LocalDate(2027, 1, 4),
            apply = true,
            method = MethodId.DANIELS,
            workouts = emptyList(),
            record = PlanRecord(1, "i0", "i1", MethodId.DANIELS.name),
        )

    @Test
    fun keptWorkoutsAddUpOverEveryRun() {
        assertNull(write.removalNotice)
        // One run kept one passed workout, a later one another: both are counted.
        assertEquals(PlanWriter.keptReplaced(2), write.copy(keptPassed = listOf(1, 2)).removalNotice)
    }

    @Test
    fun anUnknownTimeZoneNamesOnlyTheWorkoutsLeftOnceSomeWereRemoved() {
        assertEquals(PlanWriter.TIMEZONE_UNKNOWN, write.copy(keptNoZone = listOf(1, 2)).removalNotice)
        assertEquals(PlanWriter.keptNoTimeZone(1), write.copy(removed = listOf(1), keptNoZone = listOf(2)).removalNotice)
        assertEquals(
            "${PlanWriter.keptReplaced(1)} ${PlanWriter.keptNoTimeZone(1)}",
            write.copy(keptPassed = listOf(1), keptNoZone = listOf(2)).removalNotice,
        )
    }
}
