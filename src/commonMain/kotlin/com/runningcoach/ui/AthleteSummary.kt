package com.runningcoach.ui

/**
 * What the athlete switcher shows for one athlete: the "this week" [subtitle], whether the athlete is [flagged] for
 * attention, and whether the athlete has [missedRuns] this week, which the subtitle is coloured for (SPEC AC 101, 102).
 */
data class AthleteSummary(
    val subtitle: String,
    val flagged: Boolean,
    val missedRuns: Boolean = false,
)
