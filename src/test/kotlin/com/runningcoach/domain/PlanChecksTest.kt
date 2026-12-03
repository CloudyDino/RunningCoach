package com.runningcoach.domain

import com.runningcoach.testing.PlanFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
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

        val checks = RulesEngine.planChecks(plan, PlanFixtures.TODAY)

        assertTrue(checks.isNotEmpty())
        assertTrue(
            checks.all { it.finding == null },
            checks.filter { it.finding != null }.joinToString { "${it.rule}: ${it.finding?.reason}" },
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["DANIELS", "SINGLES"])
    fun `AC 115 Daniels plans are checked by rules 1 to 6, Singles plans by the rules that hold for them, in display order`(
        methodName: String,
    ) {
        val plan = planAtDefault(method(methodName), HALF_MARATHON_M)

        val rules = RulesEngine.planChecks(plan, PlanFixtures.TODAY).map { it.rule }

        val expected =
            if (methodName == "DANIELS") {
                listOf(Rule.R1, Rule.R2, Rule.R3, Rule.R4, Rule.R5, Rule.R6)
            } else {
                listOf(Rule.R1, Rule.R2, Rule.R3, Rule.R6)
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

        val checks = RulesEngine.planChecks(heavier, PlanFixtures.TODAY)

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

        val flagged = RulesEngine.planChecks(raised, PlanFixtures.TODAY).filter { it.finding != null }.map { it.rule }
        val intended = raised.copy(intent = raised.intent.copy(downWeekIndexes = setOf(week - 1)))
        val exempt = RulesEngine.planChecks(intended, PlanFixtures.TODAY).filter { it.finding != null }.map { it.rule }

        assertEquals(listOf(Rule.R1), flagged)
        assertEquals(emptyList(), exempt)
    }

    @Test
    fun `AC 181 rule 5 leaves a taper week holding a limited span out of the fall after the peak`() {
        val plan = planAtDefault(DanielsMethod(), HALF_MARATHON_M)
        val peak = plan.weekVolume(plan.spec.peakWeekIndex)
        // Taper week F-1 lengthened above week F-2, still under the peak.
        val week = plan.spec.peakWeekIndex + 2
        val raised = lengthenedEasyRun(plan, week, plan.weekVolume(week - 1) - plan.weekVolume(week) + 0.05 * peak)
        val day = plan.spec.folderStart.plusWeeks(week.toLong())
        val limited = AwayStretch(day, day, Availability.LIMITED, capSec = 1800)

        val flagged = RulesEngine.planChecks(raised, PlanFixtures.TODAY).filter { it.finding != null }.map { it.rule }
        val intended = raised.copy(intent = raised.intent.copy(awayStretches = listOf(limited)))
        val exempt = RulesEngine.planChecks(intended, PlanFixtures.TODAY).filter { it.finding != null }.map { it.rule }

        assertTrue(raised.weekVolume(week) < peak, "${raised.weekVolume(week)} under $peak")
        assertEquals(listOf(Rule.R5), flagged)
        assertEquals(emptyList(), exempt)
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
