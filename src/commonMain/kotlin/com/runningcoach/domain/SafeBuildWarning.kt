package com.runningcoach.domain

/**
 * The plan builder's non-blocking notice for a [ceiling] above the safe-ramp [peak] (SPEC AC 60): reaching it from
 * [currentVolume] in [buildWeeks] weeks exceeds the safe build rate. [recentInjury] names a recent injury as why regain
 * is off (AC 150); [longestWeek1Run], set when the per-run guard shortened a week-1 run, comes with the athlete's
 * [recentLongestRun] (AC 61). Volumes are in the method's unit; [message] shows them in the user's.
 */
data class SafeBuildWarning(
    val ceiling: Double,
    val currentVolume: Double,
    val buildWeeks: Int,
    val peak: Double,
    val recentInjury: Boolean,
    val longestWeek1Run: Double?,
    val recentLongestRun: Double?,
    val builtPeak: Double? = null,
) {
    /**
     * The notice, each volume shown by [volume]; the peak it names is the plan's own peak week, [builtPeak], when known,
     * so it reads as the preview's Peak week and the new-territory notice do (QA-26), else the safe-ramp [peak].
     */
    fun message(volume: (Double) -> String): String {
        val injury = if (recentInjury) " A recent injury rules out a faster regain of your past volume." else ""
        val perRun =
            longestWeek1Run
                ?.let { longest ->
                    val recent = recentLongestRun?.let { "your longest recent run is ${volume(it)}" }
                    " Your longest week-1 run is ${volume(longest)}; ${recent ?: "you have no recent run"}."
                }.orEmpty()
        return "Reaching ${volume(ceiling)} from ${volume(currentVolume)} in $buildWeeks weeks exceeds the safe build rate; " +
            "the plan will peak at ${volume(builtPeak ?: peak)}." + injury + perRun
    }
}
