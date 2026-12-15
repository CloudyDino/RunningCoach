package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanSpec
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleFixtures
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.S_BANDS
import com.runningcoach.domain.RuleFixtures.VDOT
import com.runningcoach.domain.RuleFixtures.afterLeaves
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.easyMin
import com.runningcoach.domain.RuleFixtures.iRep
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.rRep
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.singlesSession
import com.runningcoach.domain.RuleFixtures.subTRep
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.Zone
import com.runningcoach.domain.ZonePoint
import com.runningcoach.domain.formatPace
import com.runningcoach.domain.formatShortDate
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.testing.PlanFixtures
import com.runningcoach.testing.afterLeaves
import com.runningcoach.testing.weekCards
import com.runningcoach.testing.weekEdits
import com.runningcoach.testing.withBasis
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.time.DayOfWeek
import java.time.Duration
import kotlin.math.floor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanRulesTest {
    private fun analyse(
        input: AnalysisInput,
        ruleId: String,
    ): List<Suggestion> = RulesEngine.analyse(input).filter { it.ruleId == ruleId }

    private fun distance(s: Suggestion) = checkNotNull(afterLeaves(s).single().distanceM)

    private fun reps(s: Suggestion) = checkNotNull(s.after?.steps).filterIsInstance<RepeatBlock>().single().reps

    private val qualityRules = setOf(RuleIds.rule(3), RuleIds.rule(4), RuleIds.rule(6))

    /** Weeks of two easy 3 mi runs and one long run of [longs] miles; ids are 10 × week + 1..3, the long run is 3. */
    private fun longRunWeeks(vararg longs: Double): AnalysedPlan =
        plan(
            longs.flatMapIndexed { w, long ->
                listOf(
                    workout(10L * w + 1, 7 * w + 1, listOf(easyMi(3.0))),
                    workout(10L * w + 2, 7 * w + 3, listOf(easyMi(3.0))),
                    workout(10L * w + 3, 7 * w + 6, listOf(longMi(long))),
                )
            },
        )

    /** Four weeks with an exact [share] for the long run; enough flagged weeks to exceed the two exceptions. */
    private fun longRunWeeksAtShare(share: Double): AnalysedPlan {
        val total = 10.0
        val long = total * share
        val easy = (total - long) / 2.0
        return plan(
            (0..3).flatMap { w ->
                listOf(
                    workout(10L * w + 1, 7 * w + 1, listOf(easyMi(easy))),
                    workout(10L * w + 2, 7 * w + 3, listOf(easyMi(easy))),
                    workout(10L * w + 3, 7 * w + 6, listOf(longMi(long))),
                )
            },
        )
    }

    @Test
    fun `over the ceiling, future easy runs shrink proportionally to it, none below the minimum, others untouched (AC 45)`() {
        val race = LeafStep(StepLabels.RACE, null, 5000.0, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        // The 7 mi long run is within its share of the week once cut, so the easy runs alone take the cut.
        val daniels =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(6.0))),
                    workout(2, 1, session(2, tRep())),
                    workout(3, 2, listOf(easyMi(3.0))),
                    workout(5, 5, listOf(race), "Race 5K"),
                    workout(4, 6, listOf(longMi(7.0))),
                ),
            )
        val ceiling = daniels.weekVolume(0) - mi(1.5)
        val card = analyse(input(daniels).copy(volumeCeiling = ceiling), RuleIds.rule(1)).weekCards().single()

        assertEquals(listOf(1L, 3L), card.weekEdits.map { it.workoutId })
        assertEquals("Weekly volume above the ceiling", card.problem)
        val (six, three) = card.weekEdits.map { checkNotNull(it.afterLeaves().single().distanceM) }
        assertEquals(2.0, six / three, 1e-9)
        assertEquals(ceiling, daniels.weekVolume(0) - mi(9.0) + six + three, 1e-6)
        assertTrue(three >= WeekSpreads.easyFloor(DANIELS, DistanceUnit.MI))

        // Singles: the 25 min run stops at the 20 min minimum and the 60 min runs share the rest of the 35 min cut; the
        // 40 min long run is within its share of the week, so it is untouched.
        val singles =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMin(25))),
                    workout(2, 2, listOf(easyMin(60))),
                    workout(4, 4, listOf(easyMin(60))),
                    workout(3, 6, listOf(easyMin(40, StepLabels.LONG))),
                ),
                SINGLES,
            )
        val singlesCard = analyse(input(singles).copy(volumeCeiling = 150.0 * 60), RuleIds.rule(1)).weekCards().single()
        assertEquals(listOf(1L, 2L, 4L), singlesCard.weekEdits.map { it.workoutId })
        val minutes = singlesCard.weekEdits.map { it.afterLeaves().single().durationSec }
        assertEquals(listOf(SINGLES.easyRunMinimum.toInt(), 45 * 60, 45 * 60), minutes)
    }

    @Test
    fun `when the floors stop the cut short, rule 1's one week card names the excess left (AC 46)`() {
        // The 2 mi easy run is at the floor already; the 3 mi easy run and the 3 mi long run stop at it, 1 mi short.
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(2.0))), workout(2, 2, listOf(easyMi(3.0))), workout(3, 6, listOf(longMi(3.0)))))
        val rule1 = analyse(input(plan).copy(volumeCeiling = mi(5.0)), RuleIds.rule(1))

        val card = rule1.single()
        assertNull(card.targetWorkoutId)
        assertEquals(listOf(2L, 3L), card.weekEdits.map { it.workoutId })
        card.weekEdits.forEach { assertEquals(WeekSpreads.easyFloor(DANIELS, DistanceUnit.MI), it.volumeAfter, 1e-6) }
        assertTrue("That still leaves 1.0 mi over" in card.reason, card.reason)
        assertTrue("Its easy runs are at 2.0 mi or less" in card.reason, card.reason)
        assertEquals("Week of 1 Mar: 8.0 mi scheduled, 5.0 mi allowed", card.title)
    }

    @Test
    fun `rule 1 cuts only what runs can give, the rest from other runs, then the leftover, and advisories of equal weeks differ (AC 46)`() {
        // Run 1 can give only its 1 mi top-level step (repeat blocks keep their size), so run 2 takes the rest. The 5 mi
        // long run is within its share of the 14.5 mi limit, so it keeps its length.
        fun week(
            run1: List<StepNode>,
            run2Miles: Double,
            longMiles: Double,
        ) = plan(listOf(workout(1, 0, run1), workout(2, 2, listOf(easyMi(run2Miles))), workout(3, 6, listOf(longMi(longMiles)))))
        val blockedReps = RepeatBlock(2, listOf(easyMi(2.5)))
        val partly =
            analyse(input(week(listOf(easyMi(1.0), blockedReps), 6.0, 5.0)).copy(volumeCeiling = mi(14.5)), RuleIds.rule(1)).single()

        assertEquals(listOf(1L, 2L), partly.weekEdits.map { it.workoutId })
        // Its whole easy step goes, rather than staying as a 0 mi step.
        assertEquals(listOf<StepNode>(blockedReps), partly.weekEdits[0].after.steps)
        assertEquals(
            mi(4.5),
            checkNotNull(
                partly.weekEdits[1]
                    .afterLeaves()
                    .single()
                    .distanceM,
            ),
            1e-6,
        )

        // Fully blocked run 1, a 2 mi run 2 already at the floor and a 2.5 mi long run that stops at it: 1 mi of the
        // 1.5 mi excess is left, stated on the same card.
        val stuck = analyse(input(week(listOf(blockedReps), 2.0, 2.5)).copy(volumeCeiling = mi(8.0)), RuleIds.rule(1))
        assertEquals(listOf(3L), stuck.single().weekEdits.map { it.workoutId })
        assertTrue("That still leaves 1.0 mi over" in stuck.single().reason, stuck.single().reason)

        // Equal weeks with nothing to cut give one advisory each, told apart.
        val twoWeeks =
            plan(
                listOf(0, 7).flatMap { d ->
                    listOf(
                        workout(d + 1L, d, listOf(easyMi(2.0))),
                        workout(d + 2L, d + 2, listOf(easyMi(2.0))),
                        workout(d + 3L, d + 6, listOf(RepeatBlock(3, listOf(easyMi(1.0))))),
                    )
                },
            )
        val advisories = analyse(input(twoWeeks).copy(volumeCeiling = mi(5.0)), RuleIds.rule(1))
        assertEquals(2, advisories.size, "$advisories")
        assertTrue(advisories.all { it.action == null && it.weekEdits.isEmpty() && it.targetWorkoutId == null }, "$advisories")
        assertEquals(2, advisories.map { it.fingerprint }.toSet().size)
    }

    @Test
    fun `a week exactly at the ceiling, or no ceiling, gives no rule 1 suggestion (AC 47)`() {
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(5.0))), workout(2, 2, listOf(easyMi(5.0))), workout(3, 6, listOf(longMi(5.0)))))

        assertTrue(analyse(input(plan).copy(volumeCeiling = plan.weekVolume(0)), RuleIds.rule(1)).isEmpty())
        assertTrue(analyse(input(plan), RuleIds.rule(1)).isEmpty())
    }

    /** Week [w] (from [START]) of two easy runs of [easy] miles and a long run of [long] miles; ids 10 × w + 1..3. */
    private fun rampWeek(
        w: Int,
        easy: Double,
        long: Double,
    ) = listOf(
        workout(10L * w + 1, 7 * w + 1, listOf(easyMi(easy))),
        workout(10L * w + 2, 7 * w + 3, listOf(easyMi(easy))),
        workout(10L * w + 3, 7 * w + 6, listOf(longMi(long))),
    )

    /** A 3-run athlete at [current] miles a week (Daniels' per-session step is 1 mi) with a 6 mi longest recent run. */
    private fun rampInput(
        plan: AnalysedPlan,
        current: Double = 15.0,
        established: Double? = null,
    ) = input(plan).let { base ->
        base.copy(
            runsPerWeek = 3,
            athleteBasis =
                ProgressionBasis(
                    currentVolume = mi(current),
                    establishedVolume = established?.let(::mi),
                    recentLongestRun = mi(6.0),
                    recentRuns = base.athleteBasis.recentRuns,
                ),
        )
    }

    /** Week [week]'s volume once the changes of rule 1's week cards among [suggestions] are applied. */
    private fun cutVolume(
        plan: AnalysedPlan,
        week: Int,
        suggestions: List<Suggestion>,
    ): Double =
        plan.weekVolume(week) -
            suggestions.weekEdits().filter { e -> plan.workouts.single { it.workout.id == e.workoutId }.weekIndex == week }.sumOf { it.cut }

    /** Each run [suggestions]' week cards change, by id, with its volume after, in miles to a hundredth. */
    private fun milesAfter(suggestions: List<Suggestion>): Map<Long, Double> =
        suggestions.weekEdits().associate { it.workoutId to Math.round(it.volumeAfter / mi(1.0) * 100) / 100.0 }

    @Test
    fun `a rise the progression rule allows, at or under the ceiling, is no rule 1 violation (AC 76)`() {
        // 15 mi, then 18 mi: one mile per weekly run over 3 runs.
        val plan = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 6.0, 6.0))

        assertTrue(analyse(rampInput(plan), RuleIds.rule(1)).isEmpty())
        assertTrue(analyse(rampInput(plan).copy(volumeCeiling = mi(18.0)), RuleIds.rule(1)).isEmpty())
    }

    @Test
    fun `a rise past the progression rule is cut to the previous week plus the allowed rise, or the ceiling below it (AC 77)`() {
        // 15 mi, then 24 mi: 15 + 3 runs x 1 mi = 18 mi is the most allowed; the rounding tolerance only decides whether a
        // week is over, never where it is cut to.
        val plan = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 8.0, 8.0))

        // Its 8 mi runs are also past the 7 mi per-run limit; those advisories are left out here.
        val cuts = analyse(rampInput(plan).copy(volumeCeiling = mi(30.0)), RuleIds.rule(1))
        val card = cuts.weekCards().single()

        // The easy runs share the cut, and the long run gives enough with them to stay within 35% of the 18 mi week.
        assertEquals(mapOf(11L to 5.9, 12L to 5.8, 13L to 6.3), milesAfter(cuts))
        assertEquals(mi(15.0 + 3 * 1.0), cutVolume(plan, 1, cuts), 1e-6)
        assertTrue(
            "weekly level going in is 15.0 mi, and the progression rule allows one step up of 3.0 mi" in card.reason,
            card.reason,
        )

        val toCeiling = analyse(rampInput(plan).copy(volumeCeiling = mi(17.0)), RuleIds.rule(1))
        assertEquals(mi(17.0), cutVolume(plan, 1, toCeiling), 1e-6)
        assertEquals(mapOf(11L to 5.6, 12L to 5.5, 13L to 5.9), milesAfter(toCeiling))
        assertTrue("17.0 mi ceiling" in toCeiling.weekCards().single().reason, toCeiling.weekCards().single().reason)
    }

    @Test
    fun `a week within the allowed rise but over the ceiling is a rule 1 violation (AC 78)`() {
        val plan = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 6.0, 6.0))

        val cuts = analyse(rampInput(plan).copy(volumeCeiling = mi(17.0)), RuleIds.rule(1))

        assertEquals(1, cuts.weekCards().size, "$cuts")
        assertEquals(mi(17.0), cutVolume(plan, 1, cuts), 1e-6)
        assertEquals(mapOf(11L to 5.6, 12L to 5.5, 13L to 5.9), milesAfter(cuts))
    }

    @Test
    fun `the rise into full week 1 is measured from the lead-in as if it had every weekly run, and races never count`() {
        // A Thursday start: the lead-in has two 4 mi runs, 8 mi, which over 3 weekly runs is 12 mi; week 1 is 15 mi.
        val leadIn = listOf(workout(1, 4, listOf(easyMi(4.0))), workout(2, 6, listOf(longMi(4.0))))
        val plan = plan(leadIn + rampWeek(1, 5.0, 5.0)).copy(requestedStartDate = START.plusDays(3).toKotlinLocalDate())
        val race = LeafStep(StepLabels.RACE, null, mi(26.2), DistanceUnit.MI, D_BANDS.m, StepIntensity.INTERVAL)
        val raceWeek = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 3.0, 3.0).dropLast(1) + workout(13, 13, listOf(race), "Marathon"))

        assertEquals(1, plan.leadInWeeks)
        assertTrue(analyse(rampInput(plan, current = 12.0), RuleIds.rule(1)).isEmpty())
        // From 10 mi, the lead-in's 12 mi rate is a rise, so week 1 must hold it: cut to 12 mi.
        val afterLeadIn = analyse(rampInput(plan, current = 10.0), RuleIds.rule(1))
        assertEquals(mi(12.0), cutVolume(plan, 1, afterLeadIn), 1e-6)
        assertEquals(mapOf(11L to 3.9, 12L to 3.9, 13L to 4.2), milesAfter(afterLeadIn))
        val leadInCard = afterLeadIn.weekCards().single()
        assertTrue("weekly level going in is 12.0 mi, and the progression rule holds" in leadInCard.reason, leadInCard.reason)
        // Read as a full week, the same 8 mi is under the 10 mi level, so week 1 may rise one step from it: 13 mi. A week
        // walked from a basis rises from the larger of the week before and its level going in, so the 8 mi week, a dip
        // under the level, holds it to no less (build-rise cap, user review 2026-12-14).
        val fullWeek = plan.copy(requestedStartDate = null)
        val afterFullWeek = analyse(rampInput(fullWeek, current = 10.0), RuleIds.rule(1))
        assertEquals(mi(13.0), cutVolume(fullWeek, 1, afterFullWeek), 1e-6)
        assertEquals(mapOf(11L to 4.3, 12L to 4.2, 13L to 4.5), milesAfter(afterFullWeek))
        val fullWeekCard = afterFullWeek.weekCards().single()
        assertTrue(
            "weekly level going in is 10.0 mi, and the progression rule allows one step up of 3.0 mi" in fullWeekCard.reason,
            fullWeekCard.reason,
        )
        assertTrue(analyse(rampInput(raceWeek), RuleIds.rule(1)).isEmpty())
    }

    /** Weeks of [runs] equal easy runs each, totalling [miles] a week; ids are 10 × week + run. */
    private fun evenWeeks(
        runs: Int,
        vararg miles: Double,
    ): AnalysedPlan =
        plan(miles.flatMapIndexed { w, total -> (1..runs).map { r -> workout(10L * w + r, 7 * w + r - 1, listOf(easyMi(total / runs))) } })

    /** The week indexes [suggestions] cut, with each one's volume after its cuts. */
    private fun cutWeeks(
        plan: AnalysedPlan,
        suggestions: List<Suggestion>,
    ): Map<Int, Double> =
        suggestions
            .weekEdits()
            .map { e -> plan.workouts.single { it.workout.id == e.workoutId }.weekIndex }
            .distinct()
            .associateWith { week -> cutVolume(plan, week, suggestions) }

    @Test
    fun `an external plan rising a step every week is cut back to the held level, holds included (AC 77)`() {
        // 5 runs from 20 mi: one 5 mi step is allowed at once, then 25 mi is held 4 weeks.
        val plan = evenWeeks(5, 20.0, 25.0, 30.0, 35.0)
        val athlete = input(plan).copy(runsPerWeek = 5, athleteBasis = ProgressionBasis(currentVolume = mi(20.0)))

        val cuts = cutWeeks(plan, analyse(athlete, RuleIds.rule(1)))

        assertEquals(setOf(2, 3), cuts.keys)
        cuts.values.forEach { assertEquals(mi(25.0), it, 1e-6) }
        // A plan built from 20 mi holds it for 4 weeks, so a stored basis cuts every later week back to it.
        val built = cutWeeks(plan, analyse(athlete.copy(planBasis = ProgressionBasis(currentVolume = mi(20.0))), RuleIds.rule(1)))
        assertEquals(setOf(1, 2, 3), built.keys)
        built.values.forEach { assertEquals(mi(20.0), it, 1e-6) }
    }

    @Test
    fun `a week one mile under a regain tier may rise only to that tier, not past the next (AC 77)`() {
        // Established 40 mi: tiers at 13.3, 20, 30 and 40 mi. From 29 mi the next tier is 30 mi, not 40 mi.
        val plan = plan(rampWeek(0, 9.5, 10.0) + rampWeek(1, 13.0, 14.0))

        val cuts = analyse(rampInput(plan, current = 29.0, established = 40.0), RuleIds.rule(1))

        assertEquals(mi(30.0), cutVolume(plan, 1, cuts), 1e-6)
        assertEquals(mapOf(11L to 9.8, 12L to 9.7, 13L to 10.5), milesAfter(cuts))
        val card = cuts.weekCards().single()
        assertTrue("weekly level going in is 29.0 mi, and the progression rule allows one step up of 1.0 mi" in card.reason, card.reason)
    }

    @Test
    fun `a Daniels week passes up to the rounding tolerance over its allowed rise, and is cut just past it`() {
        val tolerance = ProgressionRule.roundingTolerance(DANIELS.volumeUnit)
        // 15 mi, then 18 mi plus the tolerance: the easy runs share it.
        val atTolerance = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 6.0 + tolerance / mi(2.0), 6.0))
        val past = plan(rampWeek(0, 5.0, 5.0) + rampWeek(1, 6.0 + (tolerance + mi(0.02)) / mi(2.0), 6.0))

        assertTrue(analyse(rampInput(atTolerance), RuleIds.rule(1)).weekCards().isEmpty())
        val cuts = analyse(rampInput(past), RuleIds.rule(1))
        assertEquals(mi(18.0), cutVolume(past, 1, cuts), 1e-6)
    }

    @Test
    fun `a Singles week past its allowed rise by more than the rounding tolerance, or by a step, is cut to the rise`() {
        // 3 runs of 40 min, then 3 equal easy runs: from 120 min, 3 runs may add one per-session step each.
        fun singlesWeeks(week1Minutes: Int) =
            plan(
                (1..3).map { workout(it.toLong(), it * 2 - 2, listOf(easyMin(40))) } +
                    (1..3).map { workout(10L + it, 7 + it * 2 - 2, listOf(easyMin(week1Minutes / 3))) },
                SINGLES,
            )
        val step = ProgressionRule.perSessionStep(SINGLES.volumeUnit, singlesWeeks(120).paces[Zone.E]?.fastSecPerMi)
        val stepMinutes = (step / 60).toInt()
        val tolerance = ProgressionRule.roundingTolerance(SINGLES.volumeUnit)
        // The step is a whole number of minutes larger than the tolerance, so a step past the rise is never inside it.
        assertTrue(step > tolerance, "$step")

        fun cutTo(week1Minutes: Int): Double? {
            val plan = singlesWeeks(week1Minutes)
            val athlete = input(plan).copy(runsPerWeek = 3, athleteBasis = ProgressionBasis(currentVolume = 120.0 * 60))
            val cuts = analyse(athlete, RuleIds.rule(1)).weekEdits()
            return cuts.takeIf { it.isNotEmpty() }?.let { c ->
                plan.weekVolume(1) - c.sumOf { e -> 60.0 * (week1Minutes / 3) - checkNotNull(e.afterLeaves().single().durationSec) }
            }
        }
        val allowed = 120 + 3 * stepMinutes

        assertNull(cutTo(allowed))
        assertEquals(allowed * 60.0, assertNotNull(cutTo(allowed + 3)), 1.0)
        assertEquals(allowed * 60.0, assertNotNull(cutTo(allowed + 3 * stepMinutes)), 1.0)
    }

    @Test
    fun `with no current volume, a run past the longest earlier plan run plus one step still gets an advisory`() {
        // Long runs of 10, 11 and 18 mi for an athlete with no recent runs: the first week sets the baseline.
        val plan = plan(rampWeek(0, 4.0, 10.0) + rampWeek(1, 3.5, 11.0) + rampWeek(2, 1.0, 18.0))

        val advisories = analyse(input(plan).copy(runsPerWeek = 3), RuleIds.rule(1)).filter { "longer than" in it.reason }

        val advisory = advisories.single()
        assertTrue("Run 23" in advisory.reason && "18.0 mi" in advisory.reason && "12.0 mi" in advisory.reason, advisory.reason)
    }

    @Test
    fun `a single run past the per-run limit gets one advisory naming it, its length and the limit, and is never cut (AC 79)`() {
        // 15 mi with a 9 mi long run, against a 6 mi longest recent run: at most 7 mi.
        val plan = plan(rampWeek(0, 3.0, 9.0))

        val rule1 = analyse(rampInput(plan), RuleIds.rule(1))

        val advisory = rule1.single()
        assertNull(advisory.targetWorkoutId)
        assertFalse(advisory.writable)
        assertTrue("Run 3" in advisory.reason && "9.0 mi" in advisory.reason && "7.0 mi" in advisory.reason, advisory.reason)
    }

    /**
     * [spec]'s generated plan as rule 1 reads it back from its folder, analysed on its first day; with [wirePaces], each
     * step paced at the whole-second band its workout text states, as intervals.icu reads it back.
     */
    private fun analysedGenerated(
        spec: PlanSpec,
        wirePaces: Boolean = false,
    ): AnalysisInput {
        val generated = PlanGenerator.generate(spec)
        val workouts =
            generated.workouts.mapIndexed {
                i,
                w,
                ->
                val steps = if (wirePaces) PlanFixtures.atWirePaces(w.steps) else w.steps
                PlanWorkout(i + 1L, RuleFixtures.FOLDER_ID, w.day, w.name, w.description, WorkoutDoc(steps))
            }
        val folder = FolderSnapshot(RuleFixtures.FOLDER_ID, spec.name, spec.folderStart.toJavaLocalDate())
        val plan =
            WorkoutClassifier.classify(
                folder,
                workouts,
                spec.method,
                spec.raceDate,
                requestedStartDate = spec.startDate,
            )
        return input(plan, today = spec.folderStart.toJavaLocalDate()).copy(
            runsPerWeek = spec.runsPerWeek,
            volumeCeiling = spec.volumeCeiling,
            planIntent = generated.intent,
        )
    }

    @Test
    fun `the generator's own plans give no rule 1 suggestion from any start weekday, runs a week or length (AC 76)`() {
        for (method in listOf(DANIELS, SINGLES)) {
            // The marathon-capable athlete, whom every grid case fits.
            val current = PlanFixtures.athleteVolume(method)
            val longest = PlanFixtures.athleteLongestRun(method)
            for (runs in 3..7) {
                for (weeks in listOf(8, 20)) {
                    val base = PlanFixtures.rampSpec(current, longest, runs, ceiling = PlanFixtures.GENEROUS_CEILING, weeks, method)
                    val variants =
                        listOf(
                            base,
                            base.withBasis { copy(establishedVolume = 2 * current) },
                            base.copy(volumeCeiling = PlanGenerator.safeRampPeak(base) - ProgressionRule.volumeStep(method.volumeUnit)),
                            // AC 67: a typed current volume and no recent run.
                            base.withBasis { copy(currentVolumeEdited = true, recentLongestRun = null) },
                        )
                    for (variant in variants) {
                        PlanFixtures.forEachStartWeekday(variant) { spec ->
                            val analysis = analysedGenerated(spec).copy(planBasis = spec.basis)

                            assertEquals(
                                emptyList(),
                                analyse(analysis, RuleIds.rule(1)).map { it.reason },
                                "${method.id} $runs $weeks $spec",
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a generated low-volume plan to any race from every start weekday gives no rule 1, 2 or 5 suggestion (COR-2, COR-3, TEST-8)`() {
        for (method in listOf(DANIELS, SINGLES)) {
            for (miles in listOf(5, 8)) {
                for (runs in listOf(3, 5)) {
                    for (race in LOW_VOLUME_RACES) {
                        for (day in DayOfWeek.entries) {
                            val request =
                                PlanFixtures.requestAtMiles(
                                    method,
                                    miles,
                                    weeks = 16,
                                    runsPerWeek = runs,
                                    raceDistanceM = race,
                                    day,
                                )
                            assertNoVolumeSuggestions(request, "${method.id} $miles mi runs=$runs $race m from $day")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a lead-in kept at a run's share of week 1, the minimum or more, gives no rule 1, 2 or 5 suggestion (RR-1)`() {
        // A run's share of week 1 is exactly the minimum in the first three (1 mi, 20 min, 20 min), above it in the rest.
        val cases = listOf(DANIELS to (5 to 5), SINGLES to (6 to 3), SINGLES to (8 to 4), DANIELS to (8 to 3), SINGLES to (8 to 3))
        for ((method, case) in cases) {
            val (miles, runs) = case
            for (day in DayOfWeek.entries.drop(1)) {
                val request = PlanFixtures.requestAtMiles(method, miles, weeks = 16, runsPerWeek = runs, raceDistanceM = FIVE_K_M, day)
                val label = "${method.id} $miles mi runs=$runs from $day"
                val spec = (PlanRequestValidator.validate(request) as? PlanValidation.Ok)?.spec ?: error("$label does not validate")

                assertTrue(PlanGenerator.generate(spec).workouts.any { it.weekIndex == 0 }, "$label keeps a lead-in run")
                assertNoVolumeSuggestions(request, label)
            }
        }
    }

    @Test
    fun `a 25 mi a week marathoner's plan, at the default or a typed 30 mi ceiling, gives no rule 1, 2 or 5 suggestion (COR-3)`() {
        for (method in listOf(DANIELS, SINGLES)) {
            for (day in listOf(DayOfWeek.MONDAY, DayOfWeek.THURSDAY)) {
                val request = PlanFixtures.requestAtMiles(method, 25, weeks = 16, runsPerWeek = 5, raceDistanceM = MARATHON_M, day)
                assertNoVolumeSuggestions(request, "${method.id} 25 mi from $day")
                if (method == DANIELS) {
                    // Race week is the marathon alone, longer than the last training week and the ceiling: the ceiling
                    // and the taper hold its easy running, as the generator does.
                    assertNoVolumeSuggestions(request.copy(volumeCeiling = mi(30.0)), "${method.id} 25 mi, 30 mi ceiling, from $day")
                }
            }
        }
    }

    @Test
    fun `a race longer than the current week is left out of rule 1's ceiling, a shorter one is not, and rule 5 always leaves it out`() {
        val marathon = LeafStep(StepLabels.RACE, null, MARATHON_M, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        // A 24 mi peak three weeks before race week, then 22 and 20 mi; race week is a 2 mi shakeout and the marathon.
        val weeks = listOf(20.0, 24.0, 22.0, 20.0)
        val plan =
            plan(
                weeks.mapIndexed { w, miles -> workout(w + 1L, 7 * w, listOf(easyMi(miles))) } +
                    workout(10L, 7 * weeks.size + 1, listOf(easyMi(2.0))) +
                    workout(11L, 7 * weeks.size + 5, listOf(marathon)),
            )
        val raceDate = START.plusDays(7L * weeks.size + 5)

        // Rule 1's ceiling drafts and rule 5's advisory for an athlete whose current week is [current] miles.
        fun flags(current: Double): List<String> {
            val input =
                input(
                    plan,
                ).copy(volumeCeiling = mi(25.0), raceDate = raceDate.toKotlinLocalDate(), athleteBasis = ProgressionBasis(mi(current)))
            val suggestions = RulesEngine.analyse(input)
            return suggestions.filter { it.ruleId == RuleIds.rule(1) && "ceiling" in it.reason }.map { it.ruleId }.distinct() +
                suggestions.filter { it.ruleId == RuleIds.rule(5) }.map { it.ruleId }
        }

        assertEquals(emptyList(), flags(current = 20.0))
        // Rule 5 judges race week by its training, the 2 mi shakeout, whatever the race (COR-1).
        assertEquals(listOf(RuleIds.rule(1)), flags(current = 30.0))
    }

    /** Rules 1, 2 and 5 on [request]'s generated plan, judged by the basis it was built from, find nothing. */
    private fun assertNoVolumeSuggestions(
        request: PlanRequest,
        case: String,
    ) {
        val spec = (PlanRequestValidator.validate(request) as? PlanValidation.Ok)?.spec ?: error("$case does not validate")
        val analysis = analysedGenerated(spec).copy(planBasis = spec.basis, raceDate = spec.raceDate)
        val volumeRules = setOf(RuleIds.rule(1), RuleIds.rule(2), RuleIds.rule(5))

        assertEquals(emptyList(), RulesEngine.analyse(analysis).filter { it.ruleId in volumeRules }.map { it.reason }, case)
    }

    @Test
    fun `QA-3 a generated plan peaking at its ceiling, read back at its written paces, gets no rule 1 cut`() {
        // A 27.6 mi a week runner's 13-week Daniels 10K at the default ceiling: the peak weeks sit exactly on the ceiling,
        // and their strides and recoveries, timed steps, measure a hair longer at the text's whole-second paces.
        val base =
            PlanFixtures.request(
                DANIELS,
                weeks = 13,
                runsPerWeek = 5,
                ceiling = null,
                currentVolume = mi(27.55),
                recentLongestRun = mi(8.0),
                downWeekEvery = 3,
            )
        val spec = PlanFixtures.spec(base.copy(volumeCeiling = PlanRequestValidator.defaultCeiling(base)))
        val ceiling = checkNotNull(spec.volumeCeiling)
        val analysis = analysedGenerated(spec, wirePaces = true).copy(planBasis = spec.basis, raceDate = spec.raceDate)
        val plan = checkNotNull(analysis.plan)
        assertTrue((0 until plan.weekCount).any { plan.weekVolume(it) > ceiling }, "the read-back peak passes the ceiling by a hair")

        assertEquals(emptyList(), analyse(analysis, RuleIds.rule(1)).map { it.reason })
    }

    @Test
    fun `QA-3 rule 1's cut names the week by its weekday and date, and how far over the ceiling it is`() {
        // 12 mi of easy running and a 10 mi long run against a 20 mi ceiling: 2.0 mi over.
        val plan = plan(listOf(workout(1, 1, listOf(easyMi(6.0))), workout(2, 3, listOf(easyMi(6.0))), workout(3, 6, listOf(longMi(10.0)))))

        val cut = analyse(input(plan).copy(volumeCeiling = mi(20.0)), RuleIds.rule(1)).first()

        assertTrue(cut.reason.startsWith("Week of Mon 1 Mar has 22.0 mi scheduled, 2.0 mi over the 20.0 mi ceiling"), cut.reason)
        assertFalse(START.toString() in cut.reason, cut.reason)
    }

    @Test
    fun `a generated plan is judged by the basis it was built from, not by the athlete's history read since`() {
        // Built from a typed 30 mi a week, regaining an established 60 mi; the athlete's history now shows 20 mi and
        // no established volume, as when a 60 mi block has aged out of the read.
        val built =
            PlanFixtures.rampSpec(
                mi(30.0),
                mi(10.0),
                runs = 5,
                ceiling = PlanFixtures.GENEROUS_CEILING,
                weeks = 16,
                DANIELS,
                edited = true,
                established = mi(60.0),
            )
        val history = ProgressionBasis(currentVolume = mi(20.0), recentLongestRun = mi(5.0))
        val analysis = analysedGenerated(built).copy(athleteBasis = history)

        assertEquals(emptyList(), analyse(analysis.copy(planBasis = built.basis), RuleIds.rule(1)).map { it.reason })
        assertTrue(analyse(analysis, RuleIds.rule(1)).isNotEmpty())
    }

    @Test
    fun `rule 2 shortens long runs in flagged future weeks to cap x rest over 1 - cap (AC 48)`() {
        val cap = DANIELS.longRunMaxShare
        // Rounded down to a whole tenth of a mile, so the proposed text reads as its title.
        val target = floor(cap * 6.0 / (1 - cap) * 10) / 10 * METERS_PER_MILE
        // Weeks 0-3 over 35%: weeks 0 and 2 are the exceptions, so 1 and 3 are flagged.
        val fourOver = longRunWeeks(6.0, 6.0, 6.0, 6.0, 3.0)
        val flagged = analyse(input(fourOver), RuleIds.rule(2))

        assertEquals(listOf(13L, 33L), flagged.map { it.targetWorkoutId })
        flagged.forEach { assertEquals(target, distance(it), 1e-6) }
        assertEquals(listOf(33L), analyse(input(fourOver, START.plusDays(14)), RuleIds.rule(2)).map { it.targetWorkoutId })

        // Two consecutive weeks over: only the first can be an exception.
        assertEquals(listOf(13L), analyse(input(longRunWeeks(6.0, 6.0, 3.0, 3.0)), RuleIds.rule(2)).map { it.targetWorkoutId })
    }

    @Test
    fun `rule 2 reasons round shares to whole percentages except when that would hide the breach`() {
        val ordinary = analyse(input(longRunWeeksAtShare(0.3943)), RuleIds.rule(2))
        val nearLimit = analyse(input(longRunWeeksAtShare(0.354)), RuleIds.rule(2))

        assertTrue(ordinary.isNotEmpty())
        assertTrue(ordinary.all { "39% of its week, above the 35% limit" in it.reason }, ordinary.toString())
        assertTrue(nearLimit.isNotEmpty())
        assertTrue(nearLimit.all { "35.4% of its week, above the 35% limit" in it.reason }, nearLimit.toString())
    }

    @Test
    fun `rule 2 gives an advisory, not a writable edit, when easy running cannot cover the cut (AC 48)`() {
        // Week 1's 6 mi long run has only 1 mi of top-level easy running; the cap needs about 2.8 mi off.
        val reps = listOf(easyMi(1.0), RepeatBlock(5, listOf(easyMi(1.0))))
        val partly =
            plan(
                longRunWeeks(6.0, 6.0, 6.0, 6.0, 3.0).workouts.map {
                    if (it.workout.id == 13L) it.workout.copy(doc = WorkoutDoc(reps)) else it.workout
                },
            )
        val result = analyse(input(partly), RuleIds.rule(2))
        assertEquals(listOf(33L, null), result.map { it.targetWorkoutId })
        assertFalse(result.last().writable)
        assertNotNull(result.last().currentValue)

        // Weeks of a long run alone have a 0 mi target: an advisory, never a 0 mi run.
        val alone = plan((0..2).map { workout(it + 1L, 7 * it + 6, listOf(longMi(8.0))) })
        val flagged = analyse(input(alone), RuleIds.rule(2)).single()
        assertNull(flagged.targetWorkoutId)
        assertTrue(formatShortDate(START.plusDays(13)) in flagged.reason, flagged.reason)
    }

    @Test
    fun `at most two non-consecutive long-run weeks over 35 percent give no rule 2 suggestion (AC 49)`() {
        assertTrue(analyse(input(longRunWeeks(6.0, 3.0, 6.0, 3.0, 3.0)), RuleIds.rule(2)).isEmpty())
    }

    @Test
    fun `a Daniels session with T above 10 percent of its week gets fewer reps (AC 50)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(5.0))),
                    workout(2, 1, session(3, tRep())),
                    workout(3, 3, listOf(easyMi(5.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val s = analyse(input(plan), RuleIds.rule(3)).single()

        assertEquals(2L, s.targetWorkoutId)
        assertTrue(s.reason.contains("zone T", ignoreCase = true), s.reason)
        assertEquals(2, reps(s))
    }

    @Test
    fun `two T sessions each within 10 percent but over it together give no rule 3 suggestion (AC 51)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(8.0))),
                    workout(2, 1, session(2, tRep())),
                    workout(3, 3, session(2, tRep())),
                    workout(4, 4, listOf(easyMi(8.0))),
                    workout(5, 6, listOf(longMi(8.0))),
                ),
            )
        val week = plan.weekVolume(0)
        assertTrue(mi(4.0) > 0.10 * week && mi(2.0) <= 0.10 * week)

        assertTrue(analyse(input(plan), RuleIds.rule(3)).isEmpty())
    }

    private fun weekWith(session: List<StepNode>) =
        plan(
            listOf(
                workout(1, 0, listOf(easyMi(5.0))),
                workout(2, 1, session),
                workout(3, 3, listOf(easyMi(5.0))),
                workout(4, 6, listOf(longMi(8.0))),
            ),
        )

    private fun qualityWorkShare(percent: Double): Suggestion {
        val total = 10.0
        val work = total * percent / 100.0
        val easy = (total - work) / 2.0
        val analysed =
            plan(
                listOf(
                    workout(1, 1, listOf(tRep(work))),
                    workout(2, 3, listOf(easyMi(easy))),
                    workout(3, 5, listOf(easyMi(easy))),
                ),
            )
        return analyse(input(analysed), RuleIds.rule(3)).single()
    }

    @Test
    fun `rule 3 reasons round zone shares to whole percentages except when that would hide the breach`() {
        val ordinary = qualityWorkShare(12.12)
        val nearLimit = qualityWorkShare(10.04)

        assertTrue("12% of the week's distance, above the 10% per-session cap" in ordinary.reason, ordinary.reason)
        assertTrue("10.1% of the week's distance, above the 10% per-session cap" in nearLimit.reason, nearLimit.reason)
    }

    @Test
    fun `a Daniels session with I above 8 percent of its week gets a rule 3 suggestion naming zone I (AC 52)`() {
        val s = analyse(input(weekWith(session(4, iRep()))), RuleIds.rule(3)).single()

        assertTrue(s.reason.contains("zone I", ignoreCase = true), s.reason)
    }

    @Test
    fun `a Daniels session with R above 5 percent of its week gets a rule 3 suggestion naming zone R (AC 53)`() {
        val s = analyse(input(weekWith(session(8, rRep()))), RuleIds.rule(3)).single()

        assertTrue(s.reason.contains("zone R", ignoreCase = true), s.reason)
        assertFalse(s.reason.contains("zone I", ignoreCase = true))
    }

    @Test
    fun `rule 3 keeps the most work that fits the cap across several repeat blocks (AC 54)`() {
        // 4 x 3 min + 3 x 10 min sub-T is 42 min; 3 x 3 + 2 x 10 = 29 min fits, cutting the first block to 1 is not needed.
        fun jog() = LeafStep(StepLabels.JOG, 60, null, null, S_BANDS.rest, StepIntensity.REST)
        val twoBlocks = listOf(RepeatBlock(4, listOf(subTRep(3), jog())), RepeatBlock(3, listOf(subTRep(10), jog())))
        val singles =
            plan(
                listOf(workout(1, 0, listOf(easyMin(40))), workout(2, 1, twoBlocks), workout(3, 6, listOf(easyMin(60, StepLabels.LONG)))),
                SINGLES,
            )
        val s = analyse(input(singles), RuleIds.rule(3)).single()

        assertEquals(listOf(3, 2), checkNotNull(s.after?.steps).filterIsInstance<RepeatBlock>().map { it.reps })
    }

    @Test
    fun `rule 3 cuts a session of many large repeat blocks in bounded time (AC 50, 54)`() {
        // 10 blocks of 10 x 0.1 mi T: 10^10 rep combinations, so the search must not try them all.
        val jog = LeafStep(StepLabels.JOG, 60, null, null, D_BANDS.rest, StepIntensity.REST)
        val blocks = List(10) { RepeatBlock(10, listOf(tRep(0.1), jog)) }
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(15.0))),
                    workout(2, 1, blocks),
                    workout(3, 3, listOf(easyMi(15.0))),
                    workout(4, 6, listOf(longMi(15.0))),
                ),
            )
        val s = assertTimeoutPreemptively(Duration.ofSeconds(10), ThrowingSupplier { analyse(input(plan), RuleIds.rule(3)).single() })

        assertEquals(2L, s.targetWorkoutId)
        val tMiles = afterLeaves(s).filter { it.hasLabel(StepLabels.T) }.sumOf { checkNotNull(it.distanceM) } / METERS_PER_MILE
        assertTrue(tMiles * checkNotNull(D_BANDS.t).midSecPerMi <= 30 * 60, "$tMiles mi of T")
        // No more cut than the cap needs: one more 0.1 mi rep would break it.
        assertTrue((tMiles + 0.1) * checkNotNull(D_BANDS.t).midSecPerMi > 30 * 60, "$tMiles mi of T")
    }

    @Test
    fun `past the exhaustive limit rule 3 still cuts no block further than the cap needs (AC 54)`() {
        // 4 x 3 min, 3 x 10 min and eight 2 x 1 min sub-T blocks: 3072 combinations, 58 min of sub-T against a 30 min cap.
        fun jog() = LeafStep(StepLabels.JOG, 60, null, null, S_BANDS.rest, StepIntensity.REST)

        fun block(
            reps: Int,
            minutes: Int,
        ) = RepeatBlock(reps, listOf(subTRep(minutes), jog()))
        val session = listOf(block(4, 3), block(3, 10)) + List(8) { block(2, 1) }
        val singles =
            plan(
                listOf(workout(1, 0, listOf(easyMin(40))), workout(2, 1, session), workout(3, 6, listOf(easyMin(60, StepLabels.LONG)))),
                SINGLES,
            )
        val s = analyse(input(singles), RuleIds.rule(3)).single()
        val subT = afterLeaves(s).filter { it.hasLabel(StepLabels.SUB_T) }.sumOf { checkNotNull(it.durationSec) }

        assertEquals(30 * 60, subT)
        assertTrue(checkNotNull(s.after?.steps).filterIsInstance<RepeatBlock>().first().reps > 1)
    }

    @Test
    fun `more than 30 minutes at threshold in one session gets a rule 3 suggestion (AC 54)`() {
        val singles =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMin(40))),
                    workout(2, 1, singlesSession(4, 10)),
                    workout(3, 6, listOf(easyMin(60, StepLabels.LONG))),
                ),
                SINGLES,
            )
        val subT = analyse(input(singles), RuleIds.rule(3)).single()
        assertEquals(2L, subT.targetWorkoutId)
        assertEquals(3, reps(subT))

        // Daniels: 4 × 8 min T is far under 10% of a 50 mi week, but 32 min is over the time cap.
        val tMinutes = LeafStep(StepLabels.T, 8 * 60, null, null, D_BANDS.t, StepIntensity.INTERVAL)
        val daniels =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(15.0))),
                    workout(2, 1, session(4, tMinutes)),
                    workout(3, 3, listOf(easyMi(15.0))),
                    workout(4, 6, listOf(longMi(15.0))),
                ),
            )
        val t = analyse(input(daniels), RuleIds.rule(3)).single()
        assertEquals(2L, t.targetWorkoutId)
        assertEquals(3, reps(t))
    }

    @Test
    fun `a rule 3 breach no rep count can fix is an advisory, not a writable edit (AC 54, 64)`() {
        fun daniels(work: List<StepNode>) =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(15.0))),
                    workout(2, 1, work),
                    workout(3, 3, listOf(easyMi(15.0))),
                    workout(4, 6, listOf(longMi(15.0))),
                ),
            )
        val longReps = session(2, LeafStep(StepLabels.T, 40 * 60, null, null, D_BANDS.t, StepIntensity.INTERVAL))
        val tempo = listOf(LeafStep(StepLabels.T, 35 * 60, null, null, D_BANDS.t, StepIntensity.INTERVAL))

        for (work in listOf(longReps, tempo)) {
            val s = analyse(input(daniels(work)), RuleIds.rule(3)).single()
            assertNull(s.targetWorkoutId)
            assertFalse(s.writable)
            assertTrue(s.diff().isEmpty())
            assertTrue("30 min" in checkNotNull(s.proposedValue), s.proposedValue)
            assertNotNull(s.currentValue)
            assertTrue(formatShortDate(START.plusDays(1)) in s.reason, s.reason)
        }

        // 40 min at T, against 35 min at T plus the same distance easy: same week, same session, bigger breach.
        val t = checkNotNull(D_BANDS.t).midSecPerMi
        val shorter = listOf(easyMi(5 * 60 / t), tempo.single())
        val longer = listOf(tempo.single().copy(durationSec = 40 * 60))
        val rejected = analyse(input(daniels(shorter)), RuleIds.rule(3)).single().fingerprint
        assertEquals(daniels(shorter).weekVolume(0), daniels(longer).weekVolume(0), 1e-6)
        assertEquals(1, analyse(input(daniels(longer)).copy(rejectedFingerprints = setOf(rejected)), RuleIds.rule(3)).size)
    }

    @Test
    fun `race workouts never produce rule 3, 4 or 6 suggestions (AC 55)`() {
        fun race(pace: PaceBand) = listOf(LeafStep(StepLabels.RACE, null, 10000.0, DistanceUnit.KM, pace, StepIntensity.INTERVAL))
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(3.0))),
                    workout(2, 2, race(checkNotNull(D_BANDS.i)), "Race A"),
                    workout(3, 5, race(checkNotNull(D_BANDS.t)), "Race B"),
                ),
            )
        val result = RulesEngine.analyse(input(plan).copy(raceDate = START.plusDays(14).toKotlinLocalDate()))

        assertTrue(result.none { it.ruleId in qualityRules }, result.toString())
    }

    @Test
    fun `I work in the 3 weeks before race week is re-paced to the plan's T pace (AC 56)`() {
        val sessions = listOf(workout(1, 2, session(3, iRep())), workout(2, 9, session(3, iRep())), workout(3, 29, session(3, iRep())))
        val plan = plan(sessions + workout(4, 4, session(2, tRep())))
        val rule4 = analyse(input(plan).copy(raceDate = START.plusDays(28).toKotlinLocalDate()), RuleIds.rule(4))

        assertEquals(listOf(2L), rule4.map { it.targetWorkoutId })
        val reps = afterLeaves(rule4.single()).filter { it.intensity == StepIntensity.INTERVAL }
        assertTrue(reps.isNotEmpty() && reps.all { it.pace == D_BANDS.t })
        // The reps are relabelled too, so the derived title no longer calls them intervals.
        assertTrue(reps.all { it.hasLabel(StepLabels.T) })
        assertTrue("Threshold" in checkNotNull(rule4.single().after).name, rule4.single().after?.name)
    }

    @Test
    fun `late I work in a plan with no T-labelled step gets an advisory with no edit`() {
        val sessions = listOf(workout(1, 2, session(3, iRep())), workout(2, 9, session(3, iRep())))
        val rule4 = analyse(input(plan(sessions)).copy(raceDate = START.plusDays(28).toKotlinLocalDate()), RuleIds.rule(4))

        assertEquals(listOf(2L), rule4.map { it.targetWorkoutId })
        assertTrue(rule4.single().after == null && !rule4.single().writable, rule4.toString())
    }

    @Test
    fun `volume above the week 3 before race week, or not descending after it, gives one advisory, a tie none (AC 57)`() {
        val raceDate = START.plusDays(4 * 7 + 5)

        fun rule5(vararg miles: Double) =
            analyse(
                input(
                    plan(
                        miles.mapIndexed {
                            w,
                            m,
                            ->
                            workout(w + 1L, 7 * w, listOf(easyMi(m)))
                        },
                    ),
                ).copy(raceDate = raceDate.toKotlinLocalDate()),
                RuleIds.rule(5),
            )

        assertTrue(rule5(8.0, 10.0, 9.0, 8.0, 3.0).isEmpty())
        assertTrue(rule5(10.0, 10.0, 9.0, 8.0, 3.0).isEmpty())
        assertNull(rule5(11.0, 10.0, 9.0, 8.0, 3.0).single().targetWorkoutId)
        assertEquals(1, rule5(8.0, 10.0, 10.0, 8.0, 3.0).size)
    }

    @Test
    fun `a Daniels week with more than one T or I session turns each later one into easy running of equal duration (AC 58)`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, session(2, tRep())),
                    workout(2, 2, session(3, iRep())),
                    workout(3, 4, session(2, tRep())),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val rule6 = analyse(input(plan), RuleIds.rule(6))

        assertEquals(listOf(2L, 3L), rule6.map { it.targetWorkoutId })
        rule6.forEach { s ->
            val planned =
                plan.workouts
                    .first { it.workout.id == s.targetWorkoutId }
                    .zoneTimeSec.values
                    .sum()
            assertEquals(planned, distance(s) / METERS_PER_MILE * D_BANDS.e.midSecPerMi, 1e-6)
        }
    }

    @Test
    fun `a Singles week with 2 sub-T sessions, or 3 at 6 runs a week, gives no rule 3, 4 or 6 suggestion (AC 59)`() {
        fun week(sessions: Int) =
            plan(
                listOf(workout(1, 0, listOf(easyMin(40))), workout(9, 6, listOf(easyMin(60, StepLabels.LONG)))) +
                    (1..sessions).map { workout(it + 1L, 2 * it - 1, singlesSession(4, 6)) },
                SINGLES,
            )

        assertTrue(RulesEngine.analyse(input(week(2))).none { it.ruleId in qualityRules })
        assertTrue(RulesEngine.analyse(input(week(3)).copy(runsPerWeek = 6)).none { it.ruleId in qualityRules })
        assertEquals(1, analyse(input(week(3)), RuleIds.rule(6)).size)
    }

    @Test
    fun `a missing or more than 1 s per mile off threshold setting gives one advisory, 0_5 s none (AC 61)`() {
        val t = Vdot.paceSecPerMi(VDOT, ZonePoint.T)

        fun threshold(setting: Double?) = analyse(input(null).copy(anchorVdot = VDOT, thresholdPaceSetting = setting), RuleIds.THRESHOLD)

        val unset = threshold(null).single()
        assertEquals("not set", unset.currentValue)
        assertEquals(formatPace(t) + "/mi", unset.proposedValue)
        assertTrue(threshold(t + 0.5).isEmpty())
        assertTrue(threshold(t + 1.0).isEmpty())
        assertEquals(1, threshold(t + 1.1).size)
        assertEquals(1, threshold(t - 1.1).size)
        val off = threshold(t + 3.0).single()
        assertEquals(formatPace(t + 3.0) + "/mi", off.currentValue)
        assertEquals(formatPace(t) + "/mi", off.proposedValue)
    }

    private companion object {
        // A half and a marathon are longer than a low-volume athlete's week, a 5K and a 10K are not.
        val LOW_VOLUME_RACES = listOf(FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M)
    }
}
