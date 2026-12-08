package com.runningcoach.domain

import com.runningcoach.domain.rules.VolumeRules
import kotlinx.datetime.LocalDate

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
     * workout there is refused: a loose workout swaps only with another loose one (decision, request 2026-12-07). The
     * partner of a swap lands on the workout's own day, which is held to the same blocks as a destination (review LEC-1).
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
                val landing = landing(input, to, setOf(event.id))
                landing.raceNames.forEach { add("Race day ($it)") }
                val single = landing.holders.singleOrNull()
                when {
                    landing.holders.isEmpty() || landing.races -> Unit
                    single != null && CalendarWorkouts.isLoose(single, input.planned) -> partner = single
                    single != null && isPlanned(single, input.planned) -> add(PLAN_SWAP)
                    else -> add(OCCUPIED)
                }
                // The partner lands on the workout's own day, which must take it as a destination would, with only the two moving;
                // its refusals name that day, not the one chosen (review RR-1).
                partner?.let { p ->
                    val back = landing(input, event.date, setOf(event.id, p.id))
                    back.raceNames.forEach { add(swapOntoRace(p, event.date, it)) }
                    when {
                        back.holders.isEmpty() || back.races -> Unit
                        back.holders.any { isPlanned(it, input.planned) } -> add(swapOnto(p, event.date, "a plan workout"))
                        else -> add(swapOnto(p, event.date, "another workout"))
                    }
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

    /** Why a swap is refused when its [partner] would land on [day], the workout's own, which holds [what]. */
    fun swapOnto(
        partner: CalendarEvent,
        day: LocalDate,
        what: String,
    ): String = "Swapping would put ${partner.name} on ${formatShortDate(day)}, which holds $what; move this workout to a free day instead."

    /** Why a swap is refused when its [partner] would land on [day], the workout's own, a race day of [race]. */
    fun swapOntoRace(
        partner: CalendarEvent,
        day: LocalDate,
        race: String,
    ): String =
        "Swapping would put ${partner.name} on a race day ($race, ${formatShortDate(day)}); move this workout to a free day instead."

    /**
     * What [day] holds for a workout landing on it, the events in [moving] left out: the name of each RACE_A/B/C event
     * covering it and each race workout on it ([raceNames]), whether any race workout is there ([races]), and its other
     * WORKOUTs ([holders]).
     */
    private fun landing(
        input: LooseEditInput,
        day: LocalDate,
        moving: Set<Long>,
    ): Landing {
        val raceEvents = input.events.filter { it.category in RACE_CATEGORIES && day in it.date..it.lastDate }
        val holders = input.events.filter { it.category == CalendarEvent.WORKOUT && it.date == day && it.id !in moving }
        val races = holders.filter { it.type in RUN_TYPES && isRace(it, input.events) }
        return Landing((raceEvents + races).map { it.name }, races.isNotEmpty(), holders)
    }

    private class Landing(
        val raceNames: List<String>,
        val races: Boolean,
        val holders: List<CalendarEvent>,
    )

    /** Whether [event] is a plan's: linked to one, or mapped by its record to a moved workout ([planned]). */
    private fun isPlanned(
        event: CalendarEvent,
        planned: Set<Long>,
    ): Boolean = event.planFolderId != null || event.planWorkoutId != null || event.id in planned

    private fun noTimeZone(input: LooseEditInput): String = if (input.destination == null) NO_TIME_ZONE_DELETE else MoveCheck.NO_TIME_ZONE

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
                    reason = first.findingText ?: first.reason,
                    weekMonday = f.week,
                    workoutIds = suggestions.mapNotNull { it.subjectWorkoutId ?: it.targetWorkoutId }.toSet(),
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
        // An advisory names no target, so a finding is read by what it is about.
        val date = s.subjectDate ?: s.targetDate
        val week = date?.let(::mondayOnOrBefore)
        return when {
            s.ruleId == RuleIds.HARD_DAYS -> Finding(BACK_TO_BACK, s.subjectWorkoutId ?: s.targetWorkoutId, date, null)
            s.ruleId == RuleIds.AWAY -> Finding(MoveCheck.UNAVAILABLE_DAY, s.subjectWorkoutId ?: s.targetWorkoutId, date, null)
            s.ruleId == RuleIds.LIMITED -> Finding(MoveCheck.LIMITED_DAY, s.subjectWorkoutId ?: s.targetWorkoutId, date, null)
            s.ruleId == Rule.R1.id && s.problem == VolumeRules.RUN_ABOVE_RISE ->
                Finding(
                    VolumeRules.RUN_ABOVE_RISE,
                    s.subjectWorkoutId ?: s.targetWorkoutId,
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
