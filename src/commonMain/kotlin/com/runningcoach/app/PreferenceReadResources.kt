package com.runningcoach.app

import com.runningcoach.data.PreferenceResources
import com.runningcoach.domain.EventSpans
import com.runningcoach.domain.InjuryCalendarReport
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** Resources on which an athlete's safety-history read depends. */
internal fun preferenceReadResources(
    athleteId: String,
    ownerId: String?,
    folderId: Long? = null,
): Set<String> =
    buildSet {
        add(PreferenceResources.athlete(athleteId))
        if (folderId != null) {
            add(PreferenceResources.plan("$folderId"))
            add(if (ownerId != null) WriteReservations.plan(ownerId, folderId) else "*")
        }
    }

/** Covers the actual calendar read, including the lookback used to find long-running spans. */
internal fun analysisAvailabilityReservation(
    athleteId: String,
    today: LocalDate?,
): String =
    WriteReservations.availabilitySpan(
        athleteId,
        today?.minus(
            maxOf(InjuryCalendarReport.MAX_REPORT_AGE_DAYS, ANALYSIS_EVENTS_BACK_DAYS + EventSpans.READ_LOOKBACK_DAYS),
            DateTimeUnit.DAY,
        ) ?: LocalDate(1, 1, 1),
        today?.plus(ANALYSIS_EVENTS_AHEAD_DAYS, DateTimeUnit.DAY) ?: LocalDate(9999, 12, 31),
    )
