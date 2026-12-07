package com.runningcoach.ui

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.LocalDate

/** Actions used by the shared calendar move and deletion controls. */
interface CalendarEditActions {
    val state: StateFlow<CalendarState>

    fun openMovePicker()

    fun chooseMoveDate(date: LocalDate): Job?

    fun cancelMove()

    fun setDeviationAccepted(accepted: Boolean)

    fun setDeviationReason(reason: String)

    fun saveMove(): Job?

    fun openDeleteCheck(): Job?

    fun cancelDelete()

    fun confirmDelete(): Job?

    fun retryDelete(workoutId: Long): Job?

    fun checkDeletes(): Job?
}
