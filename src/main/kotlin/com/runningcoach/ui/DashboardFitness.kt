package com.runningcoach.ui

import com.runningcoach.domain.MISSING
import com.runningcoach.domain.WellnessRecord
import com.runningcoach.domain.formatOneDecimal
import java.time.LocalDate
import kotlin.math.roundToLong

/** Weeks before today the Fitness card shows. */
const val FITNESS_WEEKS_BACK = 6L

/** Weeks after today the Fitness card shows, as intervals.icu projects them from the planned workouts. */
const val FITNESS_WEEKS_AHEAD = 2L

/** The legend line of the days after today, which intervals.icu projects, never the app. */
const val PROJECTED_LABEL = "Projected by intervals.icu"

// intervals.icu's wellness fields for fitness (CTL), fatigue (ATL) and the ramp rate.
private const val FITNESS_KEY = "ctl"
private const val FATIGUE_KEY = "atl"
private const val RAMP_RATE_KEY = "rampRate"

/** One day of intervals.icu's own fitness: [fitness] (`ctl`), [fatigue] (`atl`) and its [rampRate], if recorded. */
data class FitnessDay(
    val date: LocalDate,
    val fitness: Double,
    val fatigue: Double,
    val rampRate: Double?,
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
                FitnessDay(r.date, fitness, fatigue, r.values[RAMP_RATE_KEY])
            }
    return FitnessView(today, days)
}

/** Fitness, fatigue or form as intervals.icu writes it: a whole number. */
fun fitnessFigure(value: Double): String = "${value.roundToLong()}"

/** A ramp rate as intervals.icu writes it, to one decimal; [MISSING] without one. */
fun rampRateFigure(value: Double?): String = value?.let(::formatOneDecimal) ?: MISSING

/** The last projected day's figures, which manual check M6 compares with intervals.icu; null with no projection. */
fun projectedText(view: FitnessView): String? =
    view.projected.lastOrNull()?.let {
        "${it.date.format(Dates.weekdayDayMonth)}, projected: Fitness ${fitnessFigure(it.fitness)} · " +
            "Fatigue ${fitnessFigure(it.fatigue)} · Form ${fitnessFigure(it.form)}"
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

/** What the Fitness card says with no day to show: that it could not be read, is being read, or holds nothing. */
internal fun fitnessEmptyText(state: DashboardState): String =
    when {
        state.fitness == null && state.error != null -> "Fitness could not be read from intervals.icu."
        state.fitness == null -> "Reading fitness…"
        else -> "No fitness on record in intervals.icu for these weeks."
    }
