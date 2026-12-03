package com.runningcoach.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.runningcoach.domain.DATE_LOCALE
import com.runningcoach.domain.DAY_MONTH_YEAR
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.MISSING
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WEEKDAY_DAY_MONTH
import com.runningcoach.domain.formatDuration
import com.runningcoach.domain.formatMinutes
import com.runningcoach.domain.formatOneDecimal
import com.runningcoach.domain.paceSecPerMi
import java.time.format.DateTimeFormatter
import kotlin.math.roundToLong

/** The unit distances and paces are shown in. */
enum class Units(
    val distanceLabel: String,
    /** Metres in one of this unit. */
    val metres: Double,
) {
    MILES("mi", METERS_PER_MILE),
    KILOMETRES("km", 1000.0),
    ;

    /** [distanceM] as a number in this unit. */
    fun of(distanceM: Double): Double = distanceM / metres

    /** [value] in this unit as metres; the inverse of [of]. */
    fun toMetres(value: Double): Double = value * metres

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

/** The date patterns every screen shows dates in, all in [DATE_LOCALE]; date fields use [formatDisplayDate]. */
object Dates {
    /** `9 Dec` */
    val dayMonth: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", DATE_LOCALE)

    /** `9 Dec 2026` */
    val dayMonthYear: DateTimeFormatter = DAY_MONTH_YEAR

    /** `Wed 9` */
    val weekdayDay: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d", DATE_LOCALE)

    /** `Wed 9 Dec` */
    val weekdayDayMonth: DateTimeFormatter = WEEKDAY_DAY_MONTH

    /** `14:05` */
    val time: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", DATE_LOCALE)

    /** `December 2026` */
    val monthYear: DateTimeFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", DATE_LOCALE)
}

/** A run's figures as table cells; a missing figure is [MISSING]. */
data class RunCells(
    val date: String,
    val name: String,
    val distance: String,
    val time: String,
    val pace: String,
    val heartRate: String,
)

/** [run]'s table cells in [units]; the pace has no unit label, the column head carries it. */
fun runCells(
    run: RunActivity,
    units: Units,
): RunCells =
    RunCells(
        date = run.startDateLocal.format(Dates.dayMonth),
        name = run.name ?: run.type ?: "Run",
        distance = run.distanceM?.let(units::distanceWithUnit) ?: MISSING,
        time = run.movingTimeSec?.let { formatDuration(it.toLong()) } ?: MISSING,
        pace = run.paceSecPerMi?.let(units::paceValue) ?: MISSING,
        heartRate = run.averageHeartrate?.let { "${it.roundToLong()} bpm" } ?: MISSING,
    )
