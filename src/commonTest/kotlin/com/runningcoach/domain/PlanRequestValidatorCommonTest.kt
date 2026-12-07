package com.runningcoach.domain

import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlanRequestValidatorCommonTest {
    private val today = LocalDate(2026, 3, 4)
    private val request =
        PlanRequest(
            name = "Synthetic plan",
            method = DanielsMethod(),
            anchor = AnchorCandidate(AnchorSource.MANUAL, today, 5000.0, 1500.0, null),
            goal = PlanGoalInput.Race(LocalDate(2026, 5, 23), 10_000.0),
            startDate = LocalDate(2026, 3, 9),
            runsPerWeek = 5,
            unavailableDays = emptySet(),
            longRunDay = DayOfWeek.SUNDAY,
            volumeCeiling = 60 * METERS_PER_MILE,
            today = today,
            basis = ProgressionBasis(currentVolume = 40 * METERS_PER_MILE),
        )

    @Test
    fun validRequestBuildsAndInvalidDatesKeepTheirDesktopCopy() {
        val result = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request))
        assertTrue(PlanGenerator.generate(result.spec).workouts.isNotEmpty())

        val invalid =
            assertIs<PlanValidation.Invalid>(
                PlanRequestValidator.validate(request.copy(startDate = LocalDate(2026, 3, 3), unavailableDays = setOf(DayOfWeek.SUNDAY))),
            )
        assertEquals(
            listOf(
                "The start date Tue 3 Mar 2026 is before today (Wed 4 Mar 2026).",
                "The long-run day, Sunday, is marked unavailable.",
            ),
            invalid.errors.map { it.message },
        )
    }
}
