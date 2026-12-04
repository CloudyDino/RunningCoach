package com.runningcoach.domain

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** One workout of a revised plan: its [day] offset from the revised folder's start, its unchanged [date], name and text. */
data class RevisedWorkout(
    val day: Int,
    val date: LocalDate,
    val name: String,
    val description: String,
)

/**
 * Where a revised folder starts (SPEC AC 69, D1): the Monday on or before tomorrow, which keeps its weeks Mon–Sun, or
 * tomorrow, should applying from a day before today remove past planned events (Manual check M1 found it does not).
 */
enum class FolderStartPolicy { MONDAY_ON_OR_BEFORE_TOMORROW, TOMORROW }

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

/** A plan revised from the applied one: its folder start, workouts and progression levels (SPEC AC 69, 72, 219, 225). */
object PlanRevision {
    /** The revised folder's start on [today] under [policy]. */
    fun folderStart(
        today: LocalDate,
        policy: FolderStartPolicy,
    ): LocalDate {
        val tomorrow = today.plusDays(1)
        return when (policy) {
            FolderStartPolicy.MONDAY_ON_OR_BEFORE_TOMORROW -> mondayOnOrBefore(tomorrow)
            FolderStartPolicy.TOMORROW -> tomorrow
        }
    }

    /**
     * The workouts of [dated], each with its date, that fall after [today] (SPEC AC 225), with [ops] applied: a removed
     * one dropped, a replaced one renamed and rewritten; each keeps its date, its day counted from [folderStart].
     */
    fun workouts(
        dated: List<Pair<PlanWorkout, LocalDate>>,
        ops: List<RevisionOp>,
        today: LocalDate,
        folderStart: LocalDate,
    ): List<RevisedWorkout> {
        val byId = ops.associateBy { it.workoutId }
        return dated
            .filter { (_, date) -> date > today }
            .sortedBy { (_, date) -> date }
            .mapNotNull { (workout, date) ->
                val op = byId[workout.id]
                if (op?.kind == RevisionOpKind.REMOVE) return@mapNotNull null
                RevisedWorkout(
                    day = ChronoUnit.DAYS.between(folderStart, date).toInt(),
                    date = date,
                    name = op?.name ?: workout.name,
                    description = op?.description ?: workout.description.orEmpty(),
                )
            }
    }

    /**
     * The levels a revised plan whose full week 1 starts on [revisedWeek1] and which has [revisedWeeks] full weeks is held
     * to (SPEC AC 219): each week takes the [replaced] plan's level for the same Mon–Sun calendar week, that plan's full
     * week 1 starting on [replacedWeek1]; a week before it takes its level before week 1, one past its last its last.
     * The level before the revised week 1 is the replaced plan's for the calendar week before it.
     */
    fun rebaseLevels(
        replaced: WeekLevels,
        replacedWeek1: LocalDate,
        revisedWeek1: LocalDate,
        revisedWeeks: Int,
    ): WeekLevels {
        val offset = ChronoUnit.WEEKS.between(replacedWeek1, revisedWeek1).toInt()
        val last = replaced.weeks.lastOrNull() ?: replaced.beforeWeek1
        val level = { week: Int -> if (week < 0) replaced.beforeWeek1 else replaced.weeks.getOrElse(week) { last } }
        return WeekLevels(level(offset - 1), List(revisedWeeks) { level(offset + it) })
    }
}
