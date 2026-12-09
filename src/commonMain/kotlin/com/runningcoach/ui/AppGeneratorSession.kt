package com.runningcoach.ui

import com.runningcoach.app.AppSession
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.TrainingPlanDto

/**
 * The plan builder's view of [session] on every platform: today in the athlete's own zone, refused with
 * [GENERATOR_TIME_ZONE_REQUIRED] when the session requires that zone and intervals.icu has none for them, else this
 * device's (SPEC AC 79); intervals.icu failures read as [loadError] says; warnings go to [log].
 */
internal class AppGeneratorSession(
    private val session: AppSession,
    private val loadError: (IntervalsApiException) -> String,
    private val log: (String) -> Unit,
) : GeneratorSession,
    PlanWriteSession by session {
    override fun generatorToday(plan: TrainingPlanDto) =
        if (session.policy.athleteZoneRequired) {
            session.athleteToday(plan) ?: throw LoadException(GENERATOR_TIME_ZONE_REQUIRED)
        } else {
            session.today(plan)
        }

    override fun generatorLoadError(error: IntervalsApiException) = loadError(error)

    override fun generatorLog(message: String) = log(message)
}

internal const val GENERATOR_TIME_ZONE_REQUIRED = "Set your time zone in intervals.icu before creating plans."
