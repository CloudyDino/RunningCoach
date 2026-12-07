package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PaceBand
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.RuleFixtures.DANIELS
import com.runningcoach.domain.RuleFixtures.D_BANDS
import com.runningcoach.domain.RuleFixtures.SINGLES
import com.runningcoach.domain.RuleFixtures.START
import com.runningcoach.domain.RuleFixtures.S_BANDS
import com.runningcoach.domain.RuleFixtures.input
import com.runningcoach.domain.RuleFixtures.plan
import com.runningcoach.domain.RuleFixtures.workout
import com.runningcoach.domain.RuleIds
import com.runningcoach.domain.RulesEngine
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepIntensity
import com.runningcoach.domain.StepLabels
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutSnapshot
import com.runningcoach.domain.formatVolume
import com.runningcoach.domain.midSecPerMi
import com.runningcoach.domain.wireText
import com.runningcoach.ui.Units
import com.runningcoach.ui.cardTitle
import com.runningcoach.ui.volume
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RR-1: a cut to a run with more than one easy step is written step by step, each amount rounded as the encoder writes
 * it. Rules 1, 2 and 8 propose amounts whose written total, read back from the accepted text, is within the rule (so
 * re-analysing raises no repeat suggestion, and rule 8's cut is never short) and is the total the card names: a single
 * edit's title and reason, or the row of rule 1's week card. Each amount is one that per-step rounding of the scaled
 * steps alone wrote over the target.
 */
class WrittenCutTest {
    /** How the run's steps are written: in miles or kilometres for Daniels, in minutes for Singles. */
    enum class Written(
        val method: TrainingMethod,
        val units: Units,
        /** Metres or seconds in one amount of the unit. */
        val size: Double,
    ) {
        MI(DANIELS, Units.MILES, METERS_PER_MILE),
        KM(DANIELS, Units.KILOMETRES, 1000.0),
        TIMED(SINGLES, Units.MILES, SECONDS_PER_MINUTE.toDouble()),
        ;

        fun step(
            amount: Double,
            label: String = StepLabels.EASY,
        ): LeafStep =
            when (this) {
                MI -> LeafStep(label, null, amount * size, DistanceUnit.MI, D_BANDS.e, StepIntensity.ACTIVE)
                KM -> LeafStep(label, null, amount * size, DistanceUnit.KM, D_BANDS.e, StepIntensity.ACTIVE)
                TIMED -> LeafStep(label, (amount * size).roundToInt(), null, null, S_BANDS.e, StepIntensity.ACTIVE)
            }

        fun long(vararg amounts: Double): List<StepNode> = amounts.map { step(it, StepLabels.LONG) }
    }

    /**
     * A workout as intervals.icu reads it back: a paced step carries both a distance and a duration and no unit
     * (DtoMapping), so the unit an edit writes comes from the description's line.
     */
    private fun asRead(steps: List<StepNode>): List<StepNode> =
        steps.map { node ->
            when (node) {
                is LeafStep -> asRead(node)
                is RepeatBlock -> node.copy(steps = node.steps.map(::asRead))
            }
        }

    private fun asRead(leaf: LeafStep): LeafStep {
        val pace = leaf.pace ?: return leaf
        val metres = leaf.distanceM ?: (checkNotNull(leaf.durationSec) / pace.midSecPerMi * METERS_PER_MILE)
        val seconds = leaf.durationSec ?: (metres / METERS_PER_MILE * pace.midSecPerMi).roundToInt()
        return leaf.copy(distanceM = metres, durationSec = seconds, distanceUnit = null)
    }

    /** [workout] as stored: written from its steps, and read back with units ([intervals] false) or as intervals.icu does. */
    private fun stored(
        workout: PlanWorkout,
        intervals: Boolean,
    ): PlanWorkout = if (intervals) workout.copy(doc = WorkoutDoc(asRead(checkNotNull(workout.doc).steps))) else workout

    /** Workout text as intervals.icu parses it: each step line's label, amount, pace and intensity. */
    private fun parse(text: String): List<StepNode> =
        text.split("\n\n").map { block ->
            val lines = block.lines().filter { it.isNotBlank() }
            val reps = Regex("""^(\d+)x$""").matchEntire(lines.first().trim())
            if (reps != null) RepeatBlock(reps.groupValues[1].toInt(), lines.drop(1).map(::parseLeaf)) else parseLeaf(lines.single())
        }

    private val bands: Set<PaceBand> = D_BANDS.all() + S_BANDS.all()

    private fun parseLeaf(line: String): LeafStep {
        val tokens =
            line
                .trim()
                .removePrefix("-")
                .trim()
                .split(" ")
        val at = tokens.indexOfFirst { AMOUNT.matches(it) }
        val (value, unit) = checkNotNull(AMOUNT.matchEntire(tokens[at])).destructured
        val amount = value.toDouble()
        val pace = tokens.firstOrNull { "/mi-" in it }?.let { wire -> bands.single { it.wireText() == wire } }
        val intensity =
            tokens.firstOrNull { it.startsWith("intensity=") }?.removePrefix("intensity=")?.let { wire ->
                StepIntensity.entries.single { it.wire == wire }
            } ?: StepIntensity.ACTIVE
        val label = tokens.take(at).joinToString(" ").ifEmpty { null }
        return when (unit) {
            "mi" -> LeafStep(label, null, amount * METERS_PER_MILE, DistanceUnit.MI, pace, intensity)
            "km" -> LeafStep(label, null, amount * 1000, DistanceUnit.KM, pace, intensity)
            "m" -> LeafStep(label, (amount * SECONDS_PER_MINUTE).roundToInt(), null, null, pace, intensity)
            else -> LeafStep(label, amount.roundToInt(), null, null, pace, intensity)
        }
    }

    /** [workouts] after accepting each workout's text in [afters], read back from the text Accept writes, as [intervals] reads it. */
    private fun accept(
        workouts: List<PlanWorkout>,
        afters: Map<Long, WorkoutSnapshot>,
        intervals: Boolean,
    ): List<PlanWorkout> =
        workouts.map { w ->
            val after = afters[w.id] ?: return@map w
            stored(w.copy(name = after.name, description = after.text, doc = WorkoutDoc(parse(after.text))), intervals)
        }

    /**
     * Asserts that each of [cuts], accepted into [workouts], is titled and explained with the volume its text writes,
     * then returns the plan re-analysed with them accepted.
     */
    private fun acceptAndReanalyse(
        written: Written,
        workouts: List<PlanWorkout>,
        cuts: List<Suggestion>,
        intervals: Boolean,
        input: (List<PlanWorkout>) -> AnalysisInput,
    ): Pair<List<Suggestion>, List<PlanWorkout>> {
        assertTrue(cuts.isNotEmpty())
        cuts.forEach { assertTrue(it.writable, "${it.ruleId} on ${it.targetWorkoutId} must be written") }
        val accepted = accept(workouts, cuts.associate { checkNotNull(it.targetWorkoutId) to checkNotNull(it.after) }, intervals)
        val analysed = plan(accepted, written.method)
        for (cut in cuts) {
            val readBack = analysed.workouts.single { it.workout.id == cut.targetWorkoutId }.volume
            assertEquals(readBack, checkNotNull(cut.afterVolume), 1e-6, "${cut.ruleId} on ${cut.targetWorkoutId}")
            val shown = written.units.volume(written.method.volumeUnit, readBack)
            assertTrue(cardTitle(cut, written.units).endsWith(" to $shown"), "${cardTitle(cut, written.units)} vs $shown")
            assertTrue(formatVolume(written.method, readBack) in cut.reason, "${cut.reason} vs ${formatVolume(written.method, readBack)}")
        }
        return RulesEngine.analyse(input(accepted)) to accepted
    }

    @ParameterizedTest(name = "{0}, read back as intervals.icu does: {1}")
    @MethodSource("cases")
    fun `RR-1 rule 1's multi-step cuts, accepted and read back, leave the week within the ceiling`(
        written: Written,
        intervals: Boolean,
    ) {
        // Two runs of a short and a long easy step, cut to 0.75 or 0.675 of their size: each step's scaled amount rounds up.
        // The long run is within its share of the ceiling, so the week card cuts the easy runs alone, none to their floor.
        val (small, large, long, ceiling) =
            when (written) {
                Written.MI -> listOf(0.7, 2.9, 2.9, 8.3)
                Written.KM -> listOf(1.4, 5.8, 5.8, 16.6)
                Written.TIMED -> listOf(7.0, 33.0, 29.0, 83.0)
            }
        val workouts =
            listOf(
                workout(1, 1, listOf(written.step(small), written.step(large))),
                workout(2, 3, listOf(written.step(small), written.step(large))),
                workout(3, 6, written.long(long)),
            ).map { stored(it, intervals) }
        val input = { ws: List<PlanWorkout> -> input(plan(ws, written.method)).copy(volumeCeiling = ceiling * written.size) }

        val card = RulesEngine.analyse(input(workouts)).single { it.ruleId == RuleIds.rule(1) }

        // In kilometres the week is shown in miles: bringing the week to its limit as shown also takes a tenth off the long
        // run to keep it within its share, as the card says.
        val edited = if (written == Written.KM) listOf(1L, 2L, 3L) else listOf(1L, 2L)
        assertEquals(edited, card.weekEdits.map { it.workoutId }, card.reason + card.planDiff)
        card.weekEdits.forEach { assertTrue(it.writable, "rule 1 on ${it.workoutId} must be written") }
        val accepted = accept(workouts, card.weekEdits.associate { it.workoutId to it.after }, intervals)
        val analysed = plan(accepted, written.method)
        card.weekEdits.zip(card.planDiff).forEach { (edit, row) ->
            val readBack = analysed.workouts.single { it.workout.id == edit.workoutId }.volume
            assertEquals(readBack, edit.volumeAfter, 1e-6, "rule 1 on ${edit.workoutId}")
            val shown = formatVolume(written.method, readBack)
            assertTrue(checkNotNull(row.proposed).startsWith("$shown ("), "${row.proposed} vs $shown")
        }
        val again = RulesEngine.analyse(input(accepted))
        assertTrue(again.none { it.ruleId == RuleIds.rule(1) }, "${again.filter { it.ruleId == RuleIds.rule(1) }.map { it.reason }}")
        assertTrue(analysed.weekVolume(0) <= ceiling * written.size + 1e-6)
    }

    @ParameterizedTest(name = "{0}, read back as intervals.icu does: {1}")
    @MethodSource("cases")
    fun `RR-1 rule 2's multi-step long run cuts, accepted and read back, are not flagged again`(
        written: Written,
        intervals: Boolean,
    ) {
        // Weeks 0-3 have the long run over 35%: weeks 0 and 2 are the exceptions, so 1 and 3 are cut.
        val (easyA, easyB, small, large) =
            when (written) {
                Written.TIMED -> listOf(30.0, 35.0, 5.0, 35.0)
                else -> listOf(2.5, 3.0, 0.9, 2.7)
            }
        val workouts =
            (0..4)
                .flatMap { w ->
                    listOf(
                        workout(10L * w + 1, 7 * w + 1, listOf(written.step(easyA))),
                        workout(10L * w + 2, 7 * w + 3, listOf(written.step(easyB))),
                        workout(10L * w + 3, 7 * w + 6, if (w < 4) written.long(small, large) else written.long(small)),
                    )
                }.map { stored(it, intervals) }
        val input = { ws: List<PlanWorkout> -> input(plan(ws, written.method)) }

        val cuts = RulesEngine.analyse(input(workouts)).filter { it.ruleId == RuleIds.rule(2) }

        assertEquals(listOf(13L, 33L), cuts.map { it.targetWorkoutId })
        val (again, _) = acceptAndReanalyse(written, workouts, cuts, intervals, input)
        assertTrue(again.none { it.ruleId == RuleIds.rule(2) }, "${again.filter { it.ruleId == RuleIds.rule(2) }.map { it.reason }}")
    }

    @ParameterizedTest(name = "{0}, read back as intervals.icu does: {1}")
    @MethodSource("cases")
    fun `RR-1 rule 8's multi-step long run cut, accepted and read back, takes off at least the whole cut`(
        written: Written,
        intervals: Boolean,
    ) {
        val long =
            when (written) {
                Written.MI -> written.long(0.7, 7.3)
                Written.KM -> written.long(0.5, 9.5)
                Written.TIMED -> written.long(5.0, 91.0)
            }
        val workouts = listOf(stored(workout(1, 6, long), intervals))
        val report = InjuryReport(START, "sore foot", null)
        val input = { ws: List<PlanWorkout> -> input(plan(ws, written.method)).copy(injuryReports = listOf(report)) }
        val before = plan(workouts, written.method).workouts.single().volume

        val cut = RulesEngine.analyse(input(workouts)).single { it.ruleId == RuleIds.rule(8) }

        val (again, accepted) = acceptAndReanalyse(written, workouts, listOf(cut), intervals, input)
        val after = plan(accepted, written.method).workouts.single().volume
        assertTrue(before - after >= written.method.injuryLongRunCut - 1e-6, "cut ${before - after}")
        assertTrue(again.none { it.ruleId == RuleIds.rule(8) }, "${again.map { it.reason }}")
    }

    companion object {
        private val AMOUNT = Regex("""^(\d+(?:\.\d+)?)(mi|km|m|s)$""")

        @JvmStatic
        fun cases(): List<Arguments> = Written.entries.flatMap { w -> listOf(false, true).map { Arguments.of(w, it) } }
    }
}
