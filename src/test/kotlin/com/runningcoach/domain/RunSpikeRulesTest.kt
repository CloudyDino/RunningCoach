package com.runningcoach.domain

import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.easyMi
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.longMi
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.session
import com.runningcoach.domain.RuleFixtures.tRep
import com.runningcoach.domain.RuleFixtures.workout
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RunSpikeRulesTest {
    private val priorDate = START.minusDays(1).toKotlinLocalDate()
    private val fiveMileHistory = listOf(RunVolume(priorDate, 5 * METERS_PER_MILE))

    @Test
    fun `accept trims a spike and redistributes its excess to an easy run within limits`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(longMi(8.0))),
                ),
            )
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 100 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 5,
            )

        val suggestions = RulesEngine.analyse(input)
        val card = suggestions.single { it.ruleId == RuleIds.rule(9) }

        assertEquals(SuggestionAction.TrimWeek, card.action)
        assertTrue(card.writable)
        assertEquals(1, suggestions.count { it.ruleId == RuleIds.rule(9) })
        assertEquals(0, suggestions.count { it.ruleId == RuleIds.rule(1) }, "no duplicate per-run card")
        assertEquals(setOf(1L, 5L), card.weekEdits.map { it.workoutId }.toSet())
        val long = card.weekEdits.single { it.workoutId == 5L }
        val easy = card.weekEdits.single { it.workoutId == 1L }
        assertEquals(6.0 * METERS_PER_MILE, long.volumeAfter, 0.11 * METERS_PER_MILE)
        assertTrue(easy.cut < 0.0, "easy run should receive the long-run excess")
        assertTrue(easy.volumeAfter > 4 * METERS_PER_MILE)
        assertEquals(0.0, card.weekEdits.sumOf { it.cut }, 0.11 * METERS_PER_MILE)
        // Accepted, every run of the week keeps the guard and none passes the trimmed long run.
        val after =
            plan.workouts.map { run ->
                RunVolume(
                    run.date,
                    card.weekEdits.singleOrNull { it.workoutId == run.workout.id }?.volumeAfter ?: run.volume,
                )
            }
        assertTrue(RunSpikeGuard.keeps(after, fiveMileHistory), "$after")
        assertTrue(after.all { it.volume <= long.volumeAfter + 1e-6 }, "$after")
    }

    @Test
    fun `a rule 1 week card changing the spiking run stands in for the rule 9 card until dismissed`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(longMi(8.0))),
                ),
            )
        // 24 mi against a 10 mi current volume: rule 1's week card cuts the week, the 8 mi long run among it.
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 10 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 5,
            )

        val suggestions = RulesEngine.analyse(input)
        val weekCard = suggestions.single { it.ruleId == RuleIds.rule(1) && it.weekEdits.isNotEmpty() }

        assertTrue(weekCard.weekEdits.any { it.workoutId == 5L }, "${weekCard.weekEdits}")
        assertTrue(suggestions.none { it.ruleId == RuleIds.rule(9) }, "no second card changes the same runs")
        val dismissed = RulesEngine.analyse(input.copy(rejectedFingerprints = setOf(weekCard.fingerprint)))
        assertEquals(SuggestionAction.TrimWeek, dismissed.single { it.ruleId == RuleIds.rule(9) }.action)
    }

    @Test
    fun `an easy run with strides takes the excess measured with its strides, so the week keeps its volume`() {
        val strides =
            RepeatBlock(
                6,
                listOf(
                    LeafStep(StepLabels.STRIDES, 20, null, null, D_BANDS.r, StepIntensity.ACTIVE),
                    LeafStep(StepLabels.WALK_BACK, 60, null, null, D_BANDS.rest, StepIntensity.REST),
                ),
            )
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0), strides)),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(longMi(8.0))),
                ),
            )
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 100 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 5,
            )

        val card = RulesEngine.analyse(input).single { it.ruleId == RuleIds.rule(9) }
        // Accepted as written: each edited workout's steps, read back as the analysis reads them.
        val written =
            plan(
                plan.workouts.map { run ->
                    val edit = card.weekEdits.singleOrNull { it.workoutId == run.workout.id }
                    edit?.let { workout(run.workout.id, run.workout.day, checkNotNull(it.after.steps)) } ?: run.workout
                },
            )

        assertTrue(card.weekEdits.any { it.workoutId == 1L && it.cut < 0.0 }, "${card.weekEdits}")
        assertEquals(plan.workouts.sumOf { it.volume }, written.workouts.sumOf { it.volume }, 0.11 * METERS_PER_MILE)
        card.weekEdits.forEach { edit ->
            assertEquals(edit.volumeAfter, written.workouts.single { it.workout.id == edit.workoutId }.volume, 1e-6, "$edit")
        }
        assertTrue(RunSpikeGuard.keeps(written.workouts.map { RunVolume(it.date, it.volume) }, fiveMileHistory))
    }

    @Test
    fun `an accepted spike card leaves its week within the guard and raises no card in a later week`() {
        // Mon's 8 mi easy run is over 1.3 times the 5 mi run before the plan; trimmed to 6.5 mi, it sets Fri's limit at
        // 8.45 mi, so Fri's 11 mi long run is cut to that, not to the 10.4 mi the untrimmed 8 mi would allow.
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(8.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(longMi(11.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(easyMi(4.0))),
                    workout(6, 7, listOf(easyMi(4.0))),
                    workout(7, 9, listOf(easyMi(4.0))),
                    workout(8, 11, listOf(longMi(10.0))),
                    workout(9, 12, listOf(easyMi(4.0))),
                    workout(10, 13, listOf(easyMi(4.0))),
                ),
            )
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 100 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 5,
            )
        val cards = { p: AnalysedPlan -> RulesEngine.analyse(input.copy(plan = p)).filter { it.ruleId == RuleIds.rule(9) } }
        val week = { s: Suggestion -> (s.weekEdits.firstOrNull()?.date ?: s.targetDate)?.let(::mondayOnOrBefore) }
        val card = cards(plan).single { it.weekEdits.any { edit -> edit.workoutId == 1L } }
        assertTrue(card.weekEdits.single { it.workoutId == 3L }.volumeAfter <= 8.45 * METERS_PER_MILE + 1e-6, "${card.weekEdits}")

        val accepted =
            plan(
                plan.workouts.map { run ->
                    card.weekEdits
                        .singleOrNull {
                            it.workoutId == run.workout.id
                        }?.let { workout(run.workout.id, run.workout.day, checkNotNull(it.after.steps)) }
                        ?: run.workout
                },
            )

        assertEquals(null, RunSpikeGuard.firstOver(accepted.week(0).map { RunVolume(it.date, it.volume) }, fiveMileHistory))
        val laterBefore = cards(plan).filter { it !== card }.map(week).toSet()
        val laterAfter = cards(accepted).map(week).toSet()
        assertTrue(laterBefore.containsAll(laterAfter), "before $laterBefore, after $laterAfter")
    }

    @Test
    fun `a spike card whose trimmed run can't be rewritten has no Accept, so it never writes the additions alone`() {
        // The long run's blank description can't be rewritten exactly; the easy runs taking its cut could be.
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(longMi(8.0))).copy(description = "  "),
                ),
            )
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 100 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 5,
            )

        val card = RulesEngine.analyse(input).single { it.ruleId == RuleIds.rule(9) }

        assertFalse(card.weekEdits.single { it.workoutId == 5L }.writable)
        assertTrue(card.weekEdits.any { it.workoutId != 5L && it.writable }, "${card.weekEdits}")
        assertFalse(card.writable)
        assertTrue(card.notes.any { "make every change in the table yourself" in it }, "${card.notes}")
        assertTrue(card.notes.none { "short of the full cut" in it }, "${card.notes}")
    }

    @Test
    fun `a Post-race plan's run over the guard gets a rule 9 card and fails its Checks row, as the verifier fails it`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 6, listOf(longMi(8.0))),
                ),
            )
        val postRace = PlanIntent(planType = PlanType.POST_RACE)
        val basis =
            ProgressionBasis(currentVolume = 100 * METERS_PER_MILE, recentLongestRun = 5 * METERS_PER_MILE, recentRuns = fiveMileHistory)
        val input = input(plan).copy(athleteBasis = basis, planBasis = basis, planIntent = postRace, runsPerWeek = 4)

        assertEquals(1, RulesEngine.analyse(input).count { it.ruleId == RuleIds.rule(9) })
        val row = RulesEngine.planChecks(plan, input.today, 4, null, null, basis, postRace).single { it.rule == Rule.R9 }
        assertNotNull(row.finding)
        assertTrue(
            PlanVerifier.preWrite(plan, null, postRace, input.today, fiveMileHistory).failing.any { it.name == CheckNames.RUN_SPIKES },
        )
    }

    @Test
    fun `a run only advised on is judged as written, so a later run within its limit gets no card`() {
        // Monday's 8 mi is over 1.3 times the 5 mi run before the plan, but no easy run that week can take its cut: advice
        // only (Wednesday's session takes none). As written it sets next Tuesday's limit at 10.4 mi, so the 10 mi long
        // run is within it, as the verifier reads it; judged as if Monday were cut to 6.5 mi, it would be over 8.45 mi.
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(8.0))),
                    workout(5, 2, session(4, tRep(1.0))),
                    workout(2, 8, listOf(longMi(10.0))),
                    workout(3, 10, listOf(easyMi(4.0))),
                    workout(4, 12, listOf(easyMi(4.0))),
                ),
            )
        val input =
            input(plan).copy(
                athleteBasis =
                    ProgressionBasis(
                        currentVolume = 100 * METERS_PER_MILE,
                        recentLongestRun = 5 * METERS_PER_MILE,
                        recentRuns = fiveMileHistory,
                    ),
                runsPerWeek = 3,
            )

        val spikes = RulesEngine.analyse(input).filter { it.ruleId == RuleIds.rule(9) }

        val advice = spikes.single()
        assertTrue(advice.reason.startsWith("Run 1 on"), advice.reason)
        assertFalse(advice.writable)
        val verified = PlanVerifier.preWrite(plan, null, PlanIntent.NONE, input.today, fiveMileHistory)
        assertTrue(
            verified.checks
                .single { it.name == CheckNames.RUN_SPIKES }
                .detail
                .contains("Run 2")
                .not(),
        )
    }

    @Test
    fun `quality-session spike is advisory and has no accept action`() {
        val plan = plan(listOf(workout(1, 0, session(1, tRep(2.0)))))
        val input =
            input(plan).copy(
                athleteBasis = ProgressionBasis(recentRuns = listOf(RunVolume(priorDate, 2 * METERS_PER_MILE))),
            )

        val spike = RulesEngine.analyse(input).single { it.ruleId == RuleIds.rule(9) }

        assertFalse(spike.writable)
        assertEquals(null, spike.action)
        assertTrue(spike.reason.contains("Quality sessions and races are advisory only"))
    }

    @Test
    fun `a spike with no receiving easy run is advisory without Accept`() {
        val plan = plan(listOf(workout(1, 2, listOf(longMi(8.0)))))
        val input = input(plan).copy(athleteBasis = ProgressionBasis(recentRuns = fiveMileHistory))

        val spike = RulesEngine.analyse(input).single { it.ruleId == RuleIds.rule(9) }

        assertFalse(spike.writable)
        assertEquals(null, spike.action)
        assertTrue(spike.reason.contains("No other easy run"))
    }

    @Test
    fun `loose calendar spikes use the existing writable week-card action`() {
        val plan =
            plan(
                listOf(
                    workout(1, 0, listOf(easyMi(4.0))),
                    workout(2, 2, listOf(easyMi(4.0))),
                    workout(3, 4, listOf(easyMi(4.0))),
                    workout(4, 5, listOf(easyMi(4.0))),
                    workout(5, 6, listOf(longMi(8.0))),
                ),
            )
        val input = input(plan).copy(athleteBasis = ProgressionBasis(recentRuns = fiveMileHistory), runsPerWeek = 5)

        val card = RulesEngine.analyseCalendar(input, withPlan = false).single { it.ruleId == RuleIds.rule(9) }

        assertTrue(card.calendarWorkout)
        assertEquals(SuggestionAction.TrimWeek, card.action)
        assertTrue(card.writable)
        assertTrue(card.weekEdits.any { it.cut < 0.0 })
    }

    @Test
    fun `race spike is advisory and PlanVerifier reports it as information`() {
        val raceDate = START.plusDays(2)
        val race =
            workout(
                1,
                2,
                listOf(LeafStep(StepLabels.RACE, null, 8 * METERS_PER_MILE, DistanceUnit.MI, D_BANDS.t, StepIntensity.INTERVAL)),
                "Race 8 mi",
            )
        val plan = RuleFixtures.plan(listOf(race), raceDate = raceDate)
        val input = input(plan).copy(athleteBasis = ProgressionBasis(recentRuns = fiveMileHistory))

        val spike = RulesEngine.analyse(input).single { it.ruleId == RuleIds.rule(9) }
        val report =
            PlanVerifier.verify(
                VerificationInput(
                    folder = plan.folder,
                    workouts = plan.workouts.map { it.workout },
                    expectedWorkoutCount = plan.workouts.size,
                    method = plan.method,
                    appliedPlan = null,
                    requestedStartDate = plan.requestedStartDate,
                    raceDate = raceDate.toKotlinLocalDate(),
                    futureEvents = null,
                    today = START.toKotlinLocalDate(),
                    scope = VerificationScope.AfterCreate,
                    runHistory = fiveMileHistory,
                ),
            )

        assertFalse(spike.writable)
        assertEquals(null, spike.action)
        assertEquals(CheckStatus.INFO, report.checks.single { it.name == CheckNames.RUN_SPIKES }.status)
    }

    @Test
    fun `checks card and plan verifier both flag a spike`() {
        val plan = plan(listOf(workout(1, 0, listOf(easyMi(4.0))), workout(2, 2, listOf(longMi(8.0)))))
        val input =
            input(plan).copy(
                athleteBasis = ProgressionBasis(recentRuns = fiveMileHistory),
                planBasis = ProgressionBasis(recentRuns = fiveMileHistory),
            )
        val findings =
            RulesEngine.planChecks(
                plan,
                START.toKotlinLocalDate(),
                runsPerWeek = 2,
                ceiling = null,
                raceDate = null,
                basis = input.athleteBasis,
                intent = PlanIntent.NONE,
            )

        assertNotNull(findings.single { it.name == Rule.R9.checkName }.finding)
        val report =
            PlanVerifier.verify(
                VerificationInput(
                    folder = plan.folder,
                    workouts = plan.workouts.map { it.workout },
                    expectedWorkoutCount = plan.workouts.size,
                    method = plan.method,
                    appliedPlan = null,
                    requestedStartDate = plan.requestedStartDate,
                    raceDate = null,
                    futureEvents = null,
                    today = START.toKotlinLocalDate(),
                    scope = VerificationScope.AfterCreate,
                    runHistory = fiveMileHistory,
                ),
            )

        assertEquals(CheckStatus.FAIL, report.checks.single { it.name == CheckNames.RUN_SPIKES }.status)
    }
}
