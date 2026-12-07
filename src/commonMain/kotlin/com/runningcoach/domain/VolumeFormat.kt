package com.runningcoach.domain

/** [volume] in [method]'s unit for a reason line, a distance in the plan's [unit]: `4.2 mi`, `6.8 km` or `35 min`. */
internal fun formatVolume(
    method: TrainingMethod,
    volume: Double,
    unit: DistanceUnit = DistanceUnit.MI,
): String =
    when (method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> "${formatOneDecimal(volume / unit.metres)} ${unit.label}"
        VolumeUnit.TIME_SEC -> formatMinutes(volume)
    }
