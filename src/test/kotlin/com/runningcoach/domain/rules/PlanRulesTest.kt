package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.RepeatBlock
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
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.ZonePoint
import com.runningcoach.domain.formatPace
import com.runningcoach.domain.hasLabel
import com.runningcoach.domain.midSecPerMi
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.time.Duration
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

    @Test
    fun `over the ceiling, future easy runs shrink proportionally to it, none below the minimum, others untouched (AC 45)`() {
        val race = LeafStep(StepLabels.RACE, null, 5000.0, DistanceUnit.KM, D_BANDS.t, StepIntensity.INTERVAL)
        val daniels =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(6.0))),
                    workout(2, 1, session(2, tRep())),
                    workout(3, 2, listOf(easyMi(3.0))),
                    workout(5, 5, listOf(race), "Race 5K"),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val ceiling = daniels.weekVolume(0) - mi(3.0)
        val cuts = analyse(input(daniels).copy(volumeCeiling = ceiling), RuleIds.rule(1))

        assertEquals(listOf(1L, 3L), cuts.map { it.targetWorkoutId })
        val (six, three) = cuts.map(::distance)
        assertEquals(2.0, six / three, 1e-9)
        assertEquals(ceiling, daniels.weekVolume(0) - mi(9.0) + six + three, 1e-6)
        assertTrue(three >= DANIELS.easyRunMinimum)

        // Singles: the 25 min run stops at the 20 min minimum and the 60 min run takes the rest of the 30 min cut.
        val singles =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMin(25))),
                    workout(2, 2, listOf(easyMin(60))),
                    workout(3, 6, listOf(easyMin(60, StepLabels.LONG))),
                ),
                SINGLES,
            )
        val singlesCuts = analyse(input(singles).copy(volumeCeiling = 115.0 * 60), RuleIds.rule(1))
        assertEquals(SINGLES.easyRunMinimum.toInt(), afterLeaves(singlesCuts[0]).single().durationSec)
        assertEquals(35 * 60, afterLeaves(singlesCuts[1]).single().durationSec)
        assertEquals(listOf(1L, 2L), singlesCuts.map { it.targetWorkoutId })
    }

    @Test
    fun `when the minimum stops the cut short, rule 1 adds one advisory naming the excess left (AC 46)`() {
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(2.0))), workout(2, 2, listOf(easyMi(2.0))), workout(3, 6, listOf(longMi(8.0)))))
        val rule1 = analyse(input(plan).copy(volumeCeiling = mi(8.0)), RuleIds.rule(1))

        assertEquals(listOf(1L, 2L, null), rule1.map { it.targetWorkoutId })
        rule1.take(2).forEach { assertEquals(DANIELS.easyRunMinimum, distance(it), 1e-6) }
        val advisory = rule1.last()
        assertTrue("2.0 mi" in advisory.reason, advisory.reason)
        assertNotNull(advisory.currentValue)
        assertNotNull(advisory.proposedValue)
    }

    @Test
    fun `rule 1 cuts only what runs can give, the rest from other runs, then the leftover, and advisories of equal weeks differ (AC 46)`() {
        // Run 1 can give only its 1 mi top-level step (repeat blocks keep their size), so run 2 takes the rest.
        fun week(
            run1: List<StepNode>,
            run2Miles: Double,
        ) = plan(listOf(workout(1, 0, run1), workout(2, 2, listOf(easyMi(run2Miles))), workout(3, 6, listOf(longMi(8.0)))))
        val blockedReps = RepeatBlock(2, listOf(easyMi(2.5)))
        val partly = analyse(input(week(listOf(easyMi(1.0), blockedReps), 6.0)).copy(volumeCeiling = mi(16.0)), RuleIds.rule(1))

        assertEquals(listOf(1L, 2L), partly.map { it.targetWorkoutId })
        // Its whole easy step goes, rather than staying as a 0 mi step.
        assertEquals(listOf<StepNode>(blockedReps), partly[0].after?.steps)
        assertEquals(mi(3.0), distance(partly[1]), 1e-6)

        // Fully blocked run 1 and a 2 mi run 2 that stops at the 1 mi minimum: 1 mi of the 2 mi excess is left.
        val stuck = analyse(input(week(listOf(blockedReps), 2.0)).copy(volumeCeiling = mi(13.0)), RuleIds.rule(1))
        assertEquals(listOf(2L, null), stuck.map { it.targetWorkoutId })
        assertTrue("stays 1.0 mi over" in stuck.last().reason, stuck.last().reason)

        val twoWeeks =
            plan(
                listOf(0, 7).flatMap { d ->
                    listOf(
                        workout(d + 1L, d, listOf(easyMi(2.0))),
                        workout(d + 2L, d + 2, listOf(easyMi(2.0))),
                        workout(d + 3L, d + 6, listOf(longMi(8.0))),
                    )
                },
            )
        val advisories = analyse(input(twoWeeks).copy(volumeCeiling = mi(8.0)), RuleIds.rule(1)).filter { it.targetWorkoutId == null }
        assertEquals(2, advisories.map { it.fingerprint }.toSet().size)
    }

    @Test
    fun `a week exactly at the ceiling, or no ceiling, gives no rule 1 suggestion (AC 47)`() {
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(5.0))), workout(2, 2, listOf(easyMi(5.0))), workout(3, 6, listOf(longMi(5.0)))))

        assertTrue(analyse(input(plan).copy(volumeCeiling = plan.weekVolume(0)), RuleIds.rule(1)).isEmpty())
        assertTrue(analyse(input(plan), RuleIds.rule(1)).isEmpty())
    }

    @Test
    fun `rule 2 shortens long runs in flagged future weeks to cap x rest over 1 - cap (AC 48)`() {
        val cap = DANIELS.longRunMaxShare
        val target = cap * mi(6.0) / (1 - cap)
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
        assertTrue(START.plusDays(13).toString() in flagged.reason, flagged.reason)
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
            assertTrue(START.plusDays(1).toString() in s.reason, s.reason)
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
        val result = RulesEngine.analyse(input(plan).copy(raceDate = START.plusDays(14)))

        assertTrue(result.none { it.ruleId in qualityRules }, result.toString())
    }

    @Test
    fun `I work in the 3 weeks before race week is re-paced to the plan's T pace (AC 56)`() {
        val sessions = listOf(workout(1, 2, session(3, iRep())), workout(2, 9, session(3, iRep())), workout(3, 29, session(3, iRep())))
        val plan = plan(sessions + workout(4, 4, session(2, tRep())))
        val rule4 = analyse(input(plan).copy(raceDate = START.plusDays(28)), RuleIds.rule(4))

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
        val rule4 = analyse(input(plan(sessions)).copy(raceDate = START.plusDays(28)), RuleIds.rule(4))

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
                ).copy(raceDate = raceDate),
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
}
