package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.PlanGrid
import com.runningcoach.testing.withBasis
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Race readiness judged on the generated plan ([RacePlanFit], [PlanReadiness]) and the 3-week hold a Daniels race plan
 * short of its needs takes ([PlanRequestValidator]).
 */
class RacePlanFitTest {
    private val mile = METERS_PER_MILE

    private fun case(
        distanceM: Double,
        runs: Int,
        weeks: Int,
        miles: Double,
        longestMiles: Double,
        vdot: Double,
        method: TrainingMethod = DanielsMethod(),
    ) = PlanGrid.Case(
        method,
        distanceM,
        runs,
        weeks,
        miles,
        PlanGrid.Ceiling.BLANK,
        vdot,
        DistanceUnit.MI,
        downWeeks = false,
        pastPeak = false,
        longestMiles = longestMiles,
    )

    // The user's Daniels half: 19 weeks from 5.8 mi a week and a 7.1 mi longest run, VDOT 33.8, the ceiling blank.
    private fun usersHalf(runs: Int) = case(HALF_MARATHON_M, runs, 19, 5.8, 7.1, 33.8)

    private fun plan(case: PlanGrid.Case): GeneratedPlan = (PlanGrid.outcome(case) as PlanGrid.Outcome.Plan).plan

    private fun value(
        signal: ReadinessSignal,
        v: Double,
    ): String =
        when (signal) {
            ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN -> "${formatDecimal(v / mile)} mi"
            else -> formatDecimal(v)
        }

    private fun threshold(
        signal: ReadinessSignal,
        v: Double,
    ): String = value(signal, v)

    private fun raceName(distanceM: Double): String =
        when (distanceM) {
            HALF_MARATHON_M -> "half marathon"
            MARATHON_M -> "marathon"
            TEN_K_M -> "10K"
            FIVE_K_M -> "5K"
            else -> "mile"
        }

    /** [case]'s note lines with its plan judged, from recent running that alone puts the athlete in a good spot. */
    private fun lines(case: PlanGrid.Case): List<ReadinessLine> {
        val plan = plan(case)
        val readiness = assertNotNull(PlanReadiness.assess(PlanGrid.request(case), plan))
        return note(case, plan).lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(readiness))
    }

    private fun note(
        case: PlanGrid.Case,
        plan: GeneratedPlan,
    ): ReadinessNote {
        val signals =
            ReadinessSignals(case.miles * mile, checkNotNull(case.longestMiles) * mile, case.runs, null, RaceReadiness.HISTORY_WEEKS)
        return RaceReadiness.note(case.distanceM, signals, case.method.id, plan.spec.startDate, checkNotNull(plan.spec.raceDate), false)
    }

    @Test
    fun `the user's half falls short at 4 and 5 runs, and the note never says it is in a good spot`() {
        // Recent running alone reads a good spot: a beginner's plan takes 18 weeks and there are 19.
        val four = usersHalf(4)
        assertTrue(note(four, plan(four)).lines(::value, ::threshold, ::raceName).first().good)

        val fourLines = lines(four)
        assertTrue(fourLines.none { it.good }, "$fourLines")
        val line = fourLines.single().text
        assertTrue(line.startsWith("Not yet in a good spot to finish a half marathon with this plan."), line)
        assertTrue("a finishing plan peaks at 30 mi a week and reaches a 10 mi long run" in line, line)
        assertTrue("Consider a race on or after " in line && ", or a shorter race." in line, line)

        val fiveLines = lines(usersHalf(5))
        assertTrue(fiveLines.none { it.good }, "$fiveLines")
        val five = fiveLines.single().text
        assertTrue(five.startsWith("The long run is short of the half marathon target; expect walk breaks."), five)
        assertTrue(five.endsWith("With 6 runs a week, this plan would meet those needs."), five)
    }

    @Test
    fun `one more run is offered only when its plan meets the needs, at its own default ceiling, within 7 runs and the free days`() {
        val five = usersHalf(5)
        val request = PlanGrid.request(five)
        assertEquals(6, assertNotNull(PlanReadiness.assess(request, plan(five))).moreRuns)
        // The 5-run plan's own default typed in holds the 6-run plan to it, short of the needs.
        val typed = request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request))
        val atTyped = PlanGenerator.generate(PlanFixtures.spec(typed))
        assertNull(assertNotNull(PlanReadiness.assess(typed, atTyped)).moreRuns)
        // Two days unavailable leave no sixth run day.
        val busy = request.copy(unavailableDays = setOf(kotlinx.datetime.DayOfWeek.MONDAY, kotlinx.datetime.DayOfWeek.FRIDAY))
        val busyPlan = PlanGenerator.generate(PlanFixtures.spec(busy.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(busy))))
        assertNull(assertNotNull(PlanReadiness.assess(busy, busyPlan)).moreRuns)
        // No eighth run.
        val seven = case(MARATHON_M, 7, 12, 20.0, 6.0, 40.0)
        assertNull(assertNotNull(PlanReadiness.assess(PlanGrid.request(seven), plan(seven))).moreRuns)
    }

    @Test
    fun `a Daniels race plan short of its needs holds its levels 3 weeks at its own default ceiling, and only then`() {
        val four = usersHalf(4)
        val request = PlanGrid.request(four)
        val spec = plan(four).spec
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, spec.buildHoldWeeks)
        val held4 = PlanFixtures.spec(request.copy(volumeCeiling = PlanGenerator.LARGEST_CEILING)).copy(buildHoldWeeks = 4)
        assertTrue(spec.volumeCeiling > PlanGenerator.safeRampPeak(held4) + mile, "the blank ceiling's default is the 3-week plan's")
        assertEquals(listOf(3, 3, 3, 3, 3), levelRuns(checkNotNull(plan(four).intent.levels).weeks).take(5))

        // A plan that meets its needs, and every Singles plan, holds 4.
        assertEquals(4, plan(case(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)).spec.buildHoldWeeks)
        assertEquals(4, plan(case(HALF_MARATHON_M, 4, 19, 5.8, 7.1, 33.8, SinglesMethod())).spec.buildHoldWeeks)
        // A marathon whose long run only the 150-minute cap keeps short of 16 mi gains nothing from it.
        assertEquals(4, plan(case(MARATHON_M, 5, 18, 60.0, 18.0, 33.8)).spec.buildHoldWeeks)
    }

    @Test
    fun `a level above the past year's biggest week keeps its 4-week hold`() {
        assertEquals(
            listOf(10, 10, 10, 15, 15, 15, 20, 20, 20, 20, 25, 25, 25, 25).map { it * mile },
            ProgressionRule.levels(10 * mile, null, 5, mile, 14, buildHoldWeeks = 3, fullHoldAbove = 16 * mile),
        )
        // An 18 mi past-year peak: the user's levels to 17.8 mi hold 3 weeks, the first above it 4.
        val request = PlanGrid.request(usersHalf(4)).withBasis { copy(peakWeek = 18 * mile) }
        val plan = PlanGenerator.generate(PlanFixtures.spec(request.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(request))))
        assertEquals(ProgressionRule.SHORT_BUILD_HOLD_WEEKS, plan.spec.buildHoldWeeks)
        val runs = levelRuns(checkNotNull(plan.intent.levels).weeks)
        assertEquals(listOf(3, 3, 3, 3, 4), runs.take(5))
        assertNull(NewTerritory.shortHoldWeek(plan))
        PlanFixtures.assertIntentHolds(plan)
    }

    @Test
    fun `a 5K or mile plan short of its needs never suggests a shorter race`() {
        for (distance in listOf(FIVE_K_M, PlanGrid.MILE_M)) {
            val short = case(distance, 3, 6, 3.0, 1.5, 33.8)
            val line = lines(short).single()
            assertFalse(line.good)
            assertFalse("shorter" in line.text, line.text)
            assertTrue("Consider a race on or after" in line.text || "Consider a later race." in line.text, line.text)
        }
    }

    @Test
    fun `a marathon plan under a 16 mi long run never reads a good spot, adds weekly mileage and, past 150 minutes, walk breaks`() {
        val slow = lines(case(MARATHON_M, 5, 18, 45.0, 13.5, 45.0)).single()
        assertFalse(slow.good)
        assertTrue(slow.text.startsWith("You may not be ready to finish a marathon comfortably with this plan."), slow.text)
        assertTrue("Consider more weekly mileage (more runs a week)" in slow.text, slow.text)
        assertTrue(slow.text.endsWith("so plan walk breaks in the race."), slow.text)
        // A faster runner's 150 minutes reaches past 16 mi: no walk breaks, even when the plan falls short.
        val fast = case(MARATHON_M, 4, 12, 30.0, 9.0, 65.0)
        val fit = assertNotNull(RacePlanFit.fit(plan(fast)))
        assertFalse(fit.meets)
        assertTrue(checkNotNull(fit.upperMaxRun) > 16 * mile)
        assertFalse("walk breaks" in lines(fast).single().text)
    }

    @Test
    fun `a typed ceiling under the safe-ramp peak that holds the plan back is named, a blank one never`() {
        val half = case(HALF_MARATHON_M, 5, 12, 15.0, 5.0, 45.0)
        val blank = assertNotNull(PlanReadiness.assess(PlanGrid.request(half), plan(half)))
        assertNull(blank.limitingCeiling)
        val typed = PlanGrid.request(half).copy(volumeCeiling = 18 * mile)
        val readiness = assertNotNull(PlanReadiness.assess(typed, PlanGenerator.generate(PlanFixtures.spec(typed))))
        assertEquals(18 * mile, readiness.limitingCeiling)
        val note = note(half, plan(half)).lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(readiness))
        assertTrue("Your weekly ceiling of 18 mi holds this plan back" in note.single().text, note.single().text)
    }

    @Test
    fun `a pending preview checks instead of reading a good spot, and a plan meeting the needs leaves the note as it was`() {
        val ten = case(TEN_K_M, 5, 16, 20.0, 6.0, 45.0)
        val note = note(ten, plan(ten))
        val unjudged = note.lines(::value, ::threshold, ::raceName)
        assertTrue(unjudged.first().good)

        val pending = note.lines(::value, ::threshold, ::raceName, PlanReadinessState.Pending)
        assertEquals(CHECKING_LINE, pending.first().text)
        assertTrue(pending.none { it.good }, "$pending")

        val met = assertNotNull(PlanReadiness.assess(PlanGrid.request(ten), plan(ten)))
        assertTrue(met.fit.meets)
        assertEquals(unjudged, note.lines(::value, ::threshold, ::raceName, PlanReadinessState.Assessed(met)))
    }

    @Test
    fun `a Singles plan's needs are their distances at the middle of its E band`() {
        val singles = case(HALF_MARATHON_M, 5, 16, 20.0, 6.0, 45.0, SinglesMethod())
        val plan = plan(singles)
        val fit = assertNotNull(RacePlanFit.fit(plan))
        assertEquals(VolumeUnit.TIME_SEC, fit.unit)
        assertEquals(10 * plan.bands.e.midSecPerMi, fit.neededLongRun, 1e-6)
        assertEquals(30 * plan.bands.e.midSecPerMi, fit.neededPeak, 1e-6)
    }

    /** How many weeks each level of [levels] runs, in order. */
    private fun levelRuns(levels: List<Double>): List<Int> =
        levels
            .fold(mutableListOf<Pair<Double, Int>>()) { runs, level ->
                if (runs.lastOrNull()?.first == level) runs[runs.size - 1] = level to runs.last().second + 1 else runs += level to 1
                runs
            }.map { it.second }
}
