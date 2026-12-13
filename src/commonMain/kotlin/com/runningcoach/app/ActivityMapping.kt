package com.runningcoach.app

import com.runningcoach.data.ActivityDetailDto
import com.runningcoach.data.ActivityDto
import com.runningcoach.domain.ActivityInterval
import com.runningcoach.domain.RunActivity
import kotlinx.datetime.LocalDateTime

/** Maps an activity and its recorded intervals without losing the local timestamp or event link. */
internal object ActivityMapping {
    fun activity(
        dto: ActivityDto,
        detail: ActivityDetailDto?,
    ): RunActivity =
        RunActivity(
            id = dto.id,
            startDateLocal = LocalDateTime.parse(dto.startDateLocal),
            type = dto.type,
            distanceM = dto.distance,
            movingTimeSec = dto.movingTime,
            elapsedTimeSec = dto.elapsedTime,
            race = dto.race ?: false,
            pairedEventId = dto.pairedEventId,
            intervals = intervals(detail),
            name = dto.name,
            averageHeartrate = dto.averageHeartrate,
            icuTrainingLoad = dto.icuTrainingLoad,
        )

    fun intervals(detail: ActivityDetailDto?): List<ActivityInterval> =
        detail?.icuIntervals.orEmpty().mapNotNull { interval ->
            interval.elapsedTime?.let { ActivityInterval(interval.type.orEmpty(), it, interval.distance ?: 0.0) }
        }
}
