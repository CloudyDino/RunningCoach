package com.runningcoach.domain

import java.time.LocalDate

/** A race result the user entered by hand. */
data class ManualRaceResult(
    val date: LocalDate,
    val distanceM: Double,
    val timeSec: Double,
)
