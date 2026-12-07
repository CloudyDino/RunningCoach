package com.runningcoach.ui

import androidx.compose.runtime.getValue
import com.runningcoach.domain.FIFTEEN_K_M
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.TEN_K_M

internal val RACE_DISTANCE_LABELS =
    mapOf(
        METERS_PER_MILE to "Mile",
        FIVE_K_M to "5K",
        TEN_K_M to "10K",
        FIFTEEN_K_M to "15K",
        HALF_MARATHON_M to "Half marathon",
        MARATHON_M to "Marathon",
    )

/** A standard race distance by name, `Half marathon`; "Race" for any other, which the race picker never offers. */
internal fun raceDistanceName(distanceM: Double): String = RACE_DISTANCE_LABELS[distanceM] ?: "Race"

/** A standard race distance by name, any other distance in [units]. */
internal fun distanceLabel(
    distanceM: Double,
    units: Units,
): String = RACE_DISTANCE_LABELS[distanceM] ?: units.distanceWithUnit(distanceM)
