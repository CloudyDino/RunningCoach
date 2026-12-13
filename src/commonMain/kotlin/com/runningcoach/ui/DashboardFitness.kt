package com.runningcoach.ui

import com.runningcoach.domain.WellnessRecord
import kotlinx.datetime.LocalDate
import kotlinx.datetime.format
import kotlin.math.roundToLong

/** Weeks before today the Fitness card shows. */
const val FITNESS_WEEKS_BACK = 6L

/** Weeks after today the Fitness card shows, as intervals.icu projects them from the planned workouts. */
const val FITNESS_WEEKS_AHEAD = 2L

// intervals.icu's wellness fields for fitness (CTL) and fatigue (ATL).
private const val FITNESS_KEY = "ctl"
private const val FATIGUE_KEY = "atl"

/** One day of intervals.icu's own fitness: [fitness] (`ctl`) and [fatigue] (`atl`). */
data class FitnessDay(
    val date: LocalDate,
    val fitness: Double,
    val fatigue: Double,
) {
    val form: Double get() = fitness - fatigue
}

/**
 * The Fitness card as of [today]: the [days] with both fitness and fatigue in [fitnessWindow], oldest first; those
 * after today are intervals.icu's projection.
 */
data class FitnessView(
    val today: LocalDate,
    val days: List<FitnessDay>,
    val anchorLabel: String = "Today",
    val projectionLabel: String = "Projected",
    val includeFormZonesInText: Boolean = false,
) {
    val past: List<FitnessDay> get() = days.filter { it.date <= today }
    val projected: List<FitnessDay> get() = days.filter { it.date > today }

    /** The day the card's figures are: today, or the latest day before it on record. */
    val current: FitnessDay? get() = past.lastOrNull()
}

/** The days the Fitness card shows around [today], the athlete's today. */
fun fitnessWindow(today: LocalDate): ClosedRange<LocalDate> = today.minusWeeks(FITNESS_WEEKS_BACK)..today.plusWeeks(FITNESS_WEEKS_AHEAD)

/** The Fitness card from [records] as of [today]; a day missing fitness or fatigue is left out, so a line skips it. */
fun fitnessView(
    records: List<WellnessRecord>,
    today: LocalDate,
): FitnessView {
    val window = fitnessWindow(today)
    val days =
        records
            .filter { it.date in window }
            .sortedBy { it.date }
            .mapNotNull { r ->
                val fitness = r.values[FITNESS_KEY] ?: return@mapNotNull null
                val fatigue = r.values[FATIGUE_KEY] ?: return@mapNotNull null
                FitnessDay(r.date, fitness, fatigue)
            }
    return FitnessView(today, days)
}

/** Fitness, fatigue or form as intervals.icu writes it: a whole number. */
fun fitnessFigure(value: Double): String = "${value.roundToLong()}"

/** [day]'s fitness and fatigue as the card writes them, as in "Fitness 48 · Fatigue 55". */
fun fitnessFatigueText(day: FitnessDay): String = "Fitness ${fitnessFigure(day.fitness)} · Fatigue ${fitnessFigure(day.fatigue)}"

/** The last projected day's figures, which manual check M6 compares with intervals.icu; null with no projection. */
fun projectedText(view: FitnessView): String? =
    view.projected.lastOrNull()?.let {
        val date = it.date.format(Dates.weekdayDayMonth)
        "$date, ${view.projectionLabel.lowercase()}: ${fitnessFatigueText(it)} · Form ${fitnessFigure(it.form)}"
    }

/**
 * What the Fitness chart shows, for a screen reader: its dates, how fitness moved up to the current day and that day's
 * figures, then the last projected day's figures when there is one. Each day's own figures are [fitnessPointText].
 */
fun fitnessChartText(view: FitnessView): String {
    val span =
        view.days.takeIf { it.isNotEmpty() }?.let {
            "Fitness and fatigue, ${it.first().date.format(Dates.dayMonth)} to ${it.last().date.format(Dates.dayMonth)}"
        }
    val first = view.past.firstOrNull()
    val current = view.current
    val trend =
        if (first != null && current != null && first != current) {
            val from = fitnessFigure(first.fitness)
            val to = fitnessFigure(current.fitness)
            val since = "since ${first.date.format(Dates.dayMonth)}"
            when {
                from == to -> "Fitness steady at $to $since"
                current.fitness > first.fitness -> "Fitness up from $from to $to $since"
                else -> "Fitness down from $from to $to $since"
            }
        } else {
            null
        }
    val now =
        current?.let {
            fitnessPointText(
                it,
                projected = false,
                projectedLabel = view.projectionLabel.lowercase(),
                includeFormZone = view.includeFormZonesInText,
            )
        }
    val zones = formZoneSummary(view).takeIf { view.includeFormZonesInText }
    return listOfNotNull(span, trend, now, projectedText(view), zones).joinToString(". ")
}

/** The Form-only chart's image description starts with its series and date span, then names the key zones. */
internal fun formChartText(view: FitnessView): String {
    val span =
        view.days.takeIf { it.isNotEmpty() }?.let {
            "Form, ${it.first().date.format(Dates.dayMonth)} to ${it.last().date.format(Dates.dayMonth)}"
        }
    return listOfNotNull(span, formZoneSummary(view)).joinToString(". ")
}

/** One day of the Fitness chart in words, as in "Wed 3 Mar: fitness 46, fatigue 42, form 4"; a [projected] day says so. */
fun fitnessPointText(
    day: FitnessDay,
    projected: Boolean,
    projectedLabel: String = "projected",
    includeFormZone: Boolean = false,
): String {
    val dayText =
        "${day.date.format(Dates.weekdayDayMonth)}${if (projected) ", $projectedLabel" else ""}: " +
            "fitness ${fitnessFigure(day.fitness)}, fatigue ${fitnessFigure(day.fatigue)}, form ${formFigure(day.form)}"
    return if (includeFormZone) "$dayText (${FormZone.of(day.form).label.lowercase()})" else dayText
}

/** The Form chart's text alternative names the zone at the start, highest-form day, and end of the estimate. */
internal fun formZoneSummary(view: FitnessView): String? {
    val start = view.days.firstOrNull() ?: return null
    val peak = view.days.maxByOrNull { it.form } ?: return null
    val end = view.days.last()

    fun point(
        label: String,
        day: FitnessDay,
    ) = "$label ${FormZone.of(day.form).label.lowercase()} on ${day.date.format(Dates.weekdayDayMonth)}"

    return "Form zones: ${point("start", start)}; ${point("peak", peak)}; ${point("end", end)}"
}

/** intervals.icu's form zones, highest first: each holds a form from its [floor] up to the next zone's. */
enum class FormZone(
    val label: String,
    val floor: Double,
) {
    TRANSITION("Transition", 25.0),
    FRESH("Fresh", 5.0),
    GREY("Grey zone", -10.0),
    OPTIMAL("Optimal", -30.0),
    HIGH_RISK("High risk", Double.NEGATIVE_INFINITY),
    ;

    companion object {
        fun of(form: Double): FormZone = entries.first { form >= it.floor }
    }
}

/** A form as a headline writes it: a whole number with a true minus sign, as in "−7". */
fun formFigure(value: Double): String = fitnessFigure(value).replace('-', '\u2212')

/** The form the summary's zone scale spans; a form beyond it sits at its end. */
val FORM_SCALE: ClosedFloatingPointRange<Double> = -40.0..35.0

/** Each zone's share of [FORM_SCALE] as its low and high form, lowest first. */
val formScaleZones: List<Pair<FormZone, ClosedFloatingPointRange<Double>>> =
    FormZone.entries
        .reversed()
        .zipWithNext()
        .map { (zone, above) -> zone to zone.floor.coerceAtLeast(FORM_SCALE.start)..above.floor } +
        (FormZone.TRANSITION to FormZone.TRANSITION.floor..FORM_SCALE.endInclusive)

/** Where [form] sits along [FORM_SCALE], from 0 at its low end to 1 at its high end. */
fun formScalePosition(form: Double): Float =
    ((form.coerceIn(FORM_SCALE) - FORM_SCALE.start) / (FORM_SCALE.endInclusive - FORM_SCALE.start)).toFloat()

/** What the Fitness card says with no day to show: that it could not be read, is being read, or holds nothing. */
internal fun fitnessEmptyText(state: DashboardState): String =
    when {
        state.fitness == null && state.error != null -> "Fitness could not be read from intervals.icu."
        state.fitness == null -> "Reading fitness…"
        else -> "No fitness on record in intervals.icu for these weeks."
    }
