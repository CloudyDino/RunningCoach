package com.runningcoach.app

import com.runningcoach.data.EventDto
import com.runningcoach.data.FolderDto
import com.runningcoach.data.WellnessDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.CalendarEventRanges
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.WellnessRecord
import kotlinx.datetime.LocalDate

/** Maps calendar and wellness records using the date prefix of intervals.icu local timestamps. */
internal object CalendarMapping {
    private const val DATE_LENGTH = 10

    private fun date(text: String): LocalDate = LocalDate.parse(text.take(DATE_LENGTH))

    fun wellness(dto: WellnessDto): WellnessRecord = WellnessRecord(date(dto.date), dto.values)

    fun event(dto: EventDto): CalendarEvent {
        val date = date(dto.startDateLocal)
        return CalendarEvent(
            id = dto.id,
            category = dto.category,
            date = date,
            name = dto.name.orEmpty(),
            planFolderId = dto.planFolderId,
            planWorkoutId = dto.planWorkoutId,
            lastDate = CalendarEventRanges.lastCoveredDay(date, dto.endDateLocal),
            description = dto.description,
            trainingAvailability = dto.trainingAvailability,
            maxTrainingTimeSec = dto.maxTrainingTime,
            canTrainSports = dto.canTrainSports,
            type = dto.type,
            distanceM = dto.distance,
            distanceTargetM = dto.distanceTarget,
            doc = WorkoutMapping.doc(dto.workoutDoc, singlePaces = true),
            externalId = dto.externalId,
        )
    }

    fun folder(dto: FolderDto): FolderSnapshot =
        FolderSnapshot(dto.id, dto.name, dto.startDateLocal?.let(::date), dto.description, dto.athleteId, dto.startingCtl, dto.startingAtl)
}
