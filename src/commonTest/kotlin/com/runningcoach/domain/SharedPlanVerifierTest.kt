package com.runningcoach.domain

import kotlinx.datetime.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedPlanVerifierTest {
    private val start = LocalDate(2027, 3, 1)
    private val movedDate = LocalDate(2027, 3, 3)
    private val workout = PlanWorkout(7, 10, 2, "Easy", null, null)
    private val event = CalendarEvent(20, CalendarEvent.WORKOUT, movedDate, "Easy", 10, 7)
    private val base =
        VerificationInput(
            folder = FolderSnapshot(10, "Plan", start),
            workouts = listOf(workout),
            expectedWorkoutCount = 1,
            method = null,
            appliedPlan = AppliedPlanRef(10, start),
            requestedStartDate = start,
            raceDate = null,
            futureEvents = listOf(event),
            today = start,
            scope = VerificationScope.AfterMove(0, start..movedDate),
        )
    private val move =
        MoveVerificationInput(
            base = base,
            expectedSlots = listOf(MoveExpectedSlot(7, 2, "Easy", null)),
            expectedEvents = listOf(MoveExpectedEvent(20, 7, 10, 7, movedDate, "Easy", null)),
            applied = true,
            movedWorkoutIds = setOf(7),
            movedEvents = emptyMap(),
        )

    private fun MoveVerificationInput.check(name: String): CheckResult = PlanVerifier.verifyMove(this).checks.single { it.name == name }

    @Test
    fun `moved event must retain identity date and link`() {
        assertEquals(CheckStatus.PASS, move.check(CheckNames.MOVE_EVENT).status)
        assertEquals(CheckStatus.PASS, move.check(CheckNames.EVENT_LINK).status)
        val wrongDate = move.copy(base = base.copy(futureEvents = listOf(event.copy(date = start))))
        assertEquals(CheckStatus.FAIL, wrongDate.check(CheckNames.MOVE_EVENT).status)
        val missing = move.copy(base = base.copy(futureEvents = listOf(event.copy(id = 21))))
        assertEquals(CheckStatus.FAIL, missing.check(CheckNames.MOVE_EVENT).status)
        val dropped = move.copy(base = base.copy(futureEvents = listOf(event.copy(planFolderId = null, planWorkoutId = null))))
        assertEquals(CheckStatus.INFO, dropped.check(CheckNames.EVENT_LINK).status)
        assertEquals(CheckStatus.PASS, dropped.check(CheckNames.CALENDAR).status)
        val relinked = move.copy(base = base.copy(futureEvents = listOf(event.copy(planWorkoutId = 8))))
        assertEquals(CheckStatus.FAIL, relinked.check(CheckNames.EVENT_LINK).status)
    }

    @Test
    fun `duplicate and calendar problems fail unless identical problems predate the move`() {
        val duplicate = event.copy(id = 21)
        val broken = move.copy(base = base.copy(futureEvents = listOf(event, duplicate)))
        assertEquals(CheckStatus.FAIL, broken.check(CheckNames.DUPLICATE_EVENT).status)
        assertEquals(CheckStatus.FAIL, broken.check(CheckNames.CALENDAR).status)
        val baseline = broken.copy(beforeWorkouts = listOf(workout), beforeEvents = listOf(event, duplicate))
        for (name in listOf(CheckNames.DUPLICATE_EVENT, CheckNames.CALENDAR)) {
            val check = baseline.check(name)
            assertEquals(CheckStatus.INFO, check.status)
            assertTrue(check.detail.startsWith(PlanVerifier.PRE_EXISTING))
        }
        val changed = baseline.copy(base = base.copy(futureEvents = listOf(event, duplicate.copy(name = "Different"))))
        assertEquals(CheckStatus.FAIL, changed.check(CheckNames.CALENDAR).status)
    }

    @Test
    fun `mismatched race date and missing calendar event fail`() {
        val race =
            PlanWorkout(
                7,
                10,
                2,
                "Race",
                null,
                WorkoutDoc(listOf(LeafStep(StepLabels.RACE, null, 10_000.0, DistanceUnit.KM, null, StepIntensity.INTERVAL))),
            )
        val input =
            base.copy(
                workouts = listOf(race),
                method = DanielsMethod(),
                raceDate = LocalDate(2027, 3, 4),
                futureEvents = emptyList(),
                scope = VerificationScope.AfterCreate,
            )
        val checks = PlanVerifier.verify(input).checks.associateBy { it.name }
        assertEquals(CheckStatus.FAIL, checks.getValue(CheckNames.RACE_DATE).status)
        assertEquals(CheckStatus.FAIL, checks.getValue(CheckNames.CALENDAR).status)
    }
}
