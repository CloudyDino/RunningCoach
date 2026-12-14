package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.DayOfWeek
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The plan preview's rule checks (SPEC AC 115): which rules judge a plan's shape, per method, and their verdicts. */
class PlanChecksTest {
    private fun method(name: String): TrainingMethod = if (name == "DANIELS") DanielsMethod() else SinglesMethod()

    /** A generated plan of [method] for [raceDistanceM] from 30 miles a week at the default ceiling, the safe-ramp peak. */
    private fun planAtDefault(
        method: TrainingMethod,
        raceDistanceM: Double,
        weeks: Int = 16,
    ): GeneratedPlan {
        val request = PlanFixtures.requestAtMiles(method, miles = 30, weeks = weeks, runsPerWeek = 5, raceDistanceM = raceDistanceM)
        return PlanFixtures.planAt(request, assertNotNull(PlanRequestValidator.defaultCeiling(request)))
    }

    @ParameterizedTest
    @CsvSource(
        "DANIELS, 10000.0, 12",
        "DANIELS, 21097.5, 16",
        "DANIELS, 42195.0, 18",
        "SINGLES, 10000.0, 12",
        "SINGLES, 21097.5, 16",
        "SINGLES, 42195.0, 18",
    )
    fun `AC 115 a generated plan at the default ceiling passes every plan-shape rule that applies to its method`(
        methodName: String,
        raceDistanceM: Double,
        weeks: Int,
    ) {
        val plan = planAtDefault(method(methodName), raceDistanceM, weeks)

        val checks = RulesEngine.planChecks(plan, PlanFixtures.TODAY.toKotlinLocalDate())

        assertTrue(checks.isNotEmpty())
        assertTrue(
            checks.all { it.finding == null },
            checks.filter { it.finding != null }.joinToString { "${it.rule}: ${it.finding?.reason}" },
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 115 Daniels plans are checked by rules 1 to 6 and 9, Singles plans by the rules that hold for them, in display order`(
        methodName: String,
    ) {
        val plan = planAtDefault(method(methodName), HALF_MARATHON_M)

        val rules = RulesEngine.planChecks(plan, PlanFixtures.TODAY.toKotlinLocalDate()).map { it.rule }

        // Rule 9, the single-run spike guard, is a volume rule, so its row follows rule 1's.
        val expected =
            if (methodName == "DANIELS") {
                listOf(Rule.R1, Rule.R9, Rule.R2, Rule.R3, Rule.R4, Rule.R5, Rule.R6)
            } else {
                listOf(Rule.R1, Rule.R9, Rule.R2, Rule.R3, Rule.R6)
            }
        assertEquals(expected, rules)
        assertTrue(rules.all { it.checkName != null && it.appliesTo(plan.spec.method.id) })
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 115 a session over its quality cap fails that row with the engine's reason, and only that row`(methodName: String) {
        val plan = planAtDefault(method(methodName), HALF_MARATHON_M)
        val unit = plan.spec.method.volumeUnit
        // A build-week session with its work reps doubled; an easy run of its week gives up the added volume, so the
        // week, its long run share and the build stay as generated.
        val session = plan.workouts.first { it.kind == WorkoutKind.QUALITY && it.weekIndex >= 2 }
        val repeats = session.steps.filterIsInstance<RepeatBlock>()
        val added = repeats.sumOf { block -> block.reps * block.steps.filter(::isWork).sumOf { it.volume(unit) } }
        val easy = plan.workouts.first { it.kind == WorkoutKind.EASY && it.weekIndex == session.weekIndex }
        val heavier =
            plan.copy(
                workouts =
                    plan.workouts.map { w ->
                        when {
                            w === session ->
                                w.copy(
                                    steps = w.steps.map { if (it is RepeatBlock) it.copy(steps = it.steps.map(::doubled)) else it },
                                )
                            w === easy -> w.copy(steps = w.steps.map { if (it is LeafStep) shortenedBy(it, added, unit) else it })
                            else -> w
                        }
                    },
            )

        val checks = RulesEngine.planChecks(heavier, PlanFixtures.TODAY.toKotlinLocalDate())

        val failing = checks.filter { it.finding != null }
        assertEquals(listOf(Rule.R3), failing.map { it.rule }, failing.joinToString { "${it.rule}: ${it.finding?.reason}" })
        assertTrue("cap" in assertNotNull(failing.single().finding).reason)
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 180 rule 1 holds the week after an intended down week to no rise`(methodName: String) {
        val plan = planAtDefault(method(methodName), HALF_MARATHON_M)
        val unit = plan.spec.method.volumeUnit
        // Full week 2, held at full week 1's level, lengthened past rule 1's tolerance with every run within the per-run guard.
        val week = plan.spec.weekIndex(2)
        val raised = lengthenedEasyRun(plan, week, 3 * ProgressionRule.roundingTolerance(unit))

        val flagged = RulesEngine.planChecks(raised, PlanFixtures.TODAY.toKotlinLocalDate()).filter { it.finding != null }.map { it.rule }
        val intended = raised.copy(intent = raised.intent.copy(downWeekIndexes = setOf(week - 1)))
        val exempt = RulesEngine.planChecks(intended, PlanFixtures.TODAY.toKotlinLocalDate()).filter { it.finding != null }.map { it.rule }

        assertEquals(listOf(Rule.R1), flagged)
        assertEquals(emptyList(), exempt)
    }

    @Test
    fun `AC 181 rule 5 leaves a taper week holding an away day out of the fall after the peak`() {
        // Under no effective ceiling, so race week's lengthened training with the half stays clear of rule 1.
        val request = PlanFixtures.requestAtMiles(DanielsMethod(), miles = 30, weeks = 16, runsPerWeek = 5, raceDistanceM = HALF_MARATHON_M)
        val plan = PlanFixtures.planAt(request, PlanFixtures.GENEROUS_CEILING)
        val peak = plan.weekVolume(plan.spec.peakWeekIndex)

        // Race week is judged by its training, the race left out.
        fun training(
            p: GeneratedPlan,
            w: Int,
        ) = p.workouts.filter { it.weekIndex == w && it.kind != WorkoutKind.RACE }.sumOf { it.volume }
        // Race week's training raised above the half's taper week F-1, still under the peak, spread over its easy runs so
        // none passes the per-run guard (rule 1): race week's share counts the half, so its runs are short.
        val week = plan.spec.peakWeekIndex + 2
        val day =
            plan.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(week.toLong())
        val easy = plan.workouts.filter { it.weekIndex == week && it.kind == WorkoutKind.EASY }
        val raise = training(plan, week - 1) - training(plan, week) + 0.05 * peak
        val raised = easy.fold(plan) { p, run -> PlanFixtures.withRun(p, run.date.toJavaLocalDate(), run.volume + raise / easy.size) }
        val away = DateStretch(day, day)

        val flagged = RulesEngine.planChecks(raised, PlanFixtures.TODAY.toKotlinLocalDate()).filter { it.finding != null }.map { it.rule }
        val intended = raised.copy(intent = raised.intent.copy(awayStretches = listOf(away)))
        val exempt = RulesEngine.planChecks(intended, PlanFixtures.TODAY.toKotlinLocalDate()).filter { it.finding != null }.map { it.rule }

        assertTrue(training(raised, week) < peak, "${training(raised, week)} under $peak")
        assertEquals(listOf(Rule.R5), flagged)
        assertEquals(emptyList(), exempt)
    }

    @Test
    fun `rule 5's check names how many weeks out each race distance peaks, and a plan stating no taper 3 (TEST-4)`() {
        val plan = { distance: Double, raceDay: DayOfWeek ->
            val request =
                PlanFixtures.request(
                    DanielsMethod(),
                    raceDistanceM = distance,
                    raceDay = raceDay,
                    currentVolume = PlanFixtures.athleteVolume(DanielsMethod()),
                    recentLongestRun = PlanFixtures.athleteLongestRun(DanielsMethod()),
                )
            PlanFixtures.planAt(request, PlanFixtures.GENEROUS_CEILING)
        }
        val name = { p: GeneratedPlan ->
            RulesEngine.planChecks(p, PlanFixtures.TODAY.toKotlinLocalDate()).single { it.rule == Rule.R5 }.name
        }
        val saturday = DayOfWeek.SATURDAY
        val tenK = plan(TEN_K_M, saturday)

        assertEquals("Volume peaks 1 week out, then falls every week", name(plan(FIVE_K_M, saturday)))
        assertEquals("Volume peaks 1 week out, then falls every week", name(tenK))
        // A Wednesday 10K's taper windows reach the week before race week, which joins its taper.
        assertEquals("Volume peaks 2 weeks out, then falls every week", name(plan(TEN_K_M, DayOfWeek.WEDNESDAY)))
        assertEquals("Volume peaks 2 weeks out, then falls every week", name(plan(HALF_MARATHON_M, saturday)))
        assertEquals("Volume peaks 3 weeks out, then falls every week", name(plan(MARATHON_M, saturday)))
        assertEquals("Volume peaks 3 weeks out, then falls every week", name(tenK.copy(intent = tenK.intent.copy(taperWeeks = null))))
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 180 rule 1's walk counts an intended week toward its level's hold and judges the week after from that level`(
        methodName: String,
    ) {
        val plan = planAtDefault(method(methodName), HALF_MARATHON_M)
        val spec = plan.spec
        val tolerance = ProgressionRule.roundingTolerance(spec.method.volumeUnit)
        val volumes = (0 until spec.weeks).map(plan::weekVolume)
        // The last week holding a level the plan rose to, whose next week rises: that rise is allowed only once this
        // week completes the hold. (The first level is the athlete's current volume, held before the plan starts.)
        val week =
            (spec.weekIndex(2) until spec.peakWeekIndex).first {
                volumes[it] > volumes[spec.weekIndex(1)] + tolerance &&
                    volumes[it] <= volumes[it - 1] + tolerance &&
                    volumes[it + 1] > volumes[it] + tolerance
            }
        val raised = lengthenedEasyRun(plan, week, 3 * tolerance)
        val day = spec.folderStart.toJavaLocalDate().plusWeeks(week.toLong())
        val intended = raised.copy(intent = PlanIntent(awayStretches = listOf(DateStretch(day, day))))

        assertEquals(emptyList(), walkedRule1(plan), "the walk takes the plan as generated")
        assertTrue(walkedRule1(raised).isNotEmpty(), "the raised hold week is judged")
        assertEquals(emptyList(), walkedRule1(intended), "an intended week is not judged and still counts toward the hold")
    }

    @Test
    fun `AC 181 rule 5 leaves a taper week out as the week compared against, and an exempt peak sets no ceiling`() {
        val plan = planAtDefault(DanielsMethod(), HALF_MARATHON_M)
        val peak = plan.spec.peakWeekIndex
        val dayIn = { week: Int ->
            plan.spec.folderStart
                .toJavaLocalDate()
                .plusWeeks(week.toLong())
        }
        val exempting = {
            p: GeneratedPlan,
            week: Int,
            ->
            p.copy(intent = p.intent.copy(awayStretches = listOf(DateStretch(dayIn(week), dayIn(week)))))
        }
        // Cut easy running also puts the sessions over their share caps (rule 3), which is not what is judged here.
        val r5 = { p: GeneratedPlan ->
            RulesEngine
                .planChecks(
                    p,
                    PlanFixtures.TODAY.toKotlinLocalDate(),
                ).filter { it.rule == Rule.R5 && it.finding != null }
                .map { it.rule }
        }
        // The half's taper week F-1 cut below race week's training, which its share less the half keeps short: race week
        // no longer falls from the week before, unless F-1 is left out as the week compared against.
        val lowF1 = scaledEasyRunning(plan, peak + 1, 0.1)
        // The peak cut below the weeks before it: none of them is above an exempt peak.
        val lowPeak = scaledEasyRunning(plan, peak, 0.5)

        assertTrue(lowF1.weekVolume(peak + 1) < lowF1.weekVolume(peak + 2), "${lowF1.weekVolume(peak + 1)}")
        assertEquals(listOf(Rule.R5), r5(lowF1))
        assertEquals(emptyList(), r5(exempting(lowF1, peak + 1)))
        assertTrue((0 until peak).any { lowPeak.weekVolume(it) > lowPeak.weekVolume(peak) }, "${lowPeak.weekVolume(peak)}")
        assertEquals(listOf(Rule.R5), r5(lowPeak))
        assertEquals(emptyList(), r5(exempting(lowPeak, peak)))
    }

    @Test
    fun `move AC 56 every plan-check finding carries its week, an advisory with no target workout too`() {
        // Week 1's session is one 3 mi T rep, over its share cap with no rep to drop: rule 3 can only advise.
        val plan =
            RuleFixtures.plan(
                listOf(
                    RuleFixtures.workout(1, 1, listOf(RuleFixtures.easyMi(5.0))),
                    RuleFixtures.workout(2, 6, listOf(RuleFixtures.longMi(6.0))),
                    RuleFixtures.workout(3, 8, RuleFixtures.session(1, RuleFixtures.tRep(3.0))),
                    RuleFixtures.workout(4, 13, listOf(RuleFixtures.longMi(6.0))),
                ),
            )
        val start = RuleFixtures.START

        val findings =
            RulesEngine.planFindings(
                plan,
                start.toKotlinLocalDate(),
                5,
                null,
                null,
                ProgressionBasis(),
                null,
                PlanIntent(PlanType.BASE),
            )

        assertTrue(RulesEngine.analyse(RuleFixtures.input(plan)).any { it.ruleId == RuleIds.rule(3) && it.targetWorkoutId == null })
        assertEquals(listOf(PlanFinding(Rule.R3, start.plusWeeks(1).toKotlinLocalDate())), findings.filter { it.rule == Rule.R3 })
    }

    /** Rule 1's suggestions on [plan] analysed with no stored basis, so its weeks are walked from the athlete's (AC 180). */
    private fun walkedRule1(plan: GeneratedPlan): List<String> {
        val spec = plan.spec
        val input =
            AnalysisInput(
                today = PlanFixtures.TODAY.toKotlinLocalDate(),
                plan =
                    WorkoutClassifier.classify(
                        plan.previewFolder,
                        plan.written(),
                        spec.method,
                        spec.raceDate,
                        requestedStartDate = spec.startDate,
                    ),
                methodKnown = true,
                runsPerWeek = spec.runsPerWeek,
                volumeCeiling = spec.volumeCeiling,
                activities = emptyList(),
                activitiesFrom = PlanFixtures.TODAY.toKotlinLocalDate(),
                wellness = emptyList(),
                injuryReports = emptyList(),
                anchorVdot = null,
                thresholdPaceSetting = null,
                raceDate = spec.raceDate,
                completedWorkouts = emptyList(),
                rejectedFingerprints = emptySet(),
                athleteBasis = spec.basis,
                planBasis = null,
                planIntent = plan.intent,
            )
        return RulesEngine.analyse(input).filter { it.ruleId == RuleIds.rule(1) }.map { it.reason }
    }

    /** [plan] with week [weekIndex]'s easy and long running scaled by [factor]. */
    private fun scaledEasyRunning(
        plan: GeneratedPlan,
        weekIndex: Int,
        factor: Double,
    ): GeneratedPlan {
        val unit = plan.spec.method.volumeUnit
        return plan.copy(
            workouts =
                plan.workouts.map { w ->
                    if (w.weekIndex != weekIndex || (w.kind != WorkoutKind.EASY && w.kind != WorkoutKind.LONG)) return@map w
                    val steps = w.steps.map { if (it is LeafStep) shortenedBy(it, it.volume(unit) * (1 - factor), unit) else it }
                    w.copy(steps = steps, volume = volumeOf(steps, unit))
                },
        )
    }

    /** [plan] with week [weekIndex]'s first easy run longer by [volume]. */
    private fun lengthenedEasyRun(
        plan: GeneratedPlan,
        weekIndex: Int,
        volume: Double,
    ): GeneratedPlan {
        val unit = plan.spec.method.volumeUnit
        val easy = plan.workouts.first { it.kind == WorkoutKind.EASY && it.weekIndex == weekIndex }
        val longer = easy.steps.map { if (it is LeafStep) shortenedBy(it, -volume, unit) else it }
        return plan.copy(workouts = plan.workouts.map { if (it === easy) it.copy(steps = longer, volume = easy.volume + volume) else it })
    }

    private fun isWork(leaf: LeafStep) = leaf.intensity == StepIntensity.INTERVAL

    /** [leaf] twice as long when it is a work rep, unchanged otherwise. */
    private fun doubled(leaf: LeafStep): LeafStep =
        if (isWork(leaf)) leaf.copy(distanceM = leaf.distanceM?.times(2), durationSec = leaf.durationSec?.times(2)) else leaf

    /** [leaf] shorter by [volume] in [unit]. */
    private fun shortenedBy(
        leaf: LeafStep,
        volume: Double,
        unit: VolumeUnit,
    ): LeafStep {
        val factor = (leaf.volume(unit) - volume) / leaf.volume(unit)
        return leaf.copy(distanceM = leaf.distanceM?.times(factor), durationSec = leaf.durationSec?.let { (it * factor).roundToInt() })
    }
}
