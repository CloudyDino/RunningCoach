package com.runningcoach.web

import com.runningcoach.app.AthleteReads
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.ui.GeneratorSession

internal class BrowserGeneratorSession(
    session: PlanWriteSession,
    private val reads: AthleteReads,
    private val loadError: (IntervalsApiException) -> String,
    private val log: (String) -> Unit,
) : GeneratorSession,
    PlanWriteSession by session {
    override fun generatorToday(plan: TrainingPlanDto) = reads.today(plan)

    override fun generatorLoadError(error: IntervalsApiException) = loadError(error)

    override fun generatorLog(message: String) = log(message)
}
