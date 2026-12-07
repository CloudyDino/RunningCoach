package com.runningcoach.ui

import com.runningcoach.app.PlanWriteSession
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import kotlinx.datetime.LocalDate

interface GeneratorSession : PlanWriteSession {
    fun generatorToday(plan: TrainingPlanDto): LocalDate

    fun generatorLoadError(error: IntervalsApiException): String

    fun generatorLog(message: String)
}
