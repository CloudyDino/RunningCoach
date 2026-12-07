package com.runningcoach.ui

import androidx.compose.runtime.getValue
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanType

/** The Down weeks select's options, every interval then Off (SPEC AC 84), each named by its down week's place ([downWeeksLabel]). */
internal val DOWN_WEEK_OPTIONS: List<Int?> = PlanRequestValidator.DOWN_WEEK_INTERVALS.sorted() + null

/** The ceiling field's label for [type], null when its plan has no ceiling field (SPEC AC 106–108). */
internal fun ceilingLabel(type: PlanType): String? =
    when (type) {
        PlanType.RACE, PlanType.MAINTENANCE -> "Weekly ceiling"
        PlanType.BASE -> "Target weekly volume"
        PlanType.POST_RACE -> null
    }

/** The Down weeks select's label for the interval [every]: N build weeks then a down week is "Every (N + 1)th week". */
internal fun downWeeksLabel(every: Int?): String = every?.let { "Every ${PlanRequestValidator.downWeekOrdinal(it)} week" } ?: "Off"
