package com.runningcoach.domain

import com.runningcoach.domain.Rule
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PostRaceChecks
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Post-race recovery plans (SPEC AC 110, 122–128), measured from their steps. */
class PostRacePlanTest {
    @Test
    fun `recovery lasts 7, 14 or 35 days by distance, with rest days only after a half or a marathon (AC 122-124)`() {
        val race = LocalDate.of(2027, 3, 7)
        for ((distance, days) in PostRaceChecks.RECOVERY_DAYS) {
            assertEquals(days, PostRace.recoveryDays(distance), "$distance")
            assertEquals(
                race.plusDays(days.toLong()),
                PostRace.lastRecoveryDay(race.toKotlinLocalDate(), distance).toJavaLocalDate(),
                "$distance",
            )
            (1..days).forEach { assertEquals(PostRaceChecks.share(distance, it), PostRace.share(distance, it), "$distance day $it") }
            assertNull(PostRace.share(distance, days + 1), "$distance past the end")
        }
        // Rest days are the days with no share: 5 after a half, 2 after a marathon, none after any other distance.
        assertEquals(
            listOf(0, 0, 0, 0, 5, 2),
            listOf(METERS_PER_MILE, FIVE_K_M, TEN_K_M, FIFTEEN_K_M, HALF_MARATHON_M, MARATHON_M).map { d ->
                (1..PostRace.recoveryDays(d)).takeWhile { PostRace.share(d, it) == null }.size
            },
        )
        assertEquals(PostRaceChecks.MARATHON_RUNS, (1..5).map { PostRace.maxRuns(MARATHON_M, it) })
        assertNull(PostRace.maxRuns(HALF_MARATHON_M, 1))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `every distance's recovery keeps AC 122-128 at 7 and 3 runs a week, with no check finding or FAIL`(method: TrainingMethod) {
        for (distance in PostRaceChecks.RECOVERY_DAYS.keys) {
            for (runs in listOf(7, 3)) {
                val plan = PlanFixtures.generate(PlanFixtures.postRaceRequest(method, distance, runsPerWeek = runs))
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
        // Race Sunday 7 Mar, 40 mi a week over 5 runs: days 1-4 at 4 mi; day 5's 6 mi share is capped by the 4 mi runs.
        val method = DanielsMethod()
        val request = PlanFixtures.postRaceRequest(method, FIVE_K_M)
        val plan =
            PlanFixtures.generate(request.copy(goal = assertIs<PlanGoalInput.PostRace>(request.goal).copy(vRace = 40 * METERS_PER_MILE)))
        val miles =
            plan.workouts.map {
                it.date.toJavaLocalDate().dayOfWeek to
                    PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) / METERS_PER_MILE
            }
        val runDays = desktopSchedule(plan.spec).runDays

        assertEquals(runDays, miles.map { it.first })
        miles.forEach { (day, volume) ->
            val expected =
                when (day) {
                    in DayOfWeek.MONDAY..DayOfWeek.THURSDAY -> 4.0
                    DayOfWeek.FRIDAY -> 5.2 // 1.3× the 4 mi runs earlier in the recovery week.
                    else -> 6.0
                }
            // Strides ride inside their run, so it lands up to a tenth of a mile short.
            assertEquals(expected, volume, if (day == DayOfWeek.FRIDAY || day == miles.last().first) 0.1 else 1e-9, "$day")
        }
        assertEquals(1, plan.workouts.count { PlanFixtures.leaves(it).any { leaf -> leaf.hasLabel(StepLabels.STRIDES) } })
    }

    @Test
    fun `a half's full-share band and a 15K's both bands are exactly share x V_race over 5 runs, tied runs included (AC 124)`() {
        // Race Sunday 7 Mar, 60 mi a week, 5 runs Mon, Tue, Wed, Fri, Sun: every recovery week is a calendar week.
        val method = DanielsMethod()
        val miles = { distance: Double ->
            PlanFixtures.generate(PlanFixtures.postRaceRequest(method, distance)).workouts.associate {
                ChronoUnit.DAYS.between(PlanFixtures.START.minusDays(1), it.date.toJavaLocalDate()).toInt() to
                    PlanFixtures.stepVolume(it, VolumeUnit.DISTANCE_M) / METERS_PER_MILE
            }
        }
        val half = miles(HALF_MARATHON_M)
        val fifteenK = miles(FIFTEEN_K_M)

        // Days 20-35 at 1.00 x 60 / 5; the last run carries strides inside its whole units.
        val full = half.filterKeys { it >= 20 }
        assertEquals(listOf(21, 22, 23, 24, 26, 28, 29, 30, 31, 33, 35), full.keys.sorted())
        full.forEach { (day, volume) -> assertEquals(12.0, volume, if (day == 35) 0.1 else 1e-9, "half day $day") }
        // Days 1-7 at 0.50 x 60 / 5 and days 8-14 at 0.75 x 60 / 5, the last with strides.
        assertEquals(listOf(1, 2, 3, 5, 7, 8, 9, 10, 12, 14), fifteenK.keys.sorted())
        fifteenK.forEach { (day, volume) ->
            assertEquals(if (day <= 7) 6.0 else 9.0, volume, if (day == 14) 0.1 else 1e-9, "15K day $day")
        }
    }

    @Test
    fun `three runs a week keep AC 124's runs exactly, the largest past the long-run share, with no rule 2 finding (AC 124, 126)`() {
        // Race Sunday 7 Mar, 40 mi a week over Tue, Thu and Sun: the 5K recovery shares are capped by the 3.1 mi race
        // and then each planned recovery run in the rolling 30-day window.
        val method = DanielsMethod()
        val plan = { distance: Double ->
            val request = PlanFixtures.postRaceRequest(method, distance, runsPerWeek = 3)
            PlanFixtures.generate(request.copy(goal = assertIs<PlanGoalInput.PostRace>(request.goal).copy(vRace = 40 * METERS_PER_MILE)))
        }
        val milesOn = { p: GeneratedPlan, day: Long ->
            PlanFixtures.stepVolume(
                p.workouts.single { it.date.toJavaLocalDate() == PlanFixtures.START.plusDays(day - 1) },
                VolumeUnit.DISTANCE_M,
            ) /
                METERS_PER_MILE
        }
        val half = plan(HALF_MARATHON_M)
        val fiveK = plan(FIVE_K_M)
        val marathon = plan(MARATHON_M)

        assertEquals(listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SUNDAY), desktopSchedule(half.spec).runDays)
        val expected = mapOf(9L to 6.6, 11L to 6.6, 14L to 10.0, 16L to 10.0, 18L to 10.0, 21L to 13.3)
        expected.forEach { (day, miles) -> assertEquals(miles, milesOn(half, day), 1e-9, "half day $day") }
        assertEquals(4.0, milesOn(fiveK, 2), 1e-9, "5K first run capped at 1.3× the race")
        assertEquals(5.2, milesOn(fiveK, 4), 1e-9, "5K next run capped at 1.3× the first run")
        assertEquals(6.7, milesOn(fiveK, 7), 0.1, "the strides run capped at 1.3× the previous run")
        assertEquals(10.0, milesOn(marathon, 21), 1e-9)
        for (p in listOf(half, fiveK, marathon)) {
            PostRaceChecks.assertRecoveryPlan(p)
            PlanFixtures.assertIntentHolds(p)
        }
        // The half's weeks 2 and 3 hold a run past 35% of their week: a Race plan's analysis would flag one of them.
        assertTrue(PlanFixtures.analyse(half, half.intent.copy(planType = PlanType.RACE)).any { it.ruleId == Rule.R2.id })
        assertTrue(PlanFixtures.analyse(half, half.intent).none { it.ruleId == Rule.R2.id })
    }

    @Test
    fun `away days that hold no recovery run take nothing from the runs around them (AC 29, 49, 123)`() {
        val method = DanielsMethod()
        val vRace = 40 * METERS_PER_MILE
        val assertUnchanged = { request: PlanRequest, away: ClosedRange<LocalDate>, expected: Map<LocalDate, Double> ->
            val (plan, off) = PlanFixtures.plans(request.copy(availability = PlanFixtures.away(away)))
            assertEquals(off.workouts.map { it.date to it.description }, plan.workouts.map { it.date to it.description }, "$away")
            expected.forEach { (date, miles) ->
                assertEquals(miles, plan.workouts.single { it.date.toJavaLocalDate() == date }.volume / METERS_PER_MILE, 1e-9, "$date")
            }
        }
        // A marathon on Sunday 7 Mar: Monday and Tuesday are its rest days, so week 1's Wed, Fri and Sun keep 6.6 mi.
        val marathon = PlanFixtures.postRaceRequest(method, MARATHON_M)
        val start = PlanFixtures.START
        assertUnchanged(
            marathon.copy(goal = assertIs<PlanGoalInput.PostRace>(marathon.goal).copy(vRace = vRace)),
            start..start.plusDays(1),
            listOf(2L, 4L, 6L).associate { start.plusDays(it) to 6.6 },
        )
        // A 10K on Wednesday 3 Mar from Thursday: away Thursday 11 to Sunday 14, after recovery ends on Wednesday 10.
        val tenK = PlanFixtures.postRaceRequest(method, TEN_K_M, start = PlanFixtures.TODAY.plusDays(1), raceDate = PlanFixtures.TODAY)
        assertUnchanged(
            tenK.copy(goal = assertIs<PlanGoalInput.PostRace>(tenK.goal).copy(vRace = vRace)),
            start.plusDays(3)..start.plusDays(6),
            listOf(0L, 1L).associate { start.plusDays(it) to 6.0 },
        )
    }

    @Test
    fun `a run limit on an exact multiple of the unit keeps every unit, so a half share of 40 mi over 7 runs is 2 point 8 mi (AC 124)`() {
        for (unit in VolumeUnit.entries) {
            val whole = ProgressionRule.roundingUnit(unit, DistanceUnit.MI)
            (1..1000).forEach { k -> assertEquals(k, VolumeMath.wholeUnits(k * whole, whole), "$unit $k units") }
        }
        val request = PlanFixtures.postRaceRequest(DanielsMethod(), HALF_MARATHON_M, runsPerWeek = 7)
        val plan =
            PlanFixtures.generate(request.copy(goal = assertIs<PlanGoalInput.PostRace>(request.goal).copy(vRace = 40 * METERS_PER_MILE)))
        val cap =
            GradedReturn.cap(0.5, 40 * METERS_PER_MILE, 7, VolumeUnit.DISTANCE_M, DistanceUnit.MI) *
                ProgressionRule.roundingUnit(VolumeUnit.DISTANCE_M, DistanceUnit.MI)

        assertEquals(2.8, cap / METERS_PER_MILE, 1e-9)
        // Days 6-12, Saturday 13 to Friday 19 Mar, at 0.50.
        (5L..11L).forEach {
            assertEquals(
                cap,
                plan.workouts
                    .single { w ->
                        w.date.toJavaLocalDate() == PlanFixtures.START.plusDays(it)
                    }.volume,
                1e-6,
            )
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a marathon's recovery weeks hold 3, 3, 4, 4 and 5 runs, never more than the runs per week (AC 125)`(method: TrainingMethod) {
        val counts = { runs: Int ->
            val plan = PlanFixtures.generate(PlanFixtures.postRaceRequest(method, MARATHON_M, runsPerWeek = runs))
            val race = assertIs<PlanGoal.PostRace>(plan.spec.goal).race.raceDate.toJavaLocalDate()
            (1..5).map { r ->
                plan.workouts.count { Math.ceilDiv(ChronoUnit.DAYS.between(race, it.date.toJavaLocalDate()).toInt(), 7) == r }
            }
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
        val noVRace =
            request
                .copy(goal = assertIs<PlanGoalInput.PostRace>(request.goal).copy(vRace = null))
                .withBasis { copy(currentVolume = typed) }

        assertEquals(
            PlanValidation.Blocked(PlanRequestValidator.NO_CURRENT_VOLUME_MESSAGE),
            PlanRequestValidator.validate(noVRace),
        )
        val typedSpec =
            assertIs<PlanValidation.Ok>(
                PlanRequestValidator.validate(noVRace.withBasis { copy(currentVolumeEdited = true) }),
            ).spec
        assertEquals(typed, typedSpec.currentVolume)
        val raceDate = assertNotNull(assertIs<PlanGoalInput.PostRace>(request.goal).race).raceDate
        assertEquals(PlanGoal.PostRace(RecoveryRace(raceDate, TEN_K_M)), typedSpec.goal)
        val vRaceSpec =
            assertIs<PlanValidation.Ok>(
                PlanRequestValidator.validate(request.withBasis { copy(currentVolume = typed, currentVolumeEdited = true) }),
            ).spec
        assertEquals(PlanFixtures.athleteVolume(method), vRaceSpec.currentVolume, "V_race wins over a typed volume")
        assertEquals(false, vRaceSpec.basis.currentVolumeEdited)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("com.runningcoach.testing.PlanFixtures#methods")
    fun `a start days after the race leaves the recovery days before it empty and ends on the last recovery day (AC 128)`(
        method: TrainingMethod,
    ) {
        val start = PlanRequestValidator.defaultStartDate(PlanFixtures.TODAY).plusDays(3)
        val race = start.minusDays(5)
        val plan = PlanFixtures.generate(PlanFixtures.postRaceRequest(method, FIFTEEN_K_M, start = start, runsPerWeek = 7, raceDate = race))

        assertEquals(
            start,
            plan.workouts
                .first()
                .date
                .toJavaLocalDate(),
        )
        assertEquals(
            race.plusDays(14),
            plan.workouts
                .last()
                .date
                .toJavaLocalDate(),
        )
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
            errors(
                PlanFixtures
                    .postRaceRequest(method, FIVE_K_M)
                    .copy(goal = PlanGoalInput.PostRace(race = null, vRace = null))
                    .withBasis { copy(currentVolumeEdited = true) },
            ),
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
        val plan =
            PlanFixtures.generate(request.copy(goal = assertIs<PlanGoalInput.PostRace>(request.goal).copy(vRace = 5 * METERS_PER_MILE)))
        val report = PlanVerifier.preWrite(plan, PlanFixtures.TODAY.toKotlinLocalDate())

        assertEquals(emptyList(), plan.workouts)
        assertEquals(CheckStatus.PASS, report.checks.single { it.name == CheckNames.WORKOUT_COUNT }.status)
        assertEquals(CheckStatus.SKIPPED, report.checks.single { it.name == CheckNames.RACE_DATE }.status)
        assertTrue(report.passed)
    }
}
