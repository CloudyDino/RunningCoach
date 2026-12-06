package com.runningcoach.domain

/**
 * What a plan builds toward (SPEC §3): a goal race, a base of volume, steady maintenance, or recovery after a race.
 * Each type answers what its plan's skeleton asks of it; every answer is an exhaustive `when`, so a new type is decided
 * at each one.
 */
enum class PlanType {
    RACE,
    BASE,
    MAINTENANCE,
    POST_RACE,
    ;

    /** Whether the plan ends with the taper weeks and a race week (SPEC AC 53, 111, 118, 126). */
    val hasRace: Boolean
        get() =
            when (this) {
                RACE -> true
                BASE, MAINTENANCE, POST_RACE -> false
            }

    /**
     * Build weeks B of a plan of [fullWeeks] full weeks: F − 1 − [taperWeeks] for a race plan, ending at the peak week
     * before its taper weeks and race week (SPEC AC 53, 144); every full week of a Base plan, building to its target
     * (AC 111), and of a Maintenance plan, held at its flat level (AC 119); none in a Post-race plan, whose recovery
     * weeks are no build (AC 126).
     */
    fun buildWeeks(
        fullWeeks: Int,
        taperWeeks: Int,
    ): Int =
        when (this) {
            RACE -> (fullWeeks - 1 - taperWeeks).coerceAtLeast(0)
            BASE, MAINTENANCE -> fullWeeks
            POST_RACE -> 0
        }

    /**
     * Whether the plan's weekly levels rise along the progression rule (SPEC AC 144, 150); a Maintenance plan's hold at
     * the current volume (AC 119). A Post-race plan's are only recorded for its intent (AC 218), its weeks set by V_race.
     */
    val rises: Boolean
        get() =
            when (this) {
                RACE, BASE, POST_RACE -> true
                MAINTENANCE -> false
            }

    /**
     * Whether the plan's weeks hold long runs, so rule 2 and the verifier's long-run check hold them to the long-run
     * share; a Post-race plan's recovery runs are all easy runs (SPEC AC 126), whatever their sizes.
     */
    val hasLongRuns: Boolean
        get() =
            when (this) {
                RACE, BASE, MAINTENANCE -> true
                POST_RACE -> false
            }

    /** Whether the plan takes down weeks; Maintenance and Post-race plans have none (SPEC AC 87, 118, 126). */
    val hasDownWeeks: Boolean
        get() =
            when (this) {
                RACE, BASE -> true
                MAINTENANCE, POST_RACE -> false
            }

    /**
     * Whether the plan builds to its ceiling, so a ceiling above the safe-ramp peak gets the safe-build notice (SPEC
     * AC 60). A Maintenance plan's ceiling only bounds its hold at the current volume (AC 119), and a Post-race plan has
     * no ceiling (AC 108).
     */
    val buildsToCeiling: Boolean
        get() =
            when (this) {
                RACE, BASE -> true
                MAINTENANCE, POST_RACE -> false
            }

    /**
     * The most quality sessions a week of the plan holds, given the method's [methodMost]: the method's own in a race
     * build week and a Maintenance week (SPEC AC 120, 121), one in a Base plan's quality weeks (AC 116), and none in a
     * Post-race plan (AC 126).
     */
    fun sessionsPerWeek(methodMost: Int): Int =
        when (this) {
            RACE, MAINTENANCE -> methodMost
            BASE -> minOf(1, methodMost)
            POST_RACE -> 0
        }
}
