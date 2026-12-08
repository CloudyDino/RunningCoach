package com.runningcoach.ui

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.countOf
import com.runningcoach.domain.formatDuration
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format

/** The goal race a season strip counts down to: its [date], [distanceM] and [goalSec], each of the last two when known. */
data class SeasonRace(
    val date: LocalDate,
    val distanceM: Double? = null,
    val goalSec: Int? = null,
)

/** One plan week on the season ribbon: its [phase], whether it is [race] week, a [down] week, and [past] (before this week). */
data class SeasonWeek(
    val phase: PlanPhaseName,
    val race: Boolean = false,
    val down: Boolean = false,
    val past: Boolean = false,
)

/** A label under the season ribbon: [text] under weeks [first] to [last]. */
data class PhaseSpan(
    val text: String,
    val first: Int,
    val last: Int,
) {
    val weeks: Int get() = last - first + 1
}

/**
 * The Dashboard's season strip for the applied plan [planName], which starts on [start]: its [weeks], [current], the
 * index of this week (null before or after the plan), [weekNumber] of [fullWeeks] as the plan numbers them (null in a
 * lead-in week), the [race] still ahead and the [daysToGo] to it (both null without one), and the [weeksLeft], this week
 * included.
 */
data class Season(
    val planName: String,
    val start: LocalDate,
    val weeks: List<SeasonWeek>,
    val current: Int?,
    val weekNumber: Int?,
    val fullWeeks: Int,
    val race: SeasonRace?,
    val daysToGo: Long?,
    val weeksLeft: Int,
) {
    /** The ribbon's labels: one at the start of each run of weeks in the same phase, race week its own. */
    val spans: List<PhaseSpan>
        get() =
            weeks.indices.fold(emptyList()) { acc, i ->
                val text = spanText(weeks[i])
                val last = acc.lastOrNull()
                if (last != null && last.text == text) acc.dropLast(1) + last.copy(last = i) else acc + PhaseSpan(text, i, i)
            }

    /** The marker over this week: "you · wk 2", or "you · lead-in" in a lead-in week; null outside the plan. */
    val marker: String? get() = current?.let { "you · ${weekNumber?.let { n -> "wk $n" } ?: "lead-in"}" }

    /** Where the athlete is: "Week 2 of 16 · base", "Lead-in week · base", "Starts Mon 4 Jan" or "Plan finished". */
    val position: String
        get() {
            val i = current ?: return if (weeksLeft > 0) "Starts ${start.format(Dates.weekdayDayMonth)}" else "Plan finished"
            val week = weeks[i]
            val phase = if (week.race) "race week" else phaseLabel(week.phase).lowercase()
            return "${weekNumber?.let { "Week $it of $fullWeeks" } ?: "Lead-in week"} · $phase"
        }

    /** The weeks left as the strip's figure without a race: "12 weeks left", "1 week left". */
    val weeksLeftText: String get() = "${countOf(weeksLeft, "week")} left"

    /** The countdown's figure and unit: "102" and "days", "1" and "day", or "Race day" alone; null without a race ahead. */
    val countdown: Pair<String, String?>?
        get() = daysToGo?.let { if (it == 0L) "Race day" to null else "$it" to if (it == 1L) "day" else "days" }

    private fun spanText(week: SeasonWeek): String = if (week.race) "Race" else phaseLabel(week.phase)
}

/** The race's distance and goal in [units], as in "Half marathon · goal 1:45:00"; either alone, or null with neither. */
fun SeasonRace.detail(units: Units): String? =
    listOfNotNull(distanceM?.let { distanceLabel(it, units) }, goalSec?.let { "goal ${formatDuration(it.toLong())}" })
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" · ")

/**
 * Each week's phase in a plan whose weeks hold [volumes], read from the volume curve as the plan builder lays it out
 * (`PlanGenerator.phase`): without a race in week [raceWeek], every week is Base. With one, the peak is the last highest
 * training week before race week, Base runs until the first week above the first full week's volume, Build from then
 * to the peak, and Taper after it; the [leadIn] weeks are Base.
 */
fun planPhases(
    volumes: List<Double>,
    raceWeek: Int?,
    leadIn: Int = 0,
): List<PlanPhaseName> {
    val training = raceWeek?.let { (leadIn until it.coerceAtMost(volumes.size)) }
    if (training == null || training.isEmpty()) {
        return volumes.indices.map { if (raceWeek != null && it >= raceWeek) PlanPhaseName.TAPER else PlanPhaseName.BASE }
    }
    val top = training.maxOf { volumes[it] }
    val peak = training.last { volumes[it] == top }
    val rise = training.firstOrNull { volumes[it] > volumes[training.first] } ?: peak
    return volumes.indices.map { i ->
        when {
            i > peak -> PlanPhaseName.TAPER
            i == peak -> PlanPhaseName.PEAK
            i >= rise -> PlanPhaseName.BUILD
            else -> PlanPhaseName.BASE
        }
    }
}

/**
 * The season strip of the plan [planName] applied from [start], whose weeks hold [volumes], on [today]: phases from
 * [planPhases], race week where [race] falls in the plan, [downWeeks] (week indexes) dimmed and the weeks before this
 * one past. Weeks are counted from [start] and numbered after the [leadIn] weeks, as `planWeek` numbers them. A race
 * before [today] is no longer counted down to. Null for a plan with no weeks.
 */
fun season(
    planName: String,
    start: LocalDate,
    volumes: List<Double>,
    today: LocalDate,
    race: SeasonRace? = null,
    leadIn: Int = 0,
    downWeeks: Set<Int> = emptySet(),
): Season? {
    if (volumes.isEmpty()) return null
    val raceWeek = race?.let { weekIndex(start, it.date) }?.takeIf { it in volumes.indices }
    val phases = planPhases(volumes, raceWeek, leadIn)
    val todayIndex = weekIndex(start, today)
    val current = todayIndex.takeIf { it in volumes.indices }
    val ahead = race?.takeIf { it.date >= today }
    return Season(
        planName = planName,
        start = start,
        weeks = phases.mapIndexed { i, p -> SeasonWeek(p, race = i == raceWeek, down = i in downWeeks, past = i < todayIndex) },
        current = current,
        weekNumber = current?.let { it + 1 - leadIn }?.takeIf { it >= 1 },
        fullWeeks = volumes.size - leadIn,
        race = ahead,
        daysToGo = ahead?.let { today.daysTo(it.date) },
        weeksLeft = (volumes.size - todayIndex.coerceAtLeast(0)).coerceAtLeast(0),
    )
}

/** The week of a plan starting on [start] that holds [date], counted from 0; negative before the plan. */
private fun weekIndex(
    start: LocalDate,
    date: LocalDate,
): Int = start.daysTo(date).floorDiv(DAYS_PER_WEEK).toInt()

private const val DAYS_PER_WEEK = 7L

/**
 * The season strip of [plan], named [name]: its race is [record]'s goal race, else the plan's race workout, with
 * the record's distance and goal; down weeks are the record's.
 */
internal fun seasonOf(
    plan: AnalysedPlan,
    name: String?,
    record: PlanRecord?,
    today: LocalDate,
): Season? {
    val start = plan.folder.startDate ?: return null
    val raceDate =
        record?.goalRaceDate?.let(LocalDate::parse)
            ?: plan.workouts
                .filter { it.kind == WorkoutKind.RACE }
                .minOfOrNull { it.date }
    val race =
        raceDate?.let { date ->
            SeasonRace(date, record?.raceDistanceMeters?.takeIf { record.goalRaceDate != null }, record?.goalTimeSec)
        }
    return season(
        name ?: "Plan",
        start,
        (0 until plan.weekCount).map(plan::weekVolume),
        today,
        race,
        plan.leadInWeeks,
        record?.downWeekIndexes.orEmpty().toSet(),
    )
}
