package com.runningcoach.domain

import kotlinx.datetime.toJavaLocalDate
import java.time.LocalDate

/**
 * What a validated plan builds toward, with what its [type] needs (SPEC §3): a Race plan its race's [Race.date] and
 * [Race.distanceM]; a Base plan its [Base.weeks] full weeks (AC 110); a Post-race plan the [PostRace.race] it recovers
 * from (AC 122). The [PlanType] answers every per-type question.
 */
sealed interface PlanGoal {
    val type: PlanType

    /**
     * The plan's weeks when it starts on [start], counted from the Monday on or before it as a spec counts them: through
     * race week or the last recovery day's week, else the lead-in plus a Base plan's weeks or a Maintenance plan's.
     */
    fun weeks(start: LocalDate): Int {
        val leadIn = leadInWeeks(mondayOnOrBefore(start), start)
        return when (this) {
            is Race -> PlanRequestValidator.planWeeks(start, date)
            is Base -> leadIn + this.weeks
            Maintenance -> leadIn + PlanRequestValidator.MAINTENANCE_WEEKS
            is PostRace -> PlanRequestValidator.planWeeks(start, race.lastRecoveryDay.toJavaLocalDate())
        }
    }

    /**
     * The plan's last day when it starts on [start]: race day, a Post-race plan's last recovery day (AC 128), or the
     * Sunday of the last of [weeks] for a plan without a race.
     */
    fun lastDay(start: LocalDate): LocalDate =
        when (this) {
            is Race -> date
            is PostRace -> race.lastRecoveryDay.toJavaLocalDate()
            is Base, Maintenance -> mondayOnOrBefore(start).plusWeeks(weeks(start).toLong()).minusDays(1)
        }

    data class Race(
        val date: LocalDate,
        val distanceM: Double,
    ) : PlanGoal {
        override val type: PlanType get() = PlanType.RACE
    }

    data class Base(
        val weeks: Int,
    ) : PlanGoal {
        override val type: PlanType get() = PlanType.BASE
    }

    data object Maintenance : PlanGoal {
        override val type: PlanType get() = PlanType.MAINTENANCE
    }

    data class PostRace(
        val race: RecoveryRace,
    ) : PlanGoal {
        override val type: PlanType get() = PlanType.POST_RACE
    }
}

/**
 * The [PlanGoal] a [PlanRequest] asks for, as entered: a Race goal's [Race.date] is null until chosen; a Base goal runs
 * [Base.weeks] full weeks; a Post-race goal's [PostRace.race] is null until its race day is chosen, and its [PostRace.vRace]
 * is the current volume as of race day in the method's unit (SPEC AC 127), null when the caller has none and a typed
 * current volume stands in. Validation reports each missing value; a validated goal keeps no V_race, which becomes the
 * spec's current volume.
 */
sealed interface PlanGoalInput {
    val type: PlanType

    /** The goal this input validates to; null while its race date or race day is still to be chosen. */
    fun goal(): PlanGoal? =
        when (this) {
            is Race -> date?.let { PlanGoal.Race(it, distanceM) }
            is Base -> PlanGoal.Base(weeks)
            Maintenance -> PlanGoal.Maintenance
            is PostRace -> race?.let(PlanGoal::PostRace)
        }

    data class Race(
        val date: LocalDate?,
        val distanceM: Double,
    ) : PlanGoalInput {
        override val type: PlanType get() = PlanType.RACE
    }

    data class Base(
        val weeks: Int = PlanRequestValidator.DEFAULT_BASE_WEEKS,
    ) : PlanGoalInput {
        override val type: PlanType get() = PlanType.BASE
    }

    data object Maintenance : PlanGoalInput {
        override val type: PlanType get() = PlanType.MAINTENANCE
    }

    data class PostRace(
        val race: RecoveryRace?,
        val vRace: Double?,
    ) : PlanGoalInput {
        override val type: PlanType get() = PlanType.POST_RACE
    }

    companion object {
        /**
         * The goal a plan-type selector's [type] stands for, read from the form's fields for it: [raceDate] and
         * [raceDistanceM] for a Race plan, [baseWeeks] for a Base plan, and [postRace] with its [vRace] for a Post-race
         * plan. The other types' fields are ignored, so switching types keeps them.
         */
        fun of(
            type: PlanType,
            raceDate: LocalDate?,
            raceDistanceM: Double,
            baseWeeks: Int,
            postRace: RecoveryRace?,
            vRace: Double?,
        ): PlanGoalInput =
            when (type) {
                PlanType.RACE -> Race(raceDate, raceDistanceM)
                PlanType.BASE -> Base(baseWeeks)
                PlanType.MAINTENANCE -> Maintenance
                PlanType.POST_RACE -> PostRace(postRace, vRace)
            }
    }
}
