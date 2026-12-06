package com.runningcoach.domain.rules

import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.FOLDER_ID
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.S_BANDS
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import com.runningcoach.domain.isWalk
import com.runningcoach.domain.leaves
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.testing.IcuText
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A walk written as a distance in a workout an Accept edit touches: the edit is written, the walk keeps its unit and
 * target, and every step the edit leaves alone reads back as it was. A distance plan's running volume leaves the walk out
 * unless the plan counts walks (written before QA-24, `walksCounted` absent); a time plan counts it as time on feet.
 */
class WalkStepEditTest {
    private fun leaf(
        label: String,
        amount: Double,
        unit: DistanceUnit,
        pace: PaceBand,
        intensity: StepIntensity,
    ) = LeafStep(label, null, amount * unit.metres, unit, pace, intensity)

    private fun timed(
        label: String,
        minutes: Int,
        pace: PaceBand,
    ) = LeafStep(label, minutes * SECONDS_PER_MINUTE, null, null, pace, StepIntensity.ACTIVE)

    /** [steps] as intervals.icu reads them back: each paced step with both a distance and a duration and no unit. */
    private fun asRead(steps: List<StepNode>): List<StepNode> =
        steps.map { node ->
            when (node) {
                is LeafStep -> asRead(node)
                is RepeatBlock -> node.copy(steps = node.steps.map(::asRead))
            }
        }

    private fun asRead(leaf: LeafStep): LeafStep {
        val pace = checkNotNull(leaf.pace)
        val metres = leaf.distanceM ?: (checkNotNull(leaf.durationSec) / pace.midSecPerMi * METERS_PER_MILE)
        val seconds = leaf.durationSec ?: (metres / METERS_PER_MILE * pace.midSecPerMi).roundToInt()
        return leaf.copy(distanceM = metres, durationSec = seconds, distanceUnit = null)
    }

    /** The one long run of a plan of [method] in [unit], written from [steps], with [walksCounted] its measure. */
    private fun cut(
        method: TrainingMethod,
        steps: List<StepNode>,
        unit: DistanceUnit,
        walksCounted: Boolean,
    ): Pair<PlanWorkout, Suggestion> {
        val workout = PlanWorkout(1, FOLDER_ID, 6, "Long", WorkoutEncoder.encode(steps, unit), WorkoutDoc(asRead(steps)))
        val plan = classify(method, workout, unit, walksCounted)
        val report = InjuryReport(START, "sore foot", null)
        val cut = RulesEngine.analyse(input(plan).copy(injuryReports = listOf(report))).single { it.ruleId == RuleIds.rule(8) }
        assertTrue(cut.writable, "${cut.after?.text}")
        return workout to cut
    }

    private fun classify(
        method: TrainingMethod,
        workout: PlanWorkout,
        unit: DistanceUnit,
        walksCounted: Boolean,
    ) = WorkoutClassifier.classify(
        FolderSnapshot(FOLDER_ID, "Spring", START),
        listOf(workout),
        method,
        null,
        distanceUnit = unit,
        walksCounted = walksCounted,
    )

    @ParameterizedTest(name = "{0}, walks counted: {1}")
    @MethodSource("cases")
    fun `a Daniels long run cut keeps its walks as written, and its running volume leaves them out unless the plan counts them`(
        unit: DistanceUnit,
        walksCounted: Boolean,
    ) {
        val (long, last, walkBack, walk) = if (unit == DistanceUnit.MI) listOf(8.0, 2.0, 0.1, 0.25) else listOf(13.0, 3.0, 0.2, 0.4)
        val steps =
            listOf(
                leaf(StepLabels.LONG, long, unit, D_BANDS.e, StepIntensity.ACTIVE),
                RepeatBlock(
                    4,
                    listOf(
                        LeafStep(StepLabels.STRIDES, 20, null, null, D_BANDS.r, StepIntensity.INTERVAL),
                        leaf(StepLabels.WALK_BACK, walkBack, unit, D_BANDS.rest, StepIntensity.REST),
                    ),
                ),
                leaf(StepLabels.WALK, walk, unit, D_BANDS.rest, StepIntensity.REST),
                leaf(StepLabels.LONG, last, unit, D_BANDS.e, StepIntensity.ACTIVE),
            )

        val (workout, cut) = cut(DANIELS, steps, unit, walksCounted)

        val before = checkNotNull(workout.description)
        val after = checkNotNull(checkNotNull(cut.after).text)
        // The strides block and the walk are untouched: their lines are byte-identical and read back as they were.
        val untouched = before.lines().filter { "walk" in it || "strides" in it || it.trim() == "4x" }
        assertEquals(4, untouched.size)
        untouched.forEach { line -> assertTrue(line in after.lines(), "$line in\n$after") }
        val readBefore = IcuText.doc(before).steps
        val readAfter = IcuText.doc(after).steps
        assertEquals(readBefore.filterIsInstance<RepeatBlock>(), readAfter.filterIsInstance<RepeatBlock>())
        assertEquals(
            readBefore.filter { it is LeafStep && it.isWalk },
            readAfter.filter { it is LeafStep && it.isWalk },
        )
        // Accepted and read back, its running outside the strides block (the figure the card names) is what the card
        // proposed, its walk counted only in a legacy plan.
        val outside = readAfter.filterIsInstance<LeafStep>()
        val volume =
            classify(
                DANIELS,
                workout.copy(description = after, doc = WorkoutDoc(outside)),
                unit,
                walksCounted,
            ).workouts.single().volume
        assertEquals(volume, checkNotNull(cut.afterVolume), 1e-6)
        val walked = outside.filter { it.isWalk }.sumOf { checkNotNull(it.distanceM) }
        val ran = outside.filterNot { it.isWalk }.sumOf { checkNotNull(it.distanceM) }
        assertEquals(ran + if (walksCounted) walked else 0.0, volume, 1e-6)
    }

    @ParameterizedTest
    @EnumSource(DistanceUnit::class)
    fun `a Singles cut leaves an active walk written as a distance unchanged`(unit: DistanceUnit) {
        val walkAmount = if (unit == DistanceUnit.MI) 0.25 else 0.4
        val walk = leaf(StepLabels.WALK, walkAmount, unit, S_BANDS.rest, StepIntensity.ACTIVE)
        val steps = listOf(timed(StepLabels.LONG, 80, S_BANDS.e), walk, timed(StepLabels.LONG, 10, S_BANDS.e))

        val (workout, cut) = cut(SINGLES, steps, unit, walksCounted = false)

        val before = checkNotNull(workout.description)
        val after = checkNotNull(checkNotNull(cut.after).text)
        val originalWalkLine = assertNotNull(before.lines().singleOrNull { "walk" in it }, before)
        val walkLine = assertNotNull(after.lines().singleOrNull { "walk" in it }, after)
        assertEquals(originalWalkLine, walkLine)
        // Its label, intensity, distance and target read back as they were.
        val readWalk = IcuText.doc(after).leaves().single { it.isWalk }
        val wroteWalk = IcuText.doc(before).leaves().single { it.isWalk }
        assertEquals(wroteWalk.copy(distanceM = null, distanceUnit = null), readWalk.copy(distanceM = null, distanceUnit = null))
        // Read back, the workout is the time the card proposed, to within its target read in whole seconds.
        val accepted = workout.copy(description = after, doc = IcuText.doc(after))
        val beforeVolume = classify(SINGLES, workout, unit, false).workouts.single().volume
        val afterVolume = classify(SINGLES, accepted, unit, false).workouts.single().volume
        assertEquals(SINGLES.injuryLongRunCut, beforeVolume - afterVolume, 0.5)
        assertEquals(afterVolume, checkNotNull(cut.afterVolume), 0.5)
    }

    companion object {
        @JvmStatic
        fun cases(): List<Arguments> = DistanceUnit.entries.flatMap { u -> listOf(false, true).map { Arguments.of(u, it) } }
    }
}
