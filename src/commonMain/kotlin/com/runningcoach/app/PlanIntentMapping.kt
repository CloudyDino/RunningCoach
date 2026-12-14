package com.runningcoach.app

import com.runningcoach.data.DateRangeRecord
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.ProgressionBasisRecord
import com.runningcoach.data.RunVolumeRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.Availability
import com.runningcoach.domain.AvailabilityRules
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.GoalBeforeLayoff
import com.runningcoach.domain.GoalUpdate
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RunVolume
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.stretchesOf
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate

/** Converts plan safety intent to and from durable records. */
internal object PlanIntentMapping {
    fun withIntent(
        record: PlanRecord,
        intent: PlanIntent,
        limitedSpans: List<Pair<DateStretch, Int?>>,
    ): PlanRecord =
        record.copy(
            planType = intent.planType.name,
            taperWeeks = intent.taperWeeks,
            downWeekIndexes = intent.downWeekIndexes.sorted(),
            replacedLongestRuns = intent.replacedLongestRuns,
            replacedVolumes = intent.replacedVolumes,
            stretches =
                intent.awayStretches.map { stretchRecord(it, Availability.UNAVAILABLE, null) } +
                    limitedSpans.map { (dates, capSec) -> stretchRecord(dates, Availability.LIMITED, capSec) },
            limitedWeekdays = intent.limitedWeekdays.mapKeys { it.key.name },
            runCaps = intent.runCaps?.mapKeys { it.key.toString() },
            levels = intent.levels?.let(::weekLevelsRecord),
            realignedLayoff = intent.realignedLayoff?.let(::dateRangeRecord),
            builtOn = intent.builtOn?.toString(),
            danielsMaxRunMeters = intent.danielsMaxRun,
            guardHeldWeeks = intent.guardHeldWeeks.sorted(),
        )

    fun planIntent(record: PlanRecord): PlanIntent {
        val (away, limited) = record.stretches.partition { AvailabilityRules.parse(it.availability) == Availability.UNAVAILABLE }
        val dates = { r: StretchRecord -> stretch(r).dates }
        val raceDistanceM = record.raceDistanceMeters.takeIf { record.goalRaceDate != null }
        val method = MethodId.entries.firstOrNull { it.name == record.method }
        return PlanIntent(
            planType = PlanType.valueOf(record.planType),
            taperWeeks = record.taperWeeks,
            raceWeek = method?.let { id -> raceDistanceM?.let(methodFor(id)::raceWeek) },
            downWeekIndexes = record.downWeekIndexes.toSet(),
            replacedLongestRuns = record.replacedLongestRuns,
            replacedVolumes = record.replacedVolumes,
            awayStretches = away.map(::stretch),
            limitedStretches = stretchesOf(limited.flatMap(dates)),
            cappedStretches = stretchesOf(limited.filter { it.capSec != null }.flatMap(dates)),
            limitedWeekdays = record.limitedWeekdays.mapKeys { DayOfWeek.valueOf(it.key) },
            runCaps = record.runCaps?.mapKeys { LocalDate.parse(it.key) },
            levels = record.levels?.let { WeekLevels(it.beforeWeek1, it.weeks, it.leadIn, it.beforeLeadIn) },
            realignedLayoff = record.realignedLayoff?.let { DateStretch(LocalDate.parse(it.first), LocalDate.parse(it.last)) },
            builtOn = record.builtOn?.let(LocalDate::parse),
            recoveryFrom = record.raceDate?.takeIf { record.planType == PlanType.POST_RACE.name }?.let(LocalDate::parse),
            recoveryDistanceM = record.raceDistanceMeters.takeIf { record.planType == PlanType.POST_RACE.name },
            danielsMaxRun = record.danielsMaxRunMeters,
            guardHeldWeeks = record.guardHeldWeeks.toSet(),
        )
    }

    fun dateRangeRecord(dates: DateStretch): DateRangeRecord = DateRangeRecord(dates.first.toString(), dates.last.toString())

    fun weekLevelsRecord(levels: WeekLevels): WeekLevelsRecord =
        WeekLevelsRecord(levels.beforeWeek1, levels.weeks, levels.leadIn, levels.beforeLeadIn)

    fun stretchRecord(
        dates: DateStretch,
        availability: Availability,
        capSec: Int? = null,
    ): StretchRecord = StretchRecord(dates.first.toString(), dates.last.toString(), availability.name, capSec)

    fun stretch(record: StretchRecord): DateStretch = DateStretch(LocalDate.parse(record.first), LocalDate.parse(record.last))

    fun progressionBasis(record: ProgressionBasisRecord): ProgressionBasis =
        ProgressionBasis(
            currentVolume = record.currentVolume,
            establishedVolume = record.establishedVolume,
            recentInjury = record.recentInjury,
            recentLongestRun = record.recentLongestRun,
            currentVolumeEdited = record.currentVolumeEdited,
            recentRuns =
                record.recentRuns.mapNotNull { run ->
                    runCatching { RunVolume(LocalDate.parse(run.date), run.volume) }
                        .getOrNull()
                        ?.takeIf { it.volume.isFinite() && it.volume > 0.0 }
                },
        )

    fun progressionBasisRecord(basis: ProgressionBasis): ProgressionBasisRecord? =
        basis.currentVolume?.let {
            ProgressionBasisRecord(
                it,
                basis.establishedVolume,
                basis.recentInjury,
                basis.recentLongestRun,
                basis.currentVolumeEdited,
                basis.recentRuns.map { run -> RunVolumeRecord(run.date.toString(), run.volume) },
            )
        }

    fun goalBeforeLayoff(record: GoalBeforeLayoffRecord): GoalBeforeLayoff {
        val start = LocalDate.parse(record.layoffStart)
        return GoalBeforeLayoff(start, record.goalTimeSec, record.layoffLast?.let(LocalDate::parse) ?: start)
    }

    fun goalBeforeLayoffRecord(goal: GoalBeforeLayoff): GoalBeforeLayoffRecord =
        GoalBeforeLayoffRecord(goal.layoffStart.toString(), goal.goalSec, goal.layoffLast.toString())

    fun withGoal(
        record: PlanRecord,
        update: GoalUpdate?,
    ): PlanRecord =
        if (update == null) record else record.copy(goalTimeSec = update.goalSec, goalBeforeLayoff = goalBeforeLayoffRecord(update.from))
}
