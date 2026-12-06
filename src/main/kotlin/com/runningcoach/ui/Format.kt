package com.runningcoach.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.runningcoach.domain.DATE_LOCALE
import com.runningcoach.domain.DAY_MONTH
import com.runningcoach.domain.DAY_MONTH_YEAR
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.ReadinessSignal
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.SECONDS_PER_HOUR
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WEEKDAY_DAY_MONTH
import com.runningcoach.domain.formatDecimal
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatMinutes
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.paceSecPerMi
import kotlinx.datetime.toJavaLocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

/** The unit distances and paces are shown in, and a new plan is written in ([distanceUnit], QA-6). */
enum class Units(
    val distanceLabel: String,
    /** Metres in one of this unit. */
    val metres: Double,
    /** The unit a plan built while this is the display unit is written in. */
    val distanceUnit: DistanceUnit,
) {
    MILES("mi", METERS_PER_MILE, DistanceUnit.MI),
    KILOMETRES("km", 1000.0, DistanceUnit.KM),
    ;

    /** [distanceM] as a number in this unit. */
    fun of(distanceM: Double): Double = distanceM / metres

    /** [distanceM] in this unit, one decimal place, without the label. */
    fun distance(distanceM: Double): String = formatOneDecimal(distanceM / metres)

    /** [distanceM] with its label, for example `7.4 mi`. */
    fun distanceWithUnit(distanceM: Double): String = "${distance(distanceM)} $distanceLabel"

    /** A sec/mi pace as `m:ss` in this unit, without the label. */
    fun paceValue(secPerMi: Double): String = formatDuration((secPerMi * metres / METERS_PER_MILE).roundToLong())

    /** A sec/mi pace as `m:ss /mi` or `m:ss /km`. */
    fun pace(secPerMi: Double): String = "${paceValue(secPerMi)} /$distanceLabel"

    /** A pace band as `m:ss–m:ss /mi`, or one pace when both ends show the same. */
    fun paceRange(
        fastSecPerMi: Double,
        slowSecPerMi: Double,
    ): String {
        val fast = paceValue(fastSecPerMi)
        val slow = paceValue(slowSecPerMi)
        return if (fast == slow) pace(fastSecPerMi) else "$fast–${pace(slowSecPerMi)}"
    }
}

val LocalUnits = staticCompositionLocalOf { Units.MILES }

/** A plan volume in [unit] (metres or seconds) as shown: a distance in these units with its label, a time in minutes. */
fun Units.volume(
    unit: VolumeUnit,
    volume: Double,
): String =
    when (unit) {
        VolumeUnit.DISTANCE_M -> distanceWithUnit(volume)
        VolumeUnit.TIME_SEC -> formatMinutes(volume)
    }

/**
 * A readiness note's figure for the athlete's [value] of [signal] (SPEC AC 160): a distance to one decimal, `6.0 mi`;
 * a weekly time in hours to one decimal; runs and weeks as counts.
 */
fun Units.readinessValue(
    signal: ReadinessSignal,
    value: Double,
): String =
    when (signal) {
        ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN -> distanceWithUnit(value)
        ReadinessSignal.WEEKLY_TIME -> "${formatOneDecimal(value / SECONDS_PER_HOUR)} h"
        ReadinessSignal.RUNS_PER_WEEK, ReadinessSignal.HISTORY_WEEKS -> formatDecimal(value)
    }

/** A readiness note's figure for a threshold [value] of [signal] (SPEC AC 160): as [readinessValue], in whole units, `25 mi`. */
fun Units.readinessThreshold(
    signal: ReadinessSignal,
    value: Double,
): String =
    when (signal) {
        ReadinessSignal.WEEKLY_DISTANCE, ReadinessSignal.LONGEST_RUN -> "${of(value).roundToLong()} $distanceLabel"
        ReadinessSignal.WEEKLY_TIME -> "${(value / SECONDS_PER_HOUR).roundToLong()} h"
        ReadinessSignal.RUNS_PER_WEEK, ReadinessSignal.HISTORY_WEEKS -> formatDecimal(value)
    }

/** The date patterns every screen shows dates in, all in [DATE_LOCALE]; date fields use [formatDisplayDate]. */
object Dates {
    /** `9 Dec` */
    val dayMonth: DateTimeFormatter = DAY_MONTH

    /** `9 Dec 2026` */
    val dayMonthYear: DateTimeFormatter = DAY_MONTH_YEAR

    /** `Wed 9` */
    val weekdayDay: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d", DATE_LOCALE)

    /** `Wed 9 Dec` */
    val weekdayDayMonth: DateTimeFormatter = WEEKDAY_DAY_MONTH

    /** `Sun 21 Mar 2027` */
    val weekdayDayMonthYear: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy", DATE_LOCALE)

    /** `14:05` */
    val time: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", DATE_LOCALE)

    /** `December 2026` */
    val monthYear: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", DATE_LOCALE)

    /** `Dec 2026` */
    val shortMonthYear: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM yyyy", DATE_LOCALE)
}

/** How a run's elapsed time is labelled beside its moving pace: the Recent runs head, the drawer's "1:10:00 elapsed" (COR-3). */
const val ELAPSED = "elapsed"

/** A run's figures as table cells; a missing figure is [MISSING]. */
data class RunCells(
    val date: String,
    val name: String,
    val distance: String,
    val time: String,
    val pace: String,
    val heartRate: String,
)

/**
 * [run]'s table cells in [units]; the pace has no unit label, the column head carries it. The time is the run's elapsed
 * time, stops included, as a race clock reads it and as the fitness anchor is timed (AC 17), so a race shows one time in
 * Recent runs, the hard-efforts list, the anchor card and the calendar (QA-15); the pace is its moving pace, as
 * intervals.icu shows it, so wherever the two sit side by side the time is labelled elapsed ([ELAPSED], COR-3). A run
 * with no elapsed time shows its moving time.
 */
fun runCells(
    run: RunActivity,
    units: Units,
): RunCells =
    RunCells(
        date = run.startDateLocal.toJavaLocalDateTime().format(Dates.dayMonth),
        name = run.name ?: run.type ?: "Run",
        distance = run.distanceM?.let(units::distanceWithUnit) ?: MISSING,
        time = (run.elapsedTimeSec ?: run.movingTimeSec)?.let { formatDuration(it.toLong()) } ?: MISSING,
        pace = run.paceSecPerMi?.let(units::paceValue) ?: MISSING,
        heartRate = run.averageHeartrate?.let { "${it.roundToLong()} bpm" } ?: MISSING,
    )
