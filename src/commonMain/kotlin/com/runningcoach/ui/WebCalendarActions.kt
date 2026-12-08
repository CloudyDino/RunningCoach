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
    /** Why a workout offers no edit here, shown muted. */
    val notice: String? = null,
)

internal interface WebCalendarActions :
    CalendarEditActions,
    LooseCalendarActions {
    val editStatus: StateFlow<WebCalendarEditStatus>
    val changes: StateFlow<Int>

    fun select(
        entry: DayEntry?,
        calendar: CalendarState,
    )

    fun calendarLoaded(calendar: CalendarState)

    fun startHistory(): Job?

    fun chooseMethod(method: MethodId)

    fun draggable(
        entry: DayEntry,
        calendar: CalendarState,
    ): Boolean

    fun drop(
        entry: DayEntry,
        date: kotlinx.datetime.LocalDate?,
        calendar: CalendarState,
    )
}
