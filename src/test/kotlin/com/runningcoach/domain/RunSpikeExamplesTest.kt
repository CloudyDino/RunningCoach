package com.runningcoach.domain

import com.runningcoach.app.DtoMapping
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.withBasis
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.minus
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Worked examples of the single-run spike guard (DOMAIN "Single-run spike guard"): each plan as the generator builds it
 * with the guard and as it built it before ([RunSpikeGuard.generating] off), week by week.
 */
class RunSpikeExamplesTest {
    private val mile = METERS_PER_MILE

    /** [case]'s plan with the guard and without it, as the plan builder builds them, a blank ceiling at its default. */
    private fun plans(case: PlanGrid.Case): Pair<GeneratedPlan, GeneratedPlan> {
        val with = (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan
        RunSpikeGuard.generating = false
        try {
            return with to (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan
        } finally {
            RunSpikeGuard.generating = true
        }
    }

    /** Each week's volume and longest run, in miles. */
    private fun weeks(plan: GeneratedPlan): List<String> =
        plan.weeks.map { week ->
            val runs = plan.workouts.filter { it.weekIndex == week.index && it.kind != WorkoutKind.RACE }
            "%.1f/%.1f".format(week.volume / mile, (runs.maxOfOrNull { it.volume } ?: 0.0) / mile)
        }

    private fun case(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        longestMiles: Double,
    ) = PlanGrid.Case(
        DanielsMethod(),
        distanceM,
        runs,
        weeks,
        miles,
        PlanGrid.Ceiling.BLANK,
        33.8,
        DistanceUnit.MI,
        downWeeks = false,
        pastPeak = false,
        longestMiles = longestMiles,
    )

    @Test
    fun `a 9 mi a week beginner whose longest run of the past 30 days is 2 mi starts at 2_6 mi runs and builds by 1_3 times`() {
        val (with, without) = plans(case(FIVE_K_M, 3, 12, 9.0, 2.0))
        println("2 mi beginner, weekly volume/longest run in mi:\n  before ${weeks(without)}\n  after  ${weeks(with)}")

        PlanFixtures.assertIntentHolds(with)
        val week1 = with.workouts.filter { it.weekIndex == 0 }
        week1.forEach { assertTrue(it.volume <= 2.6 * mile + 1e-6, "$it") }
        assertTrue(without.workouts.filter { it.weekIndex == 0 }.any { it.volume > 2.6 * mile }, "without the guard week 1 spikes")
        // Each week's longest run is at most 1.3 times the one before it, as the guard reads the last 30 days.
        val longest = with.weeks.dropLast(1).map { w -> with.workouts.filter { it.weekIndex == w.index }.maxOf { it.volume } }
        longest.zipWithNext().forEach { (a, b) -> assertTrue(b <= 1.3 * a + 1e-6, "$longest") }
    }

    @Test
    fun `the user's 19-week Daniels half from 5_8 mi a week and a 7_1 mi longest run`() {
        // 4 runs a week, VDOT 33.8, the ceiling blank.
        val (with, without) = plans(case(HALF_MARATHON_M, 4, 19, 5.8, 7.1))
        println("user's half, weekly volume/longest run in mi:\n  before ${weeks(without)}\n  after  ${weeks(with)}")

        // The 7.1 mi run covers the first four weeks, and the plan's runs build no faster than 1.3 times its own: the guard
        // changes nothing.
        PlanFixtures.assertIntentHolds(with)
        assertEquals(without.workouts, with.workouts)
    }

    @Test
    fun `a long run about to leave the 30-day window blocks no plan its week's own runs keep within the guard`() {
        // Singles, 5 h a week over 4 runs, after a 40 min run and three of 15 min. Read from the runs before the plan
        // alone, a day of week 1 whose window has lost the 40 min run allows 19.5 min, under the 20 min shortest run; but
        // by then the week's own earlier runs are in that window, so the plan builds wherever the 40 min run falls.
        for (daysBefore in listOf(23L, 25L, 30L)) {
            val start = PlanFixtures.START.toKotlinLocalDate()
            val history =
                listOf(daysBefore, 20L, 13L, 6L).mapIndexed { i, days ->
                    RunVolume(start.minus(days.toInt(), DateTimeUnit.DAY), (if (i == 0) 40 else 15) * 60.0)
                }
            val request =
                PlanFixtures
                    .request(SinglesMethod(), runsPerWeek = 4, currentVolume = 5 * 3600.0)
                    .withBasis { copy(recentRuns = history) }

            val validation = PlanRequestValidator.validate(request)

            assertIs<PlanValidation.Ok>(validation, "40 min run $daysBefore days before: $validation")
            PlanFixtures.assertIntentHolds(PlanFixtures.generate(request))
        }
    }

    @Test
    fun `hill sprints that shorten the run a long run is guarded by leave the week without them, so a 4-run Base plan fits`() {
        // Daniels Base, 20 weeks, 4 runs a week, regaining 9.3 mi from 8 mi. A full week's long run is held to 1.3 times
        // its own Monday run; the hill sprints that Monday would carry count their walk backs as no distance, so the
        // Monday run falls short of the units it was built at and the long run passes the guard. Before, that left every
        // ceiling above 15 mi without a fitting plan, though the 3- and 5-run plans built.
        val start = PlanFixtures.START.toKotlinLocalDate()
        val history =
            (1..4).flatMap { week ->
                val saturday = start.minus(7 * week - 5, DateTimeUnit.DAY)
                listOf(5, 3, 0).map { daysBefore ->
                    RunVolume(saturday.minus(daysBefore, DateTimeUnit.DAY), (if (daysBefore == 0) 4.0 else 2.0) * mile)
                }
            }
        val anchor = AnchorCandidate(AnchorSource.MANUAL, PlanFixtures.FIVE_K_ANCHOR.date, FIVE_K_M, 1980.0, null)

        for (runs in 3..5) {
            val request =
                PlanFixtures
                    .request(
                        DanielsMethod(),
                        runsPerWeek = runs,
                        longRunDay = java.time.DayOfWeek.SATURDAY,
                        ceiling = null,
                        anchor = anchor,
                        currentVolume = 8.0 * mile,
                        recentLongestRun = 4.0 * mile,
                        planType = PlanType.BASE,
                        baseWeeks = 20,
                    ).withBasis { copy(establishedVolume = 9.3 * mile, recentRuns = history) }
            val ceiling = PlanRequestValidator.defaultCeiling(request)

            val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = ceiling))

            assertIs<PlanValidation.Ok>(validation, "$runs runs a week at ${ceiling?.div(mile)} mi: $validation")
            PlanFixtures.assertIntentHolds(PlanGenerator.generate(validation.spec))
        }
    }

    @Test
    fun `a plan whose time away ends shortly before its peak passes its own Checks card, the weeks the guard held left out`() {
        // Weeks away cut the runs the guard reads, so it holds the weeks after them below their build, the peak's run-up
        // among them: those weeks are stored in the plan's intent, and rule 5 leaves them out of the peak's shape as the
        // generator did.
        for ((case, awayWeeks) in listOf(Triple(MARATHON_M, 12, 4) to 3, Triple(TEN_K_M, 16, 6) to 2)) {
            val (distanceM, weeks, runs) = case
            val volume = 15 * mile
            val request =
                PlanFixtures.request(
                    DanielsMethod(),
                    weeks = weeks,
                    runsPerWeek = runs,
                    raceDistanceM = distanceM,
                    currentVolume = volume,
                    ceiling =
                        volume * 1.5,
                )
            val spec = (PlanRequestValidator.validate(request) as PlanValidation.Ok).spec
            val peakMonday = spec.folderStart.toJavaLocalDate().plusWeeks(spec.peakWeekIndex.toLong())
            val last = peakMonday.minusDays(15)
            val away = PlanFixtures.away(last.minusDays(7L * awayWeeks - 1)..last)

            val plan = PlanFixtures.generate(request.copy(availability = away))

            assertTrue(plan.intent.guardHeldWeeks.isNotEmpty(), "$case: the guard holds a week after the time away")
            PlanFixtures.assertIntentHolds(plan)
            // The written plan's record keeps them, so its analysis leaves them out too.
            val record = DtoMapping.planRecord(plan, 1, "owner", "athlete")
            assertEquals(plan.intent.guardHeldWeeks, DtoMapping.planIntent(record).guardHeldWeeks)
        }
    }
}
