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
 * target in whole seconds of that unit, as `secs/mi` or `secs/km`, or, given `paceUnits`, converted to those units, as
 * intervals.icu might return a `/km` target in the athlete's own `secs/mi` (batch B COR-2). Lines that are no step, such
 * as a note, are skipped. With `bothAmounts`, a paced step also carries the amount it was not written with, at its band's
 * middle pace, as intervals.icu reports a paced step and [DtoMapping] keeps it: no unit, both amounts.
 */
object IcuText {
    private val AMOUNT = Regex("""^(\d+(?:\.\d+)?)(mi|km|m|s)$""")
    private val PACE = Regex("""^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$""")
    private val SINGLE_PACE = Regex("""^(\d+):(\d{2})/(mi|km)$""")
    private val REPEAT = Regex("""^(\d+)x$""")

    /** [description]'s steps as intervals.icu's `workout_doc` holds them. */
    fun docDto(
        description: String,
        paceUnits: String? = null,
        bothAmounts: Boolean = false,
    ): WorkoutDocDto {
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
                line.startsWith("- ") ->
                    leaf(line.removePrefix("- "), paceUnits, bothAmounts)?.let { step ->
                        block?.second?.add(step)
                            ?: top.add(step)
                    }
            }
        }
        close()
        return WorkoutDocDto(steps = top)
    }

    /** [description] read back into the domain's steps, as the app maps intervals.icu's `workout_doc`. */
    fun doc(
        description: String,
        paceUnits: String? = null,
    ): WorkoutDoc = checkNotNull(DtoMapping.doc(docDto(description, paceUnits)))

    /**
     * [plan]'s workouts as intervals.icu lists them once written: each with the steps its description reads back to, its
     * paces in [paceUnits] when given.
     */
    fun readBack(
        plan: GeneratedPlan,
        paceUnits: String? = null,
    ): List<PlanWorkout> = plan.written().map { it.copy(doc = doc(checkNotNull(it.description), paceUnits)) }

    private fun leaf(
        text: String,
        paceUnits: String?,
        bothAmounts: Boolean,
    ): StepDto? {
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
        val band = tokens.firstNotNullOfOrNull { PACE.matchEntire(it) }?.destructured
        val pace =
            band?.let { (fm, fs, fu, sm, ss, _) ->
                val written = "secs/$fu"
                // Seconds per written unit to seconds per [paceUnits]' unit, through seconds per mile.
                val factor =
                    paceUnits?.let {
                        checkNotNull(DtoMapping.secondsPerMileFactor(written)) / checkNotNull(DtoMapping.secondsPerMileFactor(it))
                    } ?: 1.0
                PaceTargetDto(
                    (fm.toDouble() * SECONDS_PER_MINUTE + fs.toDouble()) * factor,
                    (sm.toDouble() * SECONDS_PER_MINUTE + ss.toDouble()) * factor,
                    paceUnits ?: written,
                )
            }
        // A single pace (`5:00/km`) reads back as one value, which the app widens into a band.
        val single = if (band == null) tokens.firstNotNullOfOrNull { SINGLE_PACE.matchEntire(it) }?.destructured else null
        if (single != null) {
            val (m, sec, u) = single
            val secs = m.toDouble() * SECONDS_PER_MINUTE + sec.toDouble()
            val metres = DistanceUnit.entries.single { it.label == u }.metres
            return StepDto(
                text = tokens.take(at).joinToString(" ").ifBlank { null },
                distance = distance ?: if (bothAmounts) checkNotNull(duration) / (secs / metres) else null,
                duration = duration ?: if (bothAmounts) checkNotNull(distance) * (secs / metres) else null,
                intensity = tokens.firstOrNull { it.startsWith("intensity=") }?.removePrefix("intensity="),
                pace = PaceTargetDto(units = "secs/$u", value = secs),
            )
        }
        // The other amount at the band's middle, in seconds per metre of the unit the pace was written in.
        val middle =
            band?.takeIf { bothAmounts }?.let { (fm, fs, fu, sm, ss, _) ->
                val metres = DistanceUnit.entries.single { it.label == fu }.metres
                ((fm.toDouble() * SECONDS_PER_MINUTE + fs.toDouble()) + (sm.toDouble() * SECONDS_PER_MINUTE + ss.toDouble())) / 2 / metres
            }
        return StepDto(
            text = tokens.take(at).joinToString(" ").ifBlank { null },
            distance = distance ?: middle?.let { checkNotNull(duration) / it },
            duration = duration ?: middle?.let { checkNotNull(distance) * it },
            intensity = tokens.firstOrNull { it.startsWith("intensity=") }?.removePrefix("intensity="),
            pace = pace,
        )
    }
}
