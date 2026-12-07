package com.runningcoach.domain

import kotlinx.datetime.toKotlinLocalDate
import java.time.DayOfWeek
import java.time.LocalDate

/**
 * How a run on a held day is kept (SPEC AC 32–37, 50–52, 58): one easy run of at most [capUnits] whole units (null: no
 * cap), carrying the method's extra only when [extra]. [dated] when a dated span or return window holds the day, not
 * only its limited weekday (AC 233).
 */
internal class Hold(
    val capUnits: Int?,
    val extra: Boolean,
    val dated: Boolean,
)

/**
 * A week's run days around time away and limited days: the [away] ones; those [skip]ped, away or capped under the method
 * minimum (AC 52); each other held day's cap in whole units ([caps]); those whose run carries no extra ([plain]); and
 * every day that may take no long run or session ([blocked], AC 41, 42, 50). [dated] when an away day or a [Hold.dated]
 * day is among them.
 */
internal class Held(
    val away: Set<DayOfWeek>,
    val skip: Set<DayOfWeek>,
    val caps: Map<DayOfWeek, Int>,
    val plain: Set<DayOfWeek>,
    val blocked: Set<DayOfWeek>,
    val dated: Boolean,
) {
    companion object {
        /** A week no time away or limited day touches. */
        val NONE = Held(emptySet(), emptySet(), emptyMap(), emptySet(), emptySet(), dated = false)
    }
}

/**
 * Which of [spec]'s days its time away, limited days, limited weekdays and [returnWindows] hold, and how: the one place
 * the generator decides it, so every week (lead-in, full, taper, down, race, recovery) applies the same [Held]. Caps are
 * in whole rounding units ([ProgressionRule.roundingUnit]); a cap under [minimumUnits] holds no run. V_pre reads
 * [volumes], each full week's volume as the plan ends with it (a down week's the week it replaced), leaving out the
 * [heldWeeks].
 */
internal class HeldDays(
    private val spec: PlanSpec,
    private val schedule: Schedule,
    private val returnWindows: List<ReturnWindow>,
    private val heldWeeks: Set<Int>,
    private val volumes: Map<Int, Double>,
    private val minimumUnits: Int,
    private val eSlowSecPerMi: Double,
) {
    private val volumeUnit = spec.method.volumeUnit

    /** Whether [date] holds no run: an away day other than race day, as the race is exempt (SPEC AC 25, 208). */
    fun away(date: LocalDate): Boolean =
        date.toKotlinLocalDate() != spec.raceDate && spec.availability.at(date.toKotlinLocalDate()).availability == Availability.UNAVAILABLE

    /**
     * How a run on [date] is held, or null when it is not (SPEC AC 32–37, 50–52, 58): on a limited day, a weekday-limited
     * date or a return-window day it is one easy run, capped by the smallest of the day's limited caps
     * ([ProgressionRule.capVolume], AC 13) and its windows' [GradedReturn.cap]s (AC 37); only in a thirds window's last
     * third, and on no limited day, does it keep the method's extra (AC 34). Race day and away days are not held: the
     * race is exempt (AC 208) and an away day holds nothing.
     */
    fun hold(date: LocalDate): Hold? {
        val day = spec.availability.at(date.toKotlinLocalDate())
        if (date.toKotlinLocalDate() == spec.raceDate || day.availability == Availability.UNAVAILABLE) return null
        val weekday = weekdayHold(date.dayOfWeek)
        val datedLimited = day.availability == Availability.LIMITED
        val windows = returnWindows.filter { it.covers(date.toKotlinLocalDate()) }
        if (!datedLimited && weekday == null && windows.isEmpty()) return null
        val caps =
            listOfNotNull(day.capSec?.let(::capUnits), weekday?.capUnits) +
                windows.mapNotNull {
                    GradedReturn.cap(
                        it,
                        date.toKotlinLocalDate(),
                        vPre(it),
                        spec.runsPerWeek,
                        volumeUnit,
                        spec.distanceUnit,
                    )
                }
        return Hold(
            caps.minOrNull(),
            extra = !datedLimited && weekday == null && windows.all { GradedReturn.stridesAllowed(it, date.toKotlinLocalDate()) },
            dated = datedLimited || windows.isNotEmpty(),
        )
    }

    /** How the run pattern's limited weekday [day] holds its run every week, or null when [day] is not one (SPEC AC 58). */
    private fun weekdayHold(day: DayOfWeek): Hold? {
        val weekday = kotlinx.datetime.DayOfWeek.valueOf(day.name)
        return if (weekday in spec.limitedWeekdays) {
            Hold(spec.limitedWeekdays[weekday]?.let(::capUnits), extra = false, dated = false)
        } else {
            null
        }
    }

    /** Week [index]'s [days], dated by [dateIn], around time away and limited days ([Held]). */
    fun held(
        index: Int,
        days: List<DayOfWeek>,
        dateIn: (Int, DayOfWeek) -> LocalDate,
    ): Held =
        held(
            days.filter { away(dateIn(index, it)) }.toSet(),
            days.mapNotNull { day -> hold(dateIn(index, day))?.let { day to it } }.toMap(),
        )

    /** The run pattern's limited weekdays as every week holds them, before any dated span or window (SPEC AC 58). */
    val weekdays: Held = held(emptySet(), schedule.runDays.mapNotNull { day -> weekdayHold(day)?.let { day to it } }.toMap())

    private fun held(
        away: Set<DayOfWeek>,
        holds: Map<DayOfWeek, Hold>,
    ): Held {
        val tooShort = holds.filterValues { hold -> hold.capUnits?.let { it < minimumUnits } == true }.keys
        return Held(
            away = away,
            skip = away + tooShort,
            caps = (holds - tooShort).mapNotNull { (day, hold) -> hold.capUnits?.let { day to it } }.toMap(),
            plain = holds.filterValues { !it.extra }.keys,
            blocked = away + holds.keys,
            dated = away.isNotEmpty() || holds.values.any { it.dated },
        )
    }

    /** A limited day's [capSec] in whole units (SPEC AC 51). */
    private fun capUnits(capSec: Int): Int = ProgressionRule.capVolume(capSec, volumeUnit, eSlowSecPerMi, spec.distanceUnit)

    /**
     * The volume [window]'s caps are shares of, V_pre (SPEC AC 35): that of the last full week ending before its stretch
     * that holds no away, limited or return-window day, as the plan ends with it; a down week stands for the week it
     * replaced, as it does for the per-run guard (the week with down weeks Off). An earlier stretch's known V_pre
     * ([PlanAvailability.earlierVPre]) comes first, and the plan's current volume when there is none.
     */
    private fun vPre(window: ReturnWindow): Double =
        spec.availability.earlierVPre[window.stretch.first]
            ?: GradedReturn.vPre(volumes, weekIndexFrom(spec.folderStart, window.stretch.first), heldWeeks)
            ?: spec.currentVolume

    companion object {
        /** What [volume] over [days] run days keeps with [away] of them away: n − k of n (SPEC AC 29). */
        fun kept(
            volume: Double,
            days: Int,
            away: Int,
        ): Double = volume * (days - away) / days
    }
}
