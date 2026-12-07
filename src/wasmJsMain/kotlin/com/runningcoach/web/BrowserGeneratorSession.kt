package com.runningcoach.web

import com.runningcoach.app.PlanWriteSession
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.ui.GeneratorSession
import com.runningcoach.ui.LoadException

internal class BrowserGeneratorSession(
    private val session: PlanWriteSession,
    private val loadError: (IntervalsApiException) -> String,
    private val log: (String) -> Unit,
) : GeneratorSession,
    PlanWriteSession by session {
    override fun generatorToday(plan: TrainingPlanDto) =
        session.analysisAthleteToday(plan)
            ?: throw LoadException(GENERATOR_TIME_ZONE_REQUIRED)

    override fun generatorLoadError(error: IntervalsApiException) = loadError(error)

    override fun generatorLog(message: String) = log(message)
}

internal const val GENERATOR_TIME_ZONE_REQUIRED = "Set your time zone in intervals.icu before creating plans."
