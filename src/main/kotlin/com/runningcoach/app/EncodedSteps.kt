package com.runningcoach.app

import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.LeafStep
import com.runningcoach.domain.RepeatBlock
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.WorkoutDoc
import com.runningcoach.domain.WorkoutEncoder
import kotlin.math.abs

/**
 * The app's read of the text [WorkoutEncoder] writes, as intervals.icu parses it into a `workout_doc` and [DtoMapping]
 * maps that: each line's label, its amount, its `/mi` or `/km` pace target and its intensity, a paced step with its other
 * amount at its band's middle pace, as intervals.icu reports both for a paced step. Used to prove that a workout of
 * steps alone comes back exactly from its encoded text before an Accept writes over it.
 */
internal object EncodedSteps {
    private val AMOUNT = Regex("""^(\d+(?:\.\d+)?)(mi|km|m|s)$""")
    private val PACE = Regex("""^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$""")
    private val REPEAT = Regex("""^(\d+)x$""")
    private val WHITESPACE = Regex("""\s+""")
    private const val PACE_WORD = "Pace"
    private const val INTENSITY = "intensity="

    // Floating-point noise between two derivations of one amount, far below any amount the text can state.
    private const val EPSILON = 1e-6

    /**
     * Whether [text] reads back as [doc]: the same nodes, repeats and steps, each with the same label, intensity, unit,
     * time, distance and pace band, nothing rounded away.
     */
    fun reproduces(
        doc: WorkoutDoc,
        text: String,
    ): Boolean {
        val back = parse(text)?.let(DtoMapping::doc) ?: return false
        return same(doc.steps, back.steps)
    }

    /** [text]'s steps as intervals.icu's `workout_doc` holds them; null when a line is not as [WorkoutEncoder] writes one. */
    fun parse(text: String): WorkoutDocDto? {
        val top = mutableListOf<StepDto>()
        var block: Pair<Int, MutableList<StepDto>>? = null

        fun close() {
            block?.let { (reps, steps) -> top += StepDto(reps = reps, steps = steps) }
            block = null
        }
        for (line in text.lines()) {
            val reps = REPEAT.matchEntire(line)
            when {
                line.isEmpty() -> close()
                reps != null -> {
                    close()
                    block = reps.groupValues[1].toInt() to mutableListOf()
                }
                line.startsWith("- ") -> {
                    val step = leaf(line.removePrefix("- ")) ?: return null
                    block?.second?.add(step) ?: top.add(step)
                }
                else -> return null
            }
        }
        close()
        return WorkoutDocDto(steps = top)
    }

    /** `[<label> ]<amount>[ <pace> Pace] intensity=<wire>`, as [WorkoutEncoder.encodeLeaf] writes it, else null. */
    private fun leaf(text: String): StepDto? {
        val tokens = text.trim().split(WHITESPACE)
        val at = tokens.indexOfFirst { AMOUNT.matches(it) }
        if (at < 0) return null
        val rest = tokens.drop(at + 1)
        val pace = if (rest.size == 3 && rest[1] == PACE_WORD) PACE.matchEntire(rest[0]) else null
        val intensity = rest.lastOrNull()?.takeIf { it.startsWith(INTENSITY) && (rest.size == 1 || pace != null) } ?: return null
        val (number, unit) = AMOUNT.matchEntire(tokens[at])!!.destructured
        val value = number.toDouble()
        var distance = DistanceUnit.entries.firstOrNull { it.label == unit }?.let { value * it.metres }
        var duration =
            when (unit) {
                "m" -> value * SECONDS_PER_MINUTE
                "s" -> value
                else -> null
            }
        val target =
            pace?.destructured?.let { (fm, fs, fu, sm, ss, su) ->
                if (fu != su) return null
                val fast = fm.toDouble() * SECONDS_PER_MINUTE + fs.toDouble()
                val slow = sm.toDouble() * SECONDS_PER_MINUTE + ss.toDouble()
                // Seconds per metre at the band's middle, from which the amount the text does not state is derived.
                val middle = (fast + slow) / 2 / metres(fu)
                duration = duration ?: distance?.let { it * middle }
                distance = distance ?: duration?.let { it / middle }
                PaceTargetDto(fast, slow, "secs/$fu")
            }
        val label = tokens.take(at).joinToString(" ").ifEmpty { null }
        return StepDto(text = label, distance = distance, duration = duration, intensity = intensity.removePrefix(INTENSITY), pace = target)
    }

    private fun metres(label: String): Double = DistanceUnit.entries.first { it.label == label }.metres

    private fun same(
        a: List<StepNode>,
        b: List<StepNode>,
    ): Boolean =
        a.size == b.size &&
            a.zip(b).all { (x, y) ->
                when {
                    x is LeafStep && y is LeafStep -> same(x, y)
                    x is RepeatBlock && y is RepeatBlock -> x.reps == y.reps && same(x.steps, y.steps)
                    else -> false
                }
            }

    private fun same(
        x: LeafStep,
        y: LeafStep,
    ): Boolean =
        x.label == y.label &&
            x.intensity == y.intensity &&
            x.unreadPaceUnits == y.unreadPaceUnits &&
            x.distanceUnit == y.distanceUnit &&
            x.durationSec == y.durationSec &&
            close(x.distanceM, y.distanceM) &&
            close(x.pace?.fastSecPerMi, y.pace?.fastSecPerMi) &&
            close(x.pace?.slowSecPerMi, y.pace?.slowSecPerMi)

    private fun close(
        a: Double?,
        b: Double?,
    ): Boolean = if (a == null || b == null) a == b else abs(a - b) <= EPSILON
}
