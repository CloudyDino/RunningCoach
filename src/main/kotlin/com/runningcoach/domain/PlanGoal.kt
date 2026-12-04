package com.runningcoach.domain

import java.time.LocalDate

/**
 * What a validated plan builds toward, with what its [type] needs (SPEC §3): a Race plan its race's [Race.date] and
 * [Race.distanceM]; a Base plan its [Base.weeks] full weeks (AC 110); a Post-race plan the [PostRace.race] it recovers
 * from (AC 122). The [PlanType] answers every per-type question.
 */
sealed interface PlanGoal {
    val type: PlanType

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
            baseWeeks: Int = PlanRequestValidator.DEFAULT_BASE_WEEKS,
            postRace: RecoveryRace? = null,
            vRace: Double? = null,
        ): PlanGoalInput =
            when (type) {
                PlanType.RACE -> Race(raceDate, raceDistanceM)
                PlanType.BASE -> Base(baseWeeks)
                PlanType.MAINTENANCE -> Maintenance
                PlanType.POST_RACE -> PostRace(postRace, vRace)
            }
    }
}
