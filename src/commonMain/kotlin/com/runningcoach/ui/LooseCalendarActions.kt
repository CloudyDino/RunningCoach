package com.runningcoach.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.LocalDate

interface LooseCalendarActions {
    val state: StateFlow<CalendarState>

    fun openLoosePicker()

    fun chooseLooseDate(date: LocalDate): Job?

    fun openLooseDelete(): Job?

    fun cancelLoose()

    fun saveLoose(): Job?
}
