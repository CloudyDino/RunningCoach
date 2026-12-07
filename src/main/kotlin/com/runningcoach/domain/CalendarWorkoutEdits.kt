package com.runningcoach.domain

import com.runningcoach.domain.rules.VolumeRules
import java.time.LocalDate

/**
 * What a move or deletion of a calendar workout that is not part of a plan ([CalendarWorkouts.isLoose]) is checked
 * against (DOMAIN "Moving and deleting calendar workouts"): the workout's [event]; the [destination] of a move, null for
 * a deletion; the athlete's [events] read over the event's date and the destination; the events a plan record maps to
 * its moved workouts ([planned]); the athlete's own [today], null without a valid time zone; and whether they have a
 * run dated today ([ranToday]).
 */
data class LooseEditInput(
    val event: CalendarEvent,
    val destination: LocalDate?,
    val events: List<CalendarEvent>,
    val planned: Set<Long>,
    val today: LocalDate?,
    val ranToday: Boolean,
)

/**
 * A checked move or deletion of a calendar workout: the [hardBlocks] that forbid it, the loose workout on the
 * destination it swaps with ([partner], null for a move into a free day or a deletion), and the sessions it moves
 * ([changes], each an event moving itself: its id is both [MoveChange.workoutId] and [MoveChange.receivingWorkoutId]).
 */
data class LooseEditCheck(
    val hardBlocks: List<String>,
    val partner: CalendarEvent?,
    val changes: List<MoveChange>,
)

/** The hard blocks and findings of moving or deleting a calendar workout that is not part of a plan. Pure. */
object LooseEdits {
    /** How a calendar workout is labelled where it is moved or deleted. */
    const val LABEL = "Calendar workout, not part of a plan"

    const val NOT_LOOSE = "This workout is part of a plan now; refresh the calendar."
    const val SAME_DAY = "The workout is already on that day."
    const val OCCUPIED = "That day already has a workout; choose another day."
    const val PLAN_SWAP = "That day holds a plan workout, which a calendar workout can't swap with yet; choose another day."
    const val NO_TIME_ZONE_DELETE = "Set your time zone in intervals.icu to delete workouts."

    private val RACE_CATEGORIES = setOf(CalendarEvent.RACE_A, CalendarEvent.RACE_B, CalendarEvent.RACE_C)

    /**
     * Whether loose [event] reads as a race, which is fixed: named or labelled a race, or dated on a race event's day
     * among [events] (a RACE_A/B/C event of a run type or none), as [CalendarWorkouts.schedule] reads it (review RR-2).
     */
    fun isRace(
        event: CalendarEvent,
        events: List<CalendarEvent>,
    ): Boolean =
        WorkoutClassifier.isLabelledRace(PlanWorkout(event.id, CalendarWorkouts.FOLDER_ID, 0, event.name, event.description, event.doc)) ||
            events.any { it.category in RACE_CATEGORIES && (it.type == null || it.type in RUN_TYPES) && it.date == event.date }

    /**
     * [input] checked: without a time zone nothing else is judged; else the workout must still be loose and not a race,
     * neither it nor the destination before today, neither today once the athlete has run, and the destination no
     * RACE_A/B/C day, no race workout's day and holding no WORKOUT but one loose workout, which it swaps with. A plan
     * workout there is refused: a loose workout swaps only with another loose one (decision, request 2026-12-07).
     */
    fun check(input: LooseEditInput): LooseEditCheck {
        val event = input.event
        val today = input.today ?: return LooseEditCheck(listOf(noTimeZone(input)), null, emptyList())
        val to = input.destination
        var partner: CalendarEvent? = null
        val blocks =
            buildList {
                if (!CalendarWorkouts.isLoose(event, input.planned)) add(NOT_LOOSE)
                if (isRace(event, input.events)) add(MoveCheck.RACE_FIXED)
                if (event.date < today || (to != null && to < today)) add(MoveCheck.PAST)
                if (input.ranToday && (event.date == today || to == today)) add(MoveCheck.RAN_TODAY)
                if (to == null) return@buildList
                if (to == event.date) add(SAME_DAY)
                input.events
                    .filter { it.category in RACE_CATEGORIES && to in it.date..it.lastDate }
                    .forEach { add("Race day (${it.name})") }
                val holders = input.events.filter { it.category == CalendarEvent.WORKOUT && it.date == to && it.id != event.id }
                val races = holders.filter { it.type in RUN_TYPES && isRace(it, input.events) }
                races.forEach { add("Race day (${it.name})") }
                val single = holders.singleOrNull()
                when {
                    holders.isEmpty() || races.isNotEmpty() -> Unit
                    single != null && CalendarWorkouts.isLoose(single, input.planned) -> partner = single
                    single != null && (single.planFolderId != null || single.planWorkoutId != null || single.id in input.planned) ->
                        add(PLAN_SWAP)
                    else -> add(OCCUPIED)
                }
            }.distinct()
        val changes =
            to
                ?.let { destination ->
                    listOf(MoveChange(event.id, event.id, event.name, event.date, destination)) +
                        listOfNotNull(partner?.let { MoveChange(it.id, it.id, it.name, destination, event.date) })
                }.orEmpty()
        return LooseEditCheck(blocks, partner, changes)
    }

    private fun noTimeZone(input: LooseEditInput): String = if (input.destination == null) NO_TIME_ZONE_DELETE else MoveCheck.NO_TIME_ZONE

    /**
     * The planned distance of each Monday–Sunday week [changes] (or the deletion of [deleted]) touches, before and after,
     * from the run WORKOUT events of [events] as the calendar's week column reads them (an event's distance, else its
     * distance target); a week with no planned distance either way is left out.
     */
    fun weekVolumes(
        events: List<CalendarEvent>,
        changes: List<MoveChange>,
        deleted: CalendarEvent? = null,
    ): List<MoveWeekVolume> {
        val runs = events.filter { it.category == CalendarEvent.WORKOUT && it.type in RUN_TYPES }
        val distance = { e: CalendarEvent -> e.distanceM ?: e.distanceTargetM ?: 0.0 }
        val moved = changes.associate { it.workoutId to it.to }
        val after =
            runs
                .filter { it.id != deleted?.id }
                .map { e -> (moved[e.id] ?: e.date) to distance(e) }
        val before = runs.map { it.date to distance(it) }
        val mondays =
            (changes.flatMap { listOf(it.from, it.to) } + listOfNotNull(deleted?.date))
                .map(::mondayOnOrBefore)
                .distinct()
                .sorted()
        val volume = { days: List<Pair<LocalDate, Double>>, monday: LocalDate ->
            days.filter { mondayOnOrBefore(it.first) == monday }.sumOf { it.second }
        }
        return mondays
            .map { MoveWeekVolume(it, volume(before, it), volume(after, it)) }
            .filter { it.before > 0.0 || it.after > 0.0 }
    }

    /**
     * The calendar-workout findings ([RulesEngine.analyseCalendar]) the edit would bring that the calendar as read does
     * not have: each suggestion of [after] whose finding is not among [before]'s, one row per finding. Only what moving
     * or deleting a workout changes is judged: back-to-back hard days, away, unavailable and limited days (each by its
     * workout and date), a week over its volume limit and a long run over its share of the week (each by its week), and a
     * run over the per-run step (by its workout). Paces, a layoff's return and an open injury do not depend on the date
     * and are left out. A finding only warns: nothing stores it, and the Suggestions page raises it once the edit is saved.
     */
    fun newFindings(
        before: List<Suggestion>,
        after: List<Suggestion>,
    ): List<MoveViolation> {
        val seen = before.mapNotNull(::finding).toSet()
        return after
            .mapNotNull { s -> finding(s)?.let { it to s } }
            .filter { (f, _) -> f !in seen }
            .groupBy({ it.first }, { it.second })
            .map { (f, suggestions) ->
                val first = suggestions.first()
                MoveViolation(
                    label = f.label,
                    reason = first.reason,
                    weekMonday = f.week,
                    workoutIds = suggestions.mapNotNull { it.targetWorkoutId }.toSet(),
                    problem = first.problem ?: f.label,
                )
            }
    }

    /** What a suggestion finds, as [newFindings] compares them: its label and what it is about. */
    private data class Finding(
        val label: String,
        val workoutId: Long?,
        val date: LocalDate?,
        val week: LocalDate?,
    )

    private fun finding(s: Suggestion): Finding? {
        val date = s.targetDate
        val week = date?.let(::mondayOnOrBefore)
        return when {
            s.ruleId == RuleIds.HARD_DAYS -> Finding(BACK_TO_BACK, s.targetWorkoutId, date, null)
            s.ruleId == RuleIds.AWAY -> Finding(MoveCheck.UNAVAILABLE_DAY, s.targetWorkoutId, date, null)
            s.ruleId == RuleIds.LIMITED -> Finding(MoveCheck.LIMITED_DAY, s.targetWorkoutId, date, null)
            s.ruleId == Rule.R1.id && s.problem == VolumeRules.RUN_ABOVE_RISE ->
                Finding(
                    VolumeRules.RUN_ABOVE_RISE,
                    s.targetWorkoutId,
                    null,
                    null,
                )
            s.ruleId == Rule.R1.id -> Finding(checkNotNull(Rule.R1.violation), null, null, week)
            s.ruleId == Rule.R2.id -> Finding(checkNotNull(Rule.R2.violation), null, null, week)
            else -> null
        }
    }

    private const val BACK_TO_BACK = "Back-to-back hard days"
}
