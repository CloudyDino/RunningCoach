package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/**
 * What the threshold card rests on: the anchor [anchorName] on [anchorDate] over [distanceM] in [timeSec], both
 * normalised, its [vdot] and that VDOT's T pace [tPaceSecPerMi]; the analysed plan's own T band [planTPace] and the
 * athlete's Run threshold setting [settingSecPerMi], each null when there is none. Display only; it is not itself a write.
 */
data class ThresholdBasis(
    val anchorName: String,
    val anchorDate: LocalDate,
    val distanceM: Double,
    val timeSec: Int,
    val vdot: Double,
    val tPaceSecPerMi: Double,
    val planTPace: PaceBand?,
    val settingSecPerMi: Double?,
)
