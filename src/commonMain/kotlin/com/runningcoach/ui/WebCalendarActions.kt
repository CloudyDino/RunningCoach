package com.runningcoach.ui

import com.runningcoach.domain.MethodId
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

internal data class WebCalendarEditStatus(
    val loading: Boolean = false,
    val needsHistory: Boolean = false,
    val needsMethod: Boolean = false,
    val external: Boolean = false,
    val error: String? = null,
)

internal interface WebCalendarActions : CalendarEditActions {
    val editStatus: StateFlow<WebCalendarEditStatus>
    val changes: StateFlow<Int>

    fun select(
        entry: DayEntry?,
        calendar: CalendarState,
    )

    fun calendarLoaded(calendar: CalendarState)

    fun startHistory(): Job?

    fun chooseMethod(method: MethodId)
}
