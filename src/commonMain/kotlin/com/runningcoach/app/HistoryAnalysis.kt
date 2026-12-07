package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSelector
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RUN_TYPES
import com.runningcoach.domain.RunActivity
import com.runningcoach.domain.VolumeUnit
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

/**
 * The athlete's progression basis as of [today], including in-app injuries and away periods and calendar spans.
 */
internal fun historyBasis(
    activities: List<RunActivity>,
    today: LocalDate,
    unit: VolumeUnit,
    settings: AthleteSettings,
    events: List<CalendarEvent>,
): ProgressionBasis =
    Analytics.volumeBasis(
        activities.filter { it.type in RUN_TYPES },
        today,
        unit,
        settings.injuryReports.map(DtoMapping::injuryReport),
        EventSpans.spans(events) + DtoMapping.awaySpans(settings.awayPeriods),
    )
