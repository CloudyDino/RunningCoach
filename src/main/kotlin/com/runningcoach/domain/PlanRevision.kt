package com.runningcoach.domain

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * One workout of a plan folder to write, generated or revised: its [day] offset from the folder's Monday start, its
 * [date] (which that offset must give), its name and its text.
 */
data class FolderWorkout(
    val day: Int,
    val date: LocalDate,
    val name: String,
    val description: String,
)

/** A revised or realigned folder's name (SPEC AC 70). */
object RevisionNames {
    private val DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    // The first suffix tried when the plain name is taken.
    private const val FIRST_SUFFIX = 2

    /** "<[current]> (<[verb]> yyyy-MM-dd)" for [today], with " 2", " 3" and so on appended while the name is [taken]. */
    fun name(
        current: String,
        verb: String,
        today: LocalDate,
        taken: Set<String>,
    ): String {
        val base = "$current ($verb ${today.format(DATE)})"
        return (sequenceOf(base) + generateSequence(FIRST_SUFFIX) { it + 1 }.map { "$base $it" }).first { it !in taken }
    }
}

/** A plan revised from the applied one: its workouts and progression levels (SPEC AC 69, 72, 219, 225). */
object PlanRevision {
    /**
     * The workouts of [dated], each with its date, that fall after [today] (SPEC AC 225), with [ops] applied: a removed
     * one dropped, a replaced one renamed and rewritten; each keeps its date, its day counted from [folderStart].
     */
    fun workouts(
        dated: List<Pair<PlanWorkout, LocalDate>>,
        ops: List<RevisionOp>,
        today: LocalDate,
        folderStart: LocalDate,
    ): List<FolderWorkout> {
        val byId = ops.associateBy { it.workoutId }
        return dated
            .filter { (_, date) -> date > today }
            .sortedBy { (_, date) -> date }
            .mapNotNull { (workout, date) ->
                val day = ChronoUnit.DAYS.between(folderStart, date).toInt()
                when (val op = byId[workout.id]) {
                    null -> FolderWorkout(day, date, workout.name, workout.description.orEmpty())
                    is RevisionOp.Remove -> null
                    is RevisionOp.Replace -> FolderWorkout(day, date, op.name, op.description)
                }
            }
    }

    /**
     * The levels a revised plan whose full week 1 starts on [revisedWeek1] and which has [revisedWeeks] full weeks is held
     * to (SPEC AC 219): each week takes the [replaced] plan's level for the same Mon–Sun calendar week, that plan's full
     * week 1 starting on [replacedWeek1]; a week before it takes its level before week 1, one past its last its last.
     * The level before the revised week 1 is the replaced plan's for the calendar week before it. With a [leadIn], the
     * rest of the calendar week before the revised week 1, that week's level is also the one the lead-in is held to
     * whole ([WeekLevels.leadIn]), rising from the level of the week before it (AC 220, 221).
     */
    fun rebaseLevels(
        replaced: WeekLevels,
        replacedWeek1: LocalDate,
        revisedWeek1: LocalDate,
        revisedWeeks: Int,
        leadIn: Boolean = false,
    ): WeekLevels {
        val offset = ChronoUnit.WEEKS.between(replacedWeek1, revisedWeek1).toInt()
        val last = replaced.weeks.lastOrNull() ?: replaced.beforeWeek1
        val level = { week: Int -> if (week < 0) replaced.beforeWeek1 else replaced.weeks.getOrElse(week) { last } }
        return WeekLevels(
            level(offset - 1),
            List(revisedWeeks) { level(offset + it) },
            level(offset - 1).takeIf { leadIn },
            level(offset - 2).takeIf { leadIn },
        )
    }
}
