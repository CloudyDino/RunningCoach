package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PostRaceChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Post-race recovery plans (SPEC AC 110, 122–128), measured from their steps. */
class PostRacePlanTest {
    @Test
    fun `recovery lasts 7, 14 or 35 days by distance, with rest days only after a half or a marathon (AC 122-124)`() {
        val race = LocalDate.of(2027, 3, 7)
        for ((distance, days) in PostRaceChecks.RECOVERY_DAYS) {
            assertEquals(days, PostRace.recoveryDays(distance), "$distance")
            assertEquals(race.plusDays(days.toLong()), PostRace.lastRecoveryDay(race, distance), "$distance")
            (1..days).forEach { assertEquals(PostRaceChecks.share(distance, it), PostRace.share(distance, it), "$distance day $it") }
            assertNull(PostRace.share(distance, days + 1), "$distance past the end")
        }
        assertEquals(
            listOf(0, 0, 0, 0, 5, 2),
            listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M).map(PostRace::restDays),
        )
        assertEquals(PostRaceChecks.MARATHON_RUNS, (1..5).map { PostRace.maxRuns(MARATHON_M, it) })
        assertNull(PostRace.maxRuns(HALF_MARATHON_M, 1))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `every distance's recovery keeps AC 122-128 at 7 and 3 runs a week, with no check finding or FAIL`(method: TrainingMethod) {
        for (distance in PostRaceChecks.RECOVERY_DAYS.keys) {
            for (runs in listOf(7, 3)) {
                val plan = generate(PlanFixtures.postRaceRequest(method, distance, runsPerWeek = runs))
                try {
                    PostRaceChecks.assertRecoveryPlan(plan)
                    PlanFixtures.assertIntentHolds(plan)
                } catch (e: AssertionError) {
                    throw AssertionError("$distance m, $runs runs: ${e.message}", e)
                }
            }
        }
    }

    @Test
    fun `a 5K's recovery runs a half then three quarters of V_race over 5 runs, with its strides in the last week (AC 124, 126)`() {
        // Race Sunday 7 Mar, 40 mi a week over 5 runs: days 1-4 (Mon-Thu) at 4.0 mi a run, days 5-7 (Fri-Sun) at 6.0 mi.
        val method = DanielsMethod()
        val request = PlanFixtures.postRaceRequest(method, FIVE_K_M)
        val plan = generate(request.copy(postRace = request.postRace?.copy(vRace = 40 * METERS_PER_MILE)))
        val miles = plan.workouts.map { it.date.dayOfWeek to PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) / METERS_PER_MILE }
        val runDays = schedule(plan.spec).runDays

        assertEquals(runDays, miles.map { it.first })
        miles.forEach { (day, volume) ->
            val expected = if (day <= DayOfWeek.THURSDAY) 4.0 else 6.0
            // Strides ride inside their run, so it lands up to a tenth of a mile short.
            assertEquals(expected, volume, if (day == miles.last().first) 0.1 else 1e-9, "$day")
        }
        assertEquals(1, plan.workouts.count { PlanFixtures.leaves(it).any { leaf -> leaf.hasLabel(StepLabels.STRIDES) } })
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a marathon's recovery weeks hold 3, 3, 4, 4 and 5 runs, never more than the runs per week (AC 125)`(method: TrainingMethod) {
        val counts = { runs: Int ->
            val plan = generate(PlanFixtures.postRaceRequest(method, MARATHON_M, runsPerWeek = runs))
            val race = checkNotNull(plan.spec.postRace).raceDate
            (1..5).map { r -> plan.workouts.count { Math.ceilDiv(ChronoUnit.DAYS.between(race, it.date).toInt(), 7) == r } }
        }

        assertEquals(listOf(3, 3, 4, 4, 5), counts(7))
        // Three runs a week: week 1 loses a run day to the 2 rest days (Monday), the rest keep all 3.
        assertEquals(listOf(2, 3, 3, 3, 3), counts(3))
    }

    @Test
    fun `V_race blocks without a race-day volume until the user types one, which the plan then uses (AC 127)`() {
        val method = SinglesMethod()
        val request = PlanFixtures.postRaceRequest(method, TEN_K_M)
        val typed = 300.0 * SECONDS_PER_MINUTE
        val noVRace = request.copy(postRace = request.postRace?.copy(vRace = null), currentVolume = typed)

        assertEquals(
            PlanValidation.Blocked(PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE),
            PlanRequestValidator.validate(noVRace),
        )
        val typedSpec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(noVRace.copy(currentVolumeEdited = true))).spec
        assertEquals(typed, typedSpec.currentVolume)
        assertEquals(typed, typedSpec.postRace?.vRace)
        val vRaceSpec =
            assertIs<PlanValidation.Ok>(
                PlanRequestValidator.validate(request.copy(currentVolume = typed, currentVolumeEdited = true)),
            ).spec
        assertEquals(PlanFixtures.athleteVolume(method), vRaceSpec.currentVolume, "V_race wins over a typed volume")
        assertEquals(false, vRaceSpec.currentVolumeEdited)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("methods")
    fun `a start days after the race leaves the recovery days before it empty and ends on the last recovery day (AC 128)`(
        method: TrainingMethod,
    ) {
        val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).plusDays(3)
        val race = start.minusDays(5)
        val plan = generate(PlanFixtures.postRaceRequest(method, FIFTEEN_K_M, start = start, runsPerWeek = 7, raceDate = race))

        assertEquals(start, plan.workouts.first().date)
        assertEquals(race.plusDays(14), plan.workouts.last().date)
        PostRaceChecks.assertRecoveryPlan(plan)
    }

    @Test
    fun `a race day after the start, a start after the last recovery day and no race day are field errors (AC 110)`() {
        val method = DanielsMethod()
        val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY)
        val errors = { request: PlanRequest -> assertIs<PlanValidation.Invalid>(PlanRequestValidator.validate(request)).errors }

        assertEquals(
            listOf(ValidationError(PlanRequestValidator.FIELD_RACE_DAY, "The race day is after the start date.")),
            errors(PlanFixtures.postRaceRequest(method, FIVE_K_M, start = start, raceDate = start.plusDays(1))),
        )
        assertEquals(
            listOf(ValidationError(PlanRequestValidator.FIELD_START_DATE, "Recovery from this race is over")),
            errors(PlanFixtures.postRaceRequest(method, FIVE_K_M, start = start, raceDate = start.minusDays(8))),
        )
        assertEquals(
            listOf(ValidationError(PlanRequestValidator.FIELD_RACE_DAY, "Choose a race day.")),
            errors(PlanFixtures.postRaceRequest(method, FIVE_K_M).copy(postRace = null, currentVolumeEdited = true)),
        )
        // The last recovery day itself may start the plan, and the race day itself too.
        assertIs<PlanValidation.Ok>(
            PlanRequestValidator.validate(PlanFixtures.postRaceRequest(method, FIVE_K_M, raceDate = start.minusDays(7))),
        )
        assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(PlanFixtures.postRaceRequest(method, FIVE_K_M, raceDate = start)))
    }

    @Test
    fun `a Post-race plan needs no ceiling and ignores the down-week setting (AC 108, 126)`() {
        val method = DanielsMethod()
        val request = PlanFixtures.postRaceRequest(method, HALF_MARATHON_M).copy(volumeCeiling = null, downWeekEvery = 9)
        val spec = assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec

        assertNull(spec.downWeekEvery)
        assertNull(spec.raceDate)
        assertEquals(spec.currentVolume, spec.volumeCeiling)
    }

    @Test
    fun `a V_race too low for any run at the method minimum is a valid empty plan the verifier passes`() {
        val request = PlanFixtures.postRaceRequest(DanielsMethod(), MARATHON_M)
        val plan = generate(request.copy(postRace = request.postRace?.copy(vRace = 5 * METERS_PER_MILE)))
        val report = PlanVerifier.preWrite(plan, PlanFixtures.TODAY)

        assertEquals(emptyList(), plan.workouts)
        assertEquals(CheckStatus.PASS, report.checks.single { it.name == CheckNames.WORKOUT_COUNT }.status)
        assertEquals(CheckStatus.SKIPPED, report.checks.single { it.name == CheckNames.RACE_DATE }.status)
        assertTrue(report.passed)
    }

    private fun generate(request: PlanRequest): GeneratedPlan =
        PlanGenerator.generate(assertIs<PlanValidation.Ok>(PlanRequestValidator.validate(request)).spec)

    companion object {
        @JvmStatic
        fun methods(): List<TrainingMethod> = listOf(DanielsMethod(), SinglesMethod())
    }
}
