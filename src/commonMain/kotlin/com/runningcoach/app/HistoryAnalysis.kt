package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryReport
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.calendarInjuryReports
import com.runningcoach.domain.mergeInjuryReports
import kotlinx.datetime.LocalDate

/** The default anchor as of [today] among runs and the athlete's marked efforts and manual results. */
internal fun currentAnchor(
    runs: List<RunActivity>,
    settings: AthleteSettings,
    today: LocalDate,
): AnchorCandidate? = AnchorSelector.defaultAnchor(anchorCandidates(runs, settings, today), today)

/** The fitness anchors as of [today] among runs and the athlete's marked efforts and manual results. */
internal fun anchorCandidates(
    runs: List<RunActivity>,
    settings: AthleteSettings,
    today: LocalDate,
): List<AnchorCandidate> =
    AnchorSelector.candidates(
        runs,
        settings.hardEffortActivityIds,
        settings.manualRaceResults.map(DtoMapping::manualRace),
        today,
    )

/** A validated shared plan anchor; null keeps legacy plans on the device-local selection path. */
internal fun FitnessAnchorRecord.toCandidateOrNull(): AnchorCandidate? =
    runCatching {
        val source = AnchorSource.entries.firstOrNull { it.name == this.source } ?: return null
        if (!distanceMeters.isFinite() ||
            distanceMeters <= 0.0 ||
            !timeSeconds.isFinite() ||
            timeSeconds <= 0.0 ||
            !vdot.isFinite() ||
            vdot <= 0.0 ||
            (activityId != null && activityId.isBlank())
        ) {
            return null
        }
        AnchorCandidate(source, LocalDate.parse(date), distanceMeters, timeSeconds, activityId).also {
            if (kotlin.math.abs(AnchorSelector.anchorVdot(it) - vdot) > 0.000000001) return null
        }
    }.getOrNull()

/**
 * The athlete's progression basis as of [today], including in-app injuries and away periods and calendar spans.
 */
internal fun historyBasis(
    activities: List<RunActivity>,
    today: LocalDate,
    unit: VolumeUnit,
    settings: AthleteSettings,
    events: List<CalendarEvent>,
    injuryReports: List<InjuryReport> = sharedInjuryReports(settings, events, today),
): ProgressionBasis =
    EventSpans
        .spans(events)
        .let { spans ->
            Analytics.volumeBasis(
                activities.filter { it.type in RUN_TYPES },
                today,
                unit,
                injuryReports,
                spans + DtoMapping.awaySpans(settings.awayPeriods),
            )
        }

/** One report list for analysis, progression history, and plan-change checks. */
internal fun sharedInjuryReports(
    settings: AthleteSettings,
    events: List<CalendarEvent>,
    today: LocalDate,
): List<InjuryReport> =
    mergeInjuryReports(
        settings.injuryReports.map(DtoMapping::injuryReport),
        calendarInjuryReports(EventSpans.spans(events)),
    ).filter { it.startDate <= today }
