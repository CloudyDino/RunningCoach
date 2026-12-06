package com.runningcoach.domain

import kotlinx.datetime.LocalDate

/** A race result the user entered by hand. */
data class ManualRaceResult(
    val date: LocalDate,
    val distanceM: Double,
    val timeSec: Double,
)
