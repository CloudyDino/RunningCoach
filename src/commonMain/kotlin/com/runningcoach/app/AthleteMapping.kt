package com.runningcoach.app

import com.runningcoach.data.AthleteDto
import com.runningcoach.data.InjuryReportRecord
import com.runningcoach.data.ManualRaceRecord
import com.runningcoach.data.SportSettingsDto
import com.runningcoach.domain.AvailabilityRules
import com.runningcoach.domain.DayAvailability
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.ManualRaceResult
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/** Maps an athlete's standing availability and run sport settings. */
internal object AthleteMapping {
    fun weekdayAvailability(
        athlete: AthleteDto,
        log: (String) -> Unit,
    ): Map<DayOfWeek, DayAvailability> {
        val entries = athlete.trainingAvailability.orEmpty()
        val listed =
            entries
                .mapNotNull { entry ->
                    weekday(entry.dayOfWeek)?.let { day ->
                        val availability =
                            AvailabilityRules.effective(
                                AvailabilityRules.parse(entry.trainingAvailability),
                                entry.canTrainSports,
                            )
                        day to AvailabilityRules.day(availability, entry.maxTrainingTime)
                    }
                }.toMap()
        val ignored = entries.filter { weekday(it.dayOfWeek) == null }.map { it.dayOfWeek }
        if (ignored.isNotEmpty()) log("training_availability: ignored day_of_week $ignored, not 0 to 7")
        return DayOfWeek.entries.associateWith { listed[it] ?: DayAvailability.NORMAL }
    }

    private fun weekday(dayOfWeek: Int?): DayOfWeek? =
        when {
            dayOfWeek == 0 -> DayOfWeek.SUNDAY
            dayOfWeek != null && dayOfWeek in 1..7 -> DayOfWeek.entries[dayOfWeek - 1]
            else -> null
        }

    fun runSportSettings(records: List<SportSettingsDto>): SportSettingsDto? = records.firstOrNull { "Run" in it.types }

    fun thresholdPaceSecPerMi(record: SportSettingsDto): Double? = record.thresholdPace?.takeIf { it > 0 }?.let { METERS_PER_MILE / it }

    fun thresholdHrFloor(record: SportSettingsDto): Double? {
        val tops = record.hrZones ?: return null
        val zone = record.hrZoneNames?.indexOfFirst { it.contains("threshold", ignoreCase = true) } ?: return null
        return tops.getOrNull(zone - 1)?.let { it + 1.0 }
    }

    fun manualRace(record: ManualRaceRecord): ManualRaceResult =
        ManualRaceResult(LocalDate.parse(record.date), record.distanceMeters, record.timeSeconds)

    fun injuryReport(record: InjuryReportRecord): InjuryReport =
        InjuryReport(LocalDate.parse(record.startDate), record.note, record.resolvedOn?.let(LocalDate::parse))
}
