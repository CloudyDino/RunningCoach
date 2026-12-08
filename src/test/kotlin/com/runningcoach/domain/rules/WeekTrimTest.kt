package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.Rule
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
import com.runningcoach.domain.fingerprint
import com.runningcoach.testing.afterLeaves
import kotlinx.datetime.toKotlinLocalDate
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

    /** Each edited workout's volume after [card], by id, in miles. */
    private fun milesAfter(card: Suggestion): Map<Long, Double> =
        card.weekEdits.associate { it.workoutId to round(it.volumeAfter / mi(1.0)) }

    private fun round(x: Double) = Math.round(x * 100) / 100.0

    /** [weeks] copies of [example], a week apart; ids 10 × week + 1, 2, 3. */
    private fun examples(weeks: Int): AnalysedPlan =
        plan(
            (0 until weeks).flatMap { w ->
                example.workouts.map { workout(10L * w + it.workout.id, 7 * w + it.workout.day, checkNotNull(it.workout.doc).steps) }
            },
        )

    @Test
    fun `the user's example on the calendar takes the easy run to 2 mi and the rest off the long run, to the limit`() {
        val card = weekCard(RulesEngine.analyseCalendar(input(example).copy(volumeCeiling = mi(7.0)), withPlan = false))

        assertEquals(SuggestionAction.TrimWeek, card.action)
        assertTrue(card.writable && card.calendarWorkout, "$card")
        assertEquals("Week of 1 Mar: 8.5 mi scheduled, 7.0 mi allowed", card.title)
        // 2.25 to the 2.0 mi floor, then the long run by whole tenths until the week is within 7.0 mi: 6.95 mi.
        assertEquals(mapOf(1L to 2.0, 3L to 2.7), milesAfter(card))
        assertWeek(example, card, 6.95)
        assertTrue(
            "The 2 changes below take 1.6 mi off, bringing the week to 6.9 mi. Easy runs are cut first, none below 2.0 mi, " +
                "then the long run, then sessions." in card.reason,
            card.reason,
        )
        assertEquals(listOf("2.3 mi" to "2.0 mi (−0.3 mi)", "4.0 mi" to "2.7 mi (−1.3 mi)"), card.planDiff.map { it.now to it.proposed })
        assertFigures(card, allowed = 7.0)
    }

    @Test
    fun `the user's example in a one-week plan, where rule 2 excuses the long run, is cut as on the calendar`() {
        val suggestions = RulesEngine.analyse(input(example).copy(volumeCeiling = mi(7.0)))
        val card = weekCard(suggestions)

        // Its long run is 47% of the week, one of the plan's two exceptions: the cut need not take it to 35%, only never
        // further over than it is (review COR-W4).
        assertEquals(mapOf(1L to 2.0, 3L to 2.7), milesAfter(card))
        assertTrue("First the long run" !in card.reason, card.reason)
        assertTrue(suggestions.none { it.ruleId == RuleIds.rule(2) }, "$suggestions")
        assertWeek(example, card, 6.95)
        assertFigures(card, allowed = 7.0)
    }

    @Test
    fun `a plan week rule 2 flags has its long run cut to 35 percent of the limit first, and is flagged by neither rule after`() {
        // Three such weeks: rule 2 excuses weeks 1 and 3, the earliest that are not back to back, and flags week 2.
        val plan = examples(3)
        // A recent 4 mi long run, so no week's long run is held for the next one's sake.
        val athlete = input(plan).copy(volumeCeiling = mi(7.0), athleteBasis = ProgressionBasis(mi(8.5), recentLongestRun = mi(4.0)))
        val cards = RulesEngine.analyse(athlete).filter { it.ruleId == RuleIds.rule(1) }

        assertEquals(3, cards.size)
        val flagged = cards[1]
        // 35% of 7.0 mi is 2.45 mi: the long run keeps 2.4 mi, which alone brings the week to 6.9 mi.
        assertEquals(mapOf(13L to 2.4), milesAfter(flagged))
        assertTrue(
            "The change below takes 1.6 mi off, bringing the week to 6.9 mi. First the long run is cut to 35% of the week. " +
                "After that, easy runs are cut, none below 2.0 mi, then the long run, then sessions." in flagged.reason,
            flagged.reason,
        )
        assertEquals(mapOf(1L to 2.0, 3L to 2.7), milesAfter(cards[0]))
        assertEquals(mapOf(21L to 2.0, 23L to 2.7), milesAfter(cards[2]))
        // The rule 2 card on week 2's long run is the week card's change, so it is not shown twice.
        assertTrue(RulesEngine.analyse(athlete).none { it.ruleId == RuleIds.rule(2) })
        val after = RulesEngine.analyse(athlete.copy(plan = applied(plan, cards)))
        assertTrue(after.none { it.ruleId == RuleIds.rule(1) || it.ruleId == RuleIds.rule(2) }, after.joinToString { it.reason })
    }

    @Test
    fun `cut runs that round under the limit leave no long-run share broken, as the long run gives more and the rest comes back`() {
        // 23.0 mi against 20.0 mi, 4 runs: cutting the easy runs alone would leave the 8 mi long run 40% of the week, so the
        // long run gives up whole tenths too and the easy runs get back what the week then no longer needs to lose, until
        // the week is exactly 20.0 mi and the long run exactly 35% of it (review COR-W1).
        val week = shareWeek(long = 8.0)
        for (calendar in listOf(true, false)) {
            val athlete = input(week).copy(volumeCeiling = mi(20.0))
            val card = weekCard(if (calendar) RulesEngine.analyseCalendar(athlete, withPlan = false) else RulesEngine.analyse(athlete))

            assertEquals(mapOf(1L to 3.5, 2L to 4.3, 3L to 5.2, 4L to 7.0), milesAfter(card), "$calendar")
            assertTrue(
                "Easy runs are cut first, none below 2.0 mi, then the long run, then sessions. The long run is cut alongside " +
                    "them to stay within 35% of the week." in card.reason,
                card.reason,
            )
            assertWeek(week, card, 20.0)
            val applied = athlete.copy(plan = applied(week, listOf(card)))
            val again = if (calendar) RulesEngine.analyseCalendar(applied, withPlan = false) else RulesEngine.analyse(applied)
            assertTrue(again.none { it.ruleId == RuleIds.rule(1) || it.ruleId == RuleIds.rule(2) }, "$calendar ${again.map { it.reason }}")
        }
    }

    @Test
    fun `an easy run at or below the floor is left alone, and easy runs share the cut down to 2 mi, the week on its limit`() {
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

        // 2.5 mi off 13.0 mi of easy running that can give it: about a fifth of each, in whole tenths.
        assertEquals(mapOf(2L to 3.2, 3L to 4.9, 4L to 2.4), milesAfter(card))
        assertWeek(week, card, 16.0)
        assertFigures(card, allowed = 16.0)
    }

    @Test
    fun `a week with no easy run cuts the long run to 2 mi, then the sessions, which keep their work and a mile of easy running`() {
        val session = {
            id: Long,
            day: Int,
            ->
            workout(id, day, listOf(wu.copy(distanceM = mi(1.5)), tRep(2.0), cd.copy(distanceM = mi(1.5))))
        }
        val week = plan(listOf(session(1, 1), session(2, 3), workout(3, 6, listOf(longMi(5.0)))))
        val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = mi(10.0)), withPlan = false))

        assertEquals(mapOf(1L to 4.0, 2L to 4.0, 3L to 2.0), milesAfter(card))
        card.weekEdits.filter { it.kind == WorkoutKind.QUALITY }.forEach { e ->
            val leaves = e.afterLeaves()
            assertEquals(mi(2.0), leaves.single { it.label == StepLabels.T }.distanceM)
            val easy = leaves.filter { it.intensity == StepIntensity.WARMUP || it.intensity == StepIntensity.COOLDOWN }
            assertEquals(listOf(mi(1.0), mi(1.0)), easy.map { checkNotNull(it.distanceM) })
        }
        assertWeek(week, card, 10.0)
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
        assertTrue(
            "None of its runs can be shortened. Its easy runs are at 2.0 mi or less, and its long runs and sessions have no " +
                "more easy running to cut. To fix it, drop a run or shorten a session yourself." in advice.reason,
            advice.reason,
        )

        // A 3 mi easy run gives its mile and stops at 2 mi; 2.0 mi of the week's 3.0 mi excess is left.
        val partly = plan(stuck.workouts.map { if (it.workout.id == 2L) workout(2, 2, listOf(easyMi(3.0))) else it.workout })
        val card = weekCard(RulesEngine.analyseCalendar(input(partly).copy(volumeCeiling = mi(5.0)), withPlan = false))
        assertEquals(mapOf(2L to 2.0), milesAfter(card))
        assertTrue("That still leaves 2.0 mi over. Its easy runs are at 2.0 mi or less" in card.reason, card.reason)
        assertFigures(card, allowed = 5.0)
    }

    @Test
    fun `a week whose runs are all past or races has nothing left to cut, and says so`() {
        val early = plan(example.workouts.mapIndexed { d, w -> workout(w.workout.id, d, checkNotNull(w.workout.doc).steps) })
        val card = weekCard(RulesEngine.analyseCalendar(input(early, today = START.plusDays(3)).copy(volumeCeiling = mi(7.0)), false))

        assertTrue("None of its runs can be shortened. No run is left to cut this week." in card.reason, card.reason)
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
        assertEquals(
            mapOf(1L to 3000.0, 2L to 3000.0, 3L to 9000.0),
            card.weekEdits.associate {
                it.workoutId to
                    Math.round(it.volumeAfter).toDouble()
            },
        )
        assertTrue("none below 3.0 km" in card.reason, card.reason)
        assertFigures(card, allowed = 15.0, unit = "km")
    }

    @Test
    fun `the week's longest run is never cut so short that a later week's run, within its per-run limit now, goes past it`() {
        // A 7.5 mi recent longest run allows 8.5 mi in week 1, whose 8.5 mi long run allows week 2's 9.0 mi. Week 1's own
        // 8.0 mi easy run is cut too, so it cannot stand in: the week's longest run must keep 8.0 mi (review COR-W3).
        val weeks =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(8.0))),
                    workout(2, 2, listOf(easyMi(2.0))),
                    workout(3, 6, listOf(longMi(8.5))),
                    workout(11, 7, listOf(easyMi(2.0))),
                    workout(12, 13, listOf(longMi(9.0))),
                ),
            )
        val athlete = input(weeks).copy(volumeCeiling = mi(12.5), athleteBasis = ProgressionBasis(mi(40.0), recentLongestRun = mi(7.5)))

        val card = weekCard(RulesEngine.analyse(athlete))

        assertEquals(mapOf(1L to 2.5, 3L to 8.0), milesAfter(card))
        val after = RulesEngine.analyse(athlete.copy(plan = applied(weeks, listOf(card))))
        assertTrue(after.none { "longer than" in it.reason }, after.joinToString { it.reason })
    }

    @Test
    fun `when only the length a later week steps up from holds the cut back, the card says so`() {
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

        assertEquals(mapOf(1L to 2.0), milesAfter(card))
        assertTrue(
            "That still leaves 1.0 mi over. Its easy runs are at 2.0 mi or less, and its longest run keeps the length a later " +
                "week's long run steps up from." in card.reason,
            card.reason,
        )
    }

    @Test
    fun `a dismissed week card no longer stands in for the rule 2 card on the long run it would cut`() {
        val plan = examples(3)
        val athlete = input(plan).copy(volumeCeiling = mi(7.0), athleteBasis = ProgressionBasis(mi(8.5), recentLongestRun = mi(4.0)))
        val week2 = RulesEngine.analyse(athlete).filter { it.ruleId == RuleIds.rule(1) }[1]

        val after = RulesEngine.analyse(athlete.copy(rejectedFingerprints = setOf(week2.fingerprint)))

        // Week 2's share is the problem rule 2 flags whatever rule 1 does: its card comes back (review COR-W5).
        assertTrue(after.none { it.fingerprint == week2.fingerprint })
        assertEquals(listOf(13L), after.filter { it.ruleId == RuleIds.rule(2) }.map { it.targetWorkoutId })
        // And on a calendar schedule, rule 2's own card on a long run over its share.
        val week = shareWeek(long = 10.0)
        val calendar = input(week).copy(volumeCeiling = mi(20.0))
        val card = weekCard(RulesEngine.analyseCalendar(calendar, withPlan = false))
        assertTrue(RulesEngine.analyseCalendar(calendar, withPlan = false).none { it.ruleId == RuleIds.rule(2) })
        val back = RulesEngine.analyseCalendar(calendar.copy(rejectedFingerprints = setOf(card.fingerprint)), withPlan = false)
        assertEquals(listOf(4L), back.filter { it.ruleId == RuleIds.rule(2) }.map { it.targetWorkoutId })
    }

    @Test
    fun `a plan's checks still report the long-run share a week card would also fix`() {
        val plan = examples(3)
        val basis = ProgressionBasis(mi(8.5), recentLongestRun = mi(4.0))

        val checks = RulesEngine.planChecks(plan, START.toKotlinLocalDate(), 5, mi(7.0), null, basis, PlanIntent.NONE)

        // Rule 2's check reads its own finding, not the consolidated list (review COR-W7).
        assertEquals(13L, checks.single { it.rule == Rule.R2 }.finding?.targetWorkoutId)
        assertTrue(checks.single { it.rule == Rule.R1 }.finding != null)
    }

    @Test
    fun `a dismissed week card comes back once any of its changes differs, and a dismissed single trim never hides it`() {
        val athlete = input(shareWeek(long = 8.0)).copy(volumeCeiling = mi(20.0))
        val card = weekCard(RulesEngine.analyseCalendar(athlete, withPlan = false))
        assertTrue(
            RulesEngine.analyseCalendar(athlete.copy(rejectedFingerprints = setOf(card.fingerprint)), false).none {
                it.ruleId ==
                    RuleIds.rule(1)
            },
        )

        // The same week total and limit, but two easy runs share their miles differently: the changes differ, so it is back.
        val moved = shareWeek(long = 8.0, easy = listOf(4.5, 4.5, 6.0))
        val back = weekCard(RulesEngine.analyseCalendar(athlete.copy(plan = moved, rejectedFingerprints = setOf(card.fingerprint)), false))
        assertTrue(back.fingerprint != card.fingerprint, back.fingerprint)

        // A trim dismissed before week cards, as one workout's rule 1 card, is keyed by its workout and never matches one.
        val oldTrims =
            card.weekEdits.map {
                fingerprint(
                    RuleIds.rule(1),
                    it.workoutId,
                    it.after.text,
                    listOf(mi(20.0).toString(), "23.0 mi"),
                )
            }
        assertEquals(card, weekCard(RulesEngine.analyseCalendar(athlete.copy(rejectedFingerprints = oldTrims.toSet()), false)))
    }

    /** A calendar-like week of [easy] runs on days 0, 2 and 4 and a [long] run on Sunday; ids 1–4. */
    private fun shareWeek(
        long: Double,
        easy: List<Double> = listOf(4.0, 5.0, 6.0),
    ): AnalysedPlan = plan(easy.mapIndexed { i, m -> workout(i + 1L, 2 * i, listOf(easyMi(m))) } + workout(4, 6, listOf(longMi(long))))

    @Test
    fun `a long run rule 2 flags that can't reach its share says so, and keeps its rule 2 card`() {
        // Week 2's long run is mostly a repeat block, which never shrinks: it stops at 3.0 mi, over 35% of the week.
        val blocked = listOf(longMi(1.0), RepeatBlock(3, listOf(easyMi(1.0))))
        val plan = plan(examples(3).workouts.map { if (it.workout.id == 13L) workout(13, it.workout.day, blocked) else it.workout })
        val athlete = input(plan).copy(volumeCeiling = mi(7.0), athleteBasis = ProgressionBasis(mi(8.5), recentLongestRun = mi(4.0)))

        val suggestions = RulesEngine.analyse(athlete)
        val card = suggestions.filter { it.ruleId == RuleIds.rule(1) }[1]

        assertEquals(mapOf(11L to 2.0, 13L to 3.0), milesAfter(card))
        assertTrue("First the long run is cut toward 35% of the week, but can't get there." in card.reason, card.reason)
        // Its rule 2 card still shows: the week card does not fix the share (review RR-2).
        assertTrue(suggestions.any { it.ruleId == RuleIds.rule(2) && "Sun 14 Mar" in it.currentValue.orEmpty() }, "$suggestions")
    }

    @Test
    fun `a week rule 2 excuses holds its long run to its share now, and says so when it cuts it for that`() {
        // 8 of 20 mi is 40%, the plan's exception: cutting 5 mi of easy running alone would leave it 53% of the week.
        val week = plan(listOf(workout(1, 0, listOf(easyMi(6.0))), workout(2, 2, listOf(easyMi(6.0))), workout(3, 6, listOf(longMi(8.0)))))

        val card = weekCard(RulesEngine.analyse(input(week).copy(volumeCeiling = mi(15.0))))

        assertEquals(mapOf(1L to 4.5, 2L to 4.5, 3L to 6.0), milesAfter(card))
        assertWeek(week, card, 15.0)
        assertTrue("The long run is cut alongside them to keep its share of the week no larger than now." in card.reason, card.reason)
        assertFigures(card, allowed = 15.0)
    }

    @Test
    fun `a calendar long run over both its single-run limit and its share is cut for both first, and the card says so`() {
        val week = shareWeek(long = 9.0, easy = listOf(4.0, 4.0, 4.0))
        val athlete = input(week).copy(volumeCeiling = mi(18.0), athleteBasis = ProgressionBasis(mi(30.0), recentLongestRun = mi(6.0)))

        val card = weekCard(RulesEngine.analyseCalendar(athlete, withPlan = false))

        assertEquals(6.3, milesAfter(card).getValue(4L))
        assertTrue(
            "First the long run is cut to 35% of the week, and runs over the single-run limit are cut to it. After that, easy " +
                "runs are cut, none below 2.0 mi, then the long run, then sessions." in card.reason,
            card.reason,
        )
        assertWeek(week, card, 18.0)
    }

    @Test
    fun `a plan week with a run it can't read says so when the rest can't take the cut`() {
        val unread = PlanWorkout(9, FOLDER_ID, 4, "Recovery Run", "Easy 30 minutes by feel.", null)
        val stuck =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(2.0))),
                    workout(2, 2, listOf(easyMi(2.0))),
                    unread,
                    workout(3, 6, listOf(RepeatBlock(3, listOf(easyMi(1.0))))),
                ),
            )

        val card = weekCard(RulesEngine.analyse(input(stuck).copy(volumeCeiling = mi(5.0))))

        assertTrue(
            "None of its runs can be shortened. Its easy runs are at 2.0 mi or less, and its long runs and sessions have no " +
                "more easy running to cut. 1 run can't be read or edited here." in card.reason,
            card.reason,
        )
    }

    @Test
    fun `on a calendar schedule a step's label decides its zone and its pace only an unlabelled one's`() {
        // An easy run at marathon pace, a session whose T step is at easy pace, one whose unlabelled tempo is at T pace,
        // and a long run: 17 mi against 9 mi.
        val tAtEasy = LeafStep(StepLabels.T, null, mi(2.0), DistanceUnit.MI, D_BANDS.e, StepIntensity.INTERVAL)
        val tempo = LeafStep("Tempo", null, mi(2.0), DistanceUnit.MI, D_BANDS.t, StepIntensity.ACTIVE)
        val workouts =
            listOf(
                workout(1, 0, listOf(easyMi(4.0).copy(pace = D_BANDS.m))),
                workout(2, 2, listOf(wu.copy(distanceM = mi(1.0)), tAtEasy, cd.copy(distanceM = mi(1.0)))),
                workout(3, 4, listOf(wu.copy(distanceM = mi(1.0)), tempo, cd.copy(distanceM = mi(1.0)))),
                workout(4, 6, listOf(longMi(5.0))),
            )
        val week =
            WorkoutClassifier.classifyCalendar(
                FolderSnapshot(FOLDER_ID, "Spring", START),
                workouts,
                DANIELS,
                D_BANDS,
                DistanceUnit.MI,
            )

        val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = mi(9.0)), withPlan = false))

        // The easy run is easy by its label at any pace, so it is trimmed as one; both sessions keep their 2 mi of work
        // and a mile of warm-up and cool-down, by its label in one and its pace in the other (review RR-1).
        assertEquals(WorkoutKind.EASY, week.workouts.single { it.workout.id == 1L }.kind)
        assertEquals(mapOf(1L to 2.0, 2L to 3.0, 3L to 3.0, 4L to 2.0), milesAfter(card))
        listOf(2L to StepLabels.T, 3L to "Tempo").forEach { (id, label) ->
            assertEquals(
                mi(2.0),
                card.weekEdits
                    .single { it.workoutId == id }
                    .afterLeaves()
                    .single { it.label == label }
                    .distanceM,
            )
        }
    }

    @Test
    fun `a calendar long run that can't reach its share says so, keeps its rule 2 card, and no second rule 1 card edits it`() {
        // The long run is mostly a 7 mi repeat block: cut to its 7 mi single-run limit, it can't get to 35% of the week.
        val long = listOf(longMi(1.5), RepeatBlock(7, listOf(easyMi(1.0))))
        val week = plan(listOf(4.0, 4.0, 4.0).mapIndexed { i, m -> workout(i + 1L, 2 * i, listOf(easyMi(m))) } + workout(4, 6, long))
        val athlete = input(week).copy(volumeCeiling = mi(18.0), athleteBasis = ProgressionBasis(mi(30.0), recentLongestRun = mi(6.0)))

        val suggestions = RulesEngine.analyseCalendar(athlete, withPlan = false)
        val card = weekCard(suggestions)

        assertEquals(mapOf(1L to 3.6, 2L to 3.7, 3L to 3.7, 4L to 7.0), milesAfter(card))
        assertTrue("The long run can't be cut far enough to stay within 35% of the week." in card.reason, card.reason)
        // Rule 2's card on it still shows; rule 1's own per-run cut of it does not, as the week card already makes it (RR2-2).
        assertTrue(suggestions.any { it.ruleId == RuleIds.rule(2) }, suggestions.joinToString { it.reason })
        assertEquals(listOf(card), suggestions.filter { it.ruleId == RuleIds.rule(1) })
        assertFigures(card, allowed = 18.0)
    }

    @Test
    fun `runs written in time, whose shown cuts round down, never leave the week shown above its limit`() {
        // 40 min easy runs at 9:00/mi are 4.44 mi each, shown 4.4; each cut keeps whole tenths of easy running, so a row's
        // shown cut can be under its real one. Over a range of long runs and limits the week is never shown above its
        // limit (review RR2-1).
        val nine = PaceBand(540.0, 540.0)
        val timed = LeafStep(StepLabels.EASY, 40 * 60, null, null, nine, StepIntensity.ACTIVE)
        for (tenths in 50..90) {
            val week = plan((0..2).map { workout(it + 1L, 2 * it, listOf(timed)) } + workout(5, 6, listOf(longMi(tenths / 10.0))))
            for (over in listOf(1.0, 2.0, 3.0)) {
                val allowed = Math.round(week.weekVolume(0) / mi(1.0) * 10) / 10.0 - over
                val card = weekCard(RulesEngine.analyseCalendar(input(week).copy(volumeCeiling = mi(allowed)), withPlan = false))
                // A long run cut to its share may take the week further under; never over.
                assertFigures(card, allowed = allowed, atLimit = false)
            }
        }
    }

    /** The week of [plan] with [card]'s changes made is [miles] long. */
    private fun assertWeek(
        plan: AnalysedPlan,
        card: Suggestion,
        miles: Double,
    ) = assertEquals(
        miles,
        round(
            applied(plan, listOf(card)).weekVolume(
                card.weekEdits.first().let { e ->
                    plan.workouts.single { it.workout.id == e.workoutId }.weekIndex
                },
            ) /
                mi(1.0),
        ),
    )

    /**
     * The card's figures add up as shown: the week scheduled, less the cuts its rows show, is the week it says it comes
     * to, and that, less any excess it says is left, is never over [allowed] and, [atLimit], under it only within rounding;
     * each row's cut is its before less its after.
     */
    private fun assertFigures(
        card: Suggestion,
        allowed: Double,
        unit: String = "mi",
        atLimit: Boolean = true,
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
        // Never above the limit as shown; under it by the last tenth taken and each row's rounding at most.
        val under = 0.1 + 0.05 * card.planDiff.size + 1e-9
        val lowest = if (atLimit) allowed - under else 0.0
        if (left > 0.0) assertEquals(allowed, after - left, 1e-9, reason) else assertTrue(after in lowest..allowed + 1e-9, reason)
        val rows = card.planDiff.sumOf { Regex("""\(−$n""").find(checkNotNull(it.proposed))!!.groupValues[1].toDouble() }
        assertEquals(cut, rows, 1e-9, "${card.planDiff}")
        card.planDiff.forEach { row ->
            val now = Regex(n).find(row.now)!!.groupValues[1].toDouble()
            val (to, by) = Regex("""$n \(−$n""").find(checkNotNull(row.proposed))!!.destructured
            assertEquals(now - to.toDouble(), by.toDouble(), 1e-9, "$row")
        }
    }

    /** [plan] with [cards]' changes made: each edited workout's steps its after steps. */
    private fun applied(
        plan: AnalysedPlan,
        cards: List<Suggestion>,
    ): AnalysedPlan {
        val after = cards.flatMap { it.weekEdits }.associate { it.workoutId to checkNotNull(it.after.steps) }
        return plan(plan.workouts.map { w -> after[w.workout.id]?.let { workout(w.workout.id, w.workout.day, it) } ?: w.workout })
    }

    private fun kmWorkout(
        id: Long,
        day: Int,
        steps: List<StepNode>,
    ) = PlanWorkout(id, FOLDER_ID, day, "Run $id", WorkoutEncoder.encode(steps, DistanceUnit.KM), WorkoutDoc(steps))
}
