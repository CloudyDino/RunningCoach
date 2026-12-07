package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.FOLDER_ID
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.mi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.leaves
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Rule 1's week card (DOMAIN "§6 rule 1"): one card per over-limit week that spreads the cut, easy runs first, none below
 * 2 mi or 3 km, then the long run, then sessions, so its changes bring the week to its limit, and says so in figures that
 * add up. Synthetic plans only.
 */
class WeekTrimTest {
    private val wu = LeafStep(StepLabels.WARM_UP, null, mi(0.5), DistanceUnit.MI, D_BANDS.e, StepIntensity.WARMUP)
    private val cd = LeafStep(StepLabels.COOL_DOWN, null, mi(0.5), DistanceUnit.MI, D_BANDS.e, StepIntensity.COOLDOWN)

    /** The user's example: 8.5 mi against a 7.0 mi limit, one easy run of 2.25 mi, a tempo session and a 4 mi long run. */
    private val example =
        plan(
            listOf(
                workout(1, 1, listOf(easyMi(2.25))),
                workout(2, 3, listOf(wu, tRep(1.25), cd)),
                workout(3, 6, listOf(longMi(4.0))),
            ),
        )

    private fun weekCard(suggestions: List<Suggestion>): Suggestion = suggestions.single { it.ruleId == RuleIds.rule(1) }

    @Test
    fun `the user's example on the calendar takes the easy run to 2 mi and the rest off the long run, to the limit`() {
        val card = weekCard(RulesEngine.analyseCalendar(input(example).copy(volumeCeiling = mi(7.0)), withPlan = false))

        assertEquals(SuggestionAction.TrimWeek, card.action)
        assertTrue(card.writable && card.calendarWorkout, "$card")
        assertEquals("Week of 1 Mar: 8.5 mi scheduled, 7.0 mi allowed", card.title)
        val byId = card.weekEdits.associateBy { it.workoutId }
        assertEquals(setOf(1L, 3L), byId.keys)
        assertEquals(mi(2.0), byId.getValue(1).volumeAfter, 1e-6)
        // A 3-run calendar week is not held to the long-run share, so the long run takes the rest: 1.25 mi, rounded.
        assertEquals(mi(2.7), byId.getValue(3).volumeAfter, 1e-6)
        assertFigures(card, allowed = 7.0)
        assertTrue("Easy runs are cut first, none below 2.0 mi, then the long run, then sessions." in card.reason, card.reason)
    }

    @Test
    fun `the user's example in a plan cuts the long run within its share first, with no rule 2 card on it`() {
        val suggestions = RulesEngine.analyse(input(example).copy(volumeCeiling = mi(7.0)))
        val card = weekCard(suggestions)

        assertEquals(listOf(3L), card.weekEdits.map { it.workoutId })
        val long = card.weekEdits.single()
        assertTrue(long.volumeAfter <= DANIELS.longRunMaxShare * mi(7.0) + 1e-6, "${long.volumeAfter}")
        assertTrue("The long run is cut to stay within 35% of the week" in card.reason, card.reason)
        assertTrue(suggestions.none { it.ruleId == RuleIds.rule(2) }, "$suggestions")
        assertFigures(card, allowed = 7.0)
        // Applied, the week is within its limit and the long run within its share: neither rule flags it again.
        val after = RulesEngine.analyse(input(applied(example, card)).copy(volumeCeiling = mi(7.0)))
        assertTrue(after.none { it.ruleId == RuleIds.rule(1) || it.ruleId == RuleIds.rule(2) }, "$after")
    }

    @Test
    fun `an easy run at or below the floor is left alone, and easy runs share the cut down to 2 mi`() {
        val week =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(1.5))),
                    workout(2, 1, listOf(easyMi(4.0))),
                    workout(3, 3, listOf(easyMi(6.0))),
                    workout(4, 4, listOf(easyMi(3.0))),
                    workout(5, 6, listOf(longMi(4.0))),
                ),
            )
        val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = mi(16.0)), withPlan = false))

        assertTrue(card.weekEdits.none { it.workoutId == 1L }, "${card.weekEdits}")
        assertTrue(card.weekEdits.all { it.kind == WorkoutKind.EASY && it.volumeAfter >= mi(2.0) - 1e-6 }, "${card.weekEdits}")
        // 18.5 mi less 2.5: the easy runs alone can give it, in proportion to their size.
        assertTrue(card.weekEdits.single { it.workoutId == 3L }.cut > card.weekEdits.single { it.workoutId == 4L }.cut)
        assertFigures(card, allowed = 16.0)
    }

    @Test
    fun `a week with no easy run cuts the long run, then the sessions, which keep their work and a mile of easy running`() {
        val session = {
            id: Long,
            day: Int,
            ->
            workout(id, day, listOf(wu.copy(distanceM = mi(1.5)), tRep(2.0), cd.copy(distanceM = mi(1.5))))
        }
        val week = plan(listOf(session(1, 1), session(2, 3), workout(3, 6, listOf(longMi(5.0)))))
        val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = mi(10.0)), withPlan = false))

        val long = card.weekEdits.single { it.kind == WorkoutKind.LONG }
        assertEquals(mi(2.0), long.volumeAfter, 1e-6)
        val sessions = card.weekEdits.filter { it.kind == WorkoutKind.QUALITY }
        assertEquals(2, sessions.size, "${card.weekEdits}")
        sessions.forEach { e ->
            val leaves = WorkoutDoc(checkNotNull(e.after.steps)).leaves()
            assertEquals(mi(2.0), leaves.single { it.label == StepLabels.T }.distanceM)
            val easy = leaves.filter { it.intensity == StepIntensity.WARMUP || it.intensity == StepIntensity.COOLDOWN }
            assertTrue(easy.sumOf { checkNotNull(it.distanceM) } >= mi(1.0) - 1e-6, "$leaves")
        }
        assertFigures(card, allowed = 10.0)
    }

    @Test
    fun `when every run is at its floor the card says what is left and why, and with nothing to cut it is advice alone`() {
        val blocked = RepeatBlock(3, listOf(easyMi(1.0)))
        val stuck =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(2.0))),
                    workout(2, 2, listOf(easyMi(2.0))),
                    workout(3, 6, listOf(blocked)),
                ),
            )
        val advice = weekCard(RulesEngine.analyseCalendar(input(stuck).copy(volumeCeiling = mi(5.0)), withPlan = false))

        assertNull(advice.action)
        assertTrue(!advice.writable && advice.weekEdits.isEmpty(), "$advice")
        assertTrue("None of its runs can be shortened: every run left is as short as it can go" in advice.reason, advice.reason)
        assertTrue("To fix it, drop a run or shorten a session yourself." in advice.reason, advice.reason)

        // A 3 mi easy run gives its mile and stops at 2 mi; 2.0 mi of the 8.0 mi week's 3.0 mi excess is left, and the
        // figures still add up.
        val partly = plan(stuck.workouts.map { if (it.workout.id == 2L) workout(2, 2, listOf(easyMi(3.0))) else it.workout })
        val card = weekCard(RulesEngine.analyseCalendar(input(partly).copy(volumeCeiling = mi(5.0)), withPlan = false))
        assertEquals(listOf(2L), card.weekEdits.map { it.workoutId })
        assertTrue("That still leaves 2.0 mi over" in card.reason, card.reason)
        assertFigures(card, allowed = 5.0)
    }

    @Test
    fun `in a kilometre plan easy runs stop at 3 km`() {
        val km = { k: Double, label: String -> LeafStep(label, null, k * 1000, DistanceUnit.KM, D_BANDS.e, StepIntensity.ACTIVE) }
        val workouts =
            listOf(
                kmWorkout(1, 0, listOf(km(3.5, StepLabels.EASY))),
                kmWorkout(2, 2, listOf(km(5.0, StepLabels.EASY))),
                kmWorkout(3, 6, listOf(km(10.0, StepLabels.LONG))),
            )
        val week =
            WorkoutClassifier.classify(
                FolderSnapshot(FOLDER_ID, "Spring", START),
                workouts,
                DANIELS,
                null,
                distanceUnit = DistanceUnit.KM,
            )
        val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = 15000.0), withPlan = false))

        assertEquals("Week of 1 Mar: 18.5 km scheduled, 15.0 km allowed", card.title)
        card.weekEdits.filter { it.kind == WorkoutKind.EASY }.forEach { assertTrue(it.volumeAfter >= 3000.0 - 1e-6, "$it") }
        assertEquals(3000.0, card.weekEdits.single { it.workoutId == 1L }.volumeAfter, 1e-6)
        assertTrue("none below 3.0 km" in card.reason, card.reason)
        assertFigures(card, allowed = 15.0, unit = "km")
    }

    @Test
    fun `a long run is never cut so short that a later week's run, within its per-run limit now, goes past it`() {
        // A 7 mi recent longest run allows 8 mi in week 1, which allows week 2's 9 mi: week 1's long run must keep 8 mi,
        // so only the 3 mi easy run gives a mile and 1.0 mi of the 2.0 mi excess is left.
        val weeks =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(3.0))),
                    workout(2, 2, listOf(easyMi(2.0))),
                    workout(3, 6, listOf(longMi(8.0))),
                    workout(11, 7, listOf(easyMi(2.0))),
                    workout(12, 13, listOf(longMi(9.0))),
                ),
            )
        val athlete = input(weeks).copy(volumeCeiling = mi(11.0), athleteBasis = ProgressionBasis(mi(40.0), recentLongestRun = mi(7.0)))

        val card = weekCard(RulesEngine.analyse(athlete))

        assertEquals(listOf(1L), card.weekEdits.map { it.workoutId }, "${card.weekEdits}")
        assertTrue("That still leaves 1.0 mi over" in card.reason, card.reason)
        assertTrue("the long run keeps the length a later week's long run steps up from" in card.reason, card.reason)
        val after = RulesEngine.analyse(athlete.copy(plan = applied(weeks, card)))
        assertTrue(after.none { "longer than" in it.reason }, after.joinToString { it.reason })
    }

    @Test
    fun `the same week is one card on a plan and on the calendar, the calendar's marked and holding no share under 4 runs`() {
        val plan = RulesEngine.analyse(input(example).copy(volumeCeiling = mi(7.0))).filter { it.ruleId == RuleIds.rule(1) }
        val calendar = RulesEngine.analyseCalendar(input(example).copy(volumeCeiling = mi(7.0)), withPlan = false)

        assertEquals(1, plan.size)
        assertTrue(!plan.single().calendarWorkout && calendar.single().calendarWorkout)
        // The plan holds the 3-run week's long run to its share; the calendar does not, so it cuts the easy run first.
        assertTrue(plan.single().weekEdits.none { it.workoutId == 1L })
        assertTrue(calendar.single().weekEdits.any { it.workoutId == 1L })
        assertTrue(plan.single().fingerprint != calendar.single().fingerprint)
    }

    /**
     * The card's figures add up as shown: the week scheduled, less the cuts its rows show, is the week it says it comes
     * to, and that, less any excess it says is left, is within rounding of [allowed]; each row's cut is its before less
     * its after.
     */
    private fun assertFigures(
        card: Suggestion,
        allowed: Double,
        unit: String = "mi",
    ) {
        val n = """([\d.]+) $unit"""
        val reason = card.reason
        val scheduled = Regex("has $n scheduled, $n over").find(reason)!!.groupValues
        val off = Regex("takes? $n off, bringing the week to $n").find(reason)?.groupValues
        val left =
            Regex("leaves $n over")
                .find(reason)
                ?.groupValues
                ?.get(1)
                ?.toDouble() ?: 0.0
        val week = scheduled[1].toDouble()
        assertEquals(week - allowed, scheduled[2].toDouble(), 1e-9, reason)
        val cut = off?.get(1)?.toDouble() ?: 0.0
        val after = off?.get(2)?.toDouble() ?: week
        assertEquals(week - cut, after, 1e-9, reason)
        if (left > 0.0) assertEquals(allowed, after - left, 1e-9, reason) else assertTrue(after in allowed - 0.4..allowed + 0.2, reason)
        val rows = card.planDiff.sumOf { Regex("""\(−$n""").find(checkNotNull(it.proposed))!!.groupValues[1].toDouble() }
        assertEquals(cut, rows, 1e-9, "${card.planDiff}")
        card.planDiff.forEach { row ->
            val now = Regex(n).find(row.now)!!.groupValues[1].toDouble()
            val (to, by) = Regex("""$n \(−$n""").find(checkNotNull(row.proposed))!!.destructured
            assertEquals(now - to.toDouble(), by.toDouble(), 1e-9, "$row")
        }
    }

    /** [plan] with [card]'s changes made: each edited workout's steps its after steps. */
    private fun applied(
        plan: AnalysedPlan,
        card: Suggestion,
    ): AnalysedPlan {
        val after = card.weekEdits.associate { it.workoutId to checkNotNull(it.after.steps) }
        return plan(plan.workouts.map { w -> after[w.workout.id]?.let { workout(w.workout.id, w.workout.day, it) } ?: w.workout })
    }

    private fun kmWorkout(
        id: Long,
        day: Int,
        steps: List<StepNode>,
    ) = PlanWorkout(id, FOLDER_ID, day, "Run $id", WorkoutEncoder.encode(steps, DistanceUnit.KM), WorkoutDoc(steps))
}
