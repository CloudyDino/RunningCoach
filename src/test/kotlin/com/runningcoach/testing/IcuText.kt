package com.runningcoach.testing

import com.runningcoach.app.DtoMapping
import com.runningcoach.data.PaceTargetDto
import com.runningcoach.data.StepDto
import com.runningcoach.data.WorkoutDocDto
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.WorkoutDoc

/**
 * A synthetic stand-in for intervals.icu reading workout text back (QA-6): each step as the amount it was written with
 * (a `mi` or `km` distance in metres, an `m` or `s` time in seconds), its label and intensity, and a `/mi` or `/km` pace
 * target in whole seconds of that unit, as `secs/mi` or `secs/km`. Lines that are no step, such as a note, are skipped.
 */
object IcuText {
    private val AMOUNT = Regex("""^(\d+(?:\.\d+)?)(mi|km|m|s)$""")
    private val PACE = Regex("""^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$""")
    private val REPEAT = Regex("""^(\d+)x$""")

    /** [description]'s steps as intervals.icu's `workout_doc` holds them. */
    fun docDto(description: String): WorkoutDocDto {
        val top = mutableListOf<StepDto>()
        var block: Pair<Int, MutableList<StepDto>>? = null

        fun close() {
            block?.let { (reps, steps) -> top += StepDto(reps = reps, steps = steps) }
            block = null
        }
        description.lines().map(String::trim).forEach { line ->
            val reps = REPEAT.matchEntire(line)
            when {
                reps != null -> {
                    close()
                    block = reps.groupValues[1].toInt() to mutableListOf()
                }
                line.isEmpty() -> close()
                line.startsWith("- ") -> leaf(line.removePrefix("- "))?.let { step -> block?.second?.add(step) ?: top.add(step) }
            }
        }
        close()
        return WorkoutDocDto(steps = top)
    }

    /** [description] read back into the domain's steps, as the app maps intervals.icu's `workout_doc`. */
    fun doc(description: String): WorkoutDoc = checkNotNull(DtoMapping.doc(docDto(description)))

    /** [plan]'s workouts as intervals.icu lists them once written: each with the steps its description reads back to. */
    fun readBack(plan: GeneratedPlan): List<PlanWorkout> = plan.written().map { it.copy(doc = doc(checkNotNull(it.description))) }

    private fun leaf(text: String): StepDto? {
        val tokens = text.split(Regex("""\s+"""))
        val at = tokens.indexOfFirst { AMOUNT.matches(it) }
        if (at < 0) return null
        val (number, unit) = AMOUNT.matchEntire(tokens[at])!!.destructured
        val value = number.toDouble()
        val distance = DistanceUnit.entries.firstOrNull { it.label == unit }?.let { value * it.metres }
        val duration =
            when (unit) {
                "m" -> value * SECONDS_PER_MINUTE
                "s" -> value
                else -> null
            }
        val pace =
            tokens.firstNotNullOfOrNull { PACE.matchEntire(it) }?.destructured?.let { (fm, fs, fu, sm, ss, _) ->
                PaceTargetDto(
                    fm.toDouble() * SECONDS_PER_MINUTE + fs.toDouble(),
                    sm.toDouble() * SECONDS_PER_MINUTE + ss.toDouble(),
                    "secs/$fu",
                )
            }
        return StepDto(
            text = tokens.take(at).joinToString(" ").ifBlank { null },
            distance = distance,
            duration = duration,
            intensity = tokens.firstOrNull { it.startsWith("intensity=") }?.removePrefix("intensity="),
            pace = pace,
        )
    }
}
