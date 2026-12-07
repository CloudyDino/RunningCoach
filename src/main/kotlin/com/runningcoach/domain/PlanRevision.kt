package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import java.time.LocalDate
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

/** This generated plan's workouts as its folder holds them, in its order. */
fun GeneratedPlan.folderWorkouts(): List<FolderWorkout> = workouts.map { FolderWorkout(it.day, it.date, it.name, it.description) }

/** This plan's workouts as a folder holds them, in its order; one without text holds an empty one. */
fun AnalysedPlan.folderWorkouts(): List<FolderWorkout> =
    workouts.map { FolderWorkout(it.workout.day, it.date, it.workout.name, it.workout.description.orEmpty()) }

/** A revised or realigned folder's name (SPEC AC 70). */
object RevisionNames {
    // The first suffix tried when the plain name is taken.
    private const val FIRST_SUFFIX = 2

    /**
     * "<[current]> (<[verb]> Thu 31 Dec)" for [today], in the app's short date form, never ISO (QA-13), with " 2", " 3"
     * and so on appended while the name is [taken].
     */
    fun name(
        current: String,
        verb: String,
        today: LocalDate,
        taken: Set<String>,
    ): String {
        val base = "$current ($verb ${formatShortDate(today)})"
        return (sequenceOf(base) + generateSequence(FIRST_SUFFIX) { it + 1 }.map { "$base $it" }).first { it !in taken }
    }
}

/**
 * A replaced plan's intent by week, rebased onto the folder that replaces it (SPEC AC 72, 219–221, 224): its down weeks,
 * a down week that ended the week before the folder kept as [PlanRevision.LAST_WEEK]; the volumes and longest runs of
 * the weeks they replaced; and the levels rule 1 holds the folder to.
 */
data class RebasedWeeks(
    val downWeekIndexes: Set<Int>,
    val replacedVolumes: Map<Int, Double>,
    val replacedLongestRuns: Map<Int, Double>,
    val levels: WeekLevels?,
)

/** A plan revised from the applied one: its workouts and progression levels (SPEC AC 69, 72, 219, 225). */
object PlanRevision {
    /** The index, from a revised or realigned folder's start, of the calendar week before it. */
    const val LAST_WEEK = -1

    /**
     * The first day a revised or realigned plan holds, and from which replacing a plan deletes its workouts: [today], or
     * tomorrow once [activities] hold a run dated today, whose planned workout then stays as it is (REQUEST 14). No day
     * before today is ever changed.
     */
    fun firstChangeableDay(
        today: LocalDate,
        activities: List<RunActivity>,
    ): LocalDate =
        if (activities.any {
                it.type in RUN_TYPES && it.startDateLocal.date.toJavaLocalDate() == today
            }
        ) {
            today.plusDays(1)
        } else {
            today
        }

    /**
     * The workouts of [dated], each with its date, that fall after [after], the day before the revision's first day
     * (SPEC AC 225, REQUEST 14), with [ops] applied: a removed one dropped, a replaced one renamed and rewritten; each
     * keeps its date, its day counted from [folderStart].
     */
    fun workouts(
        dated: List<Pair<PlanWorkout, LocalDate>>,
        ops: List<RevisionOp>,
        after: LocalDate,
        folderStart: LocalDate,
    ): List<FolderWorkout> {
        val byId = ops.associateBy { it.workoutId }
        return dated
            .filter { (_, date) -> date > after }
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
     * [rebased], a revised plan's down weeks' longest runs, with, for each week from the Monday [start] that an Away
     * card's [ops] change, the longest run [plan], the replaced plan, held that week before them, the larger where a down
     * week's is kept too: the weeks the card leaves were built from those runs, so rule 1's per-run guard reads them for
     * that week, as it reads a down week's (SPEC AC 220, 221).
     */
    fun withChangedLongestRuns(
        rebased: Map<Int, Double>,
        plan: AnalysedPlan,
        ops: List<RevisionOp>,
        start: LocalDate,
    ): Map<Int, Double> {
        val runs = plan.workouts.filter { it.kind != WorkoutKind.RACE }
        val changed = ops.mapNotNull { op -> runs.firstOrNull { it.workout.id == op.workoutId } }.map { weekIndexFrom(start, it.date) }
        val longest = changed.toSet().associateWith { i -> runs.filter { weekIndexFrom(start, it.date) == i }.maxOf { it.volume } }
        return (rebased.keys + longest.keys).associateWith { maxOf(rebased[it] ?: 0.0, longest[it] ?: 0.0) }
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

    /**
     * The weeks of [plan], judged by [intent] and, without stored levels, by [basis], moved [shiftDays] later onto a
     * folder from the Monday [start] through [last], requested from [requestedStart], its first day (SPEC AC 72, 142,
     * 219–221, 224): each
     * week index taken by calendar week, its workouts' weeks moved with them; the levels those of [planLevels]
     * at [runsPerWeek], rebased so ([rebaseLevels]). A lead-in is the rest of a calendar week the replaced plan judged, so
     * it is held as that plan held the week: whole to its level, or, the rest of the replaced plan's own lead-in, as that
     * lead-in was held (AC 220, 221). With neither stored levels nor a basis (a record written before them), the folder's
     * full weeks take the levels [todays] basis gives, as rule 1 would recompute them, and its lead-in is held whole to the
     * replaced plan's own planned week; with no lead-in or no current volume today it has none (RR-2-1).
     */
    fun rebase(
        plan: AnalysedPlan,
        intent: PlanIntent,
        basis: ProgressionBasis?,
        todays: ProgressionBasis?,
        runsPerWeek: Int,
        start: LocalDate,
        requestedStart: LocalDate,
        last: LocalDate,
        shiftDays: Long = 0,
    ): RebasedWeeks {
        // The replaced plan's calendar, moved with its workouts.
        val replacedStart = checkNotNull(plan.folder.startDate).toJavaLocalDate().plusDays(shiftDays)
        val week = { index: Int -> weekIndexFrom(start, replacedStart.plusWeeks(index.toLong())) }
        val moved = { byWeek: Map<Int, Double> -> byWeek.mapKeys { week(it.key) }.filterKeys { it >= 0 } }
        val leadIn = leadInWeeks(start, requestedStart)
        val fullWeeks = weekIndexFrom(start, last) + 1 - leadIn
        // The replaced plan's week that the folder's first calendar week is.
        val first = weekIndexFrom(replacedStart, start)
        val levels =
            planLevels(plan, intent, basis, runsPerWeek)?.let { levels ->
                val rebased =
                    rebaseLevels(
                        levels,
                        replacedStart.plusWeeks(plan.leadInWeeks.toLong()),
                        start.plusWeeks(leadIn.toLong()),
                        fullWeeks.coerceAtLeast(0),
                        leadIn = leadIn > 0,
                    )
                if (leadIn == 0 || first !in 0 until plan.leadInWeeks) return@let rebased
                val runs = plan.week(first).count { it.kind != WorkoutKind.RACE }
                val held = levels.leadIn ?: ((levels.weeks.firstOrNull() ?: levels.beforeWeek1) * runs / runsPerWeek)
                rebased.copy(leadIn = held, beforeLeadIn = levels.beforeLeadIn ?: levels.beforeWeek1)
            } ?: todays?.currentVolume?.takeIf { leadIn > 0 && first in 0 until plan.weekCount }?.let { current ->
                val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
                val planned = plan.week(first).filter { it.kind != WorkoutKind.RACE }.sumOf { it.volume }
                WeekLevels(
                    current,
                    ProgressionRule.levels(current, todays.regainVolume, runsPerWeek, step, fullWeeks.coerceAtLeast(1)),
                    leadIn = planned,
                )
            }
        return RebasedWeeks(
            downWeekIndexes =
                intent.downWeekIndexes
                    .map(week)
                    .filter { it >= LAST_WEEK }
                    .toSet(),
            replacedVolumes = moved(intent.replacedVolumes),
            replacedLongestRuns = moved(intent.replacedLongestRuns),
            levels = levels,
        )
    }
}
