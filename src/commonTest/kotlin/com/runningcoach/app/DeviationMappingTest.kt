package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.PlanRecord
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviationMappingTest {
    @Test
    fun `only complete valid acknowledgements survive and round trip`() {
        val accepted = AcceptedDeviationRecord(1, "2026-03-04", "rule", "2026-03-02", "reason", mapOf(2L to "2026-03-05"))
        val record =
            PlanRecord(
                folderId = 10,
                ownerId = "owner",
                athleteId = "athlete",
                method = "synthetic",
                acceptedDeviations =
                    listOf(
                        accepted,
                        accepted.copy(date = "bad"),
                        accepted.copy(weekMonday = "bad"),
                        accepted.copy(targets = mapOf(2L to "bad")),
                    ),
            )
        val mapped = DeviationMapping.acceptedDeviations(record).single()
        assertEquals(LocalDate(2026, 3, 5), mapped.targets[2L])
        assertEquals(accepted, DeviationMapping.acceptedDeviationRecord(mapped))
    }
}
