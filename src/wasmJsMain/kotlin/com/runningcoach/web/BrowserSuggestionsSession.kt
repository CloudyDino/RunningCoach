package com.runningcoach.web

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.ui.WebSuggestionsSession
import com.runningcoach.ui.WebThreshold

internal class BrowserSuggestionsSession(
    private val session: BrowserCalendarSession,
    private val analysis: AnalysisService,
    private val accepting: AcceptService,
    private val thresholdWriter: WebThreshold,
    private val detailsWriter: PlanDetailsWriter,
    private val readError: (IntervalsApiException) -> String,
) : WebSuggestionsSession {
    override val athleteId get() = session.selectedAthleteId.value
    override val selectionEpoch get() = session.selectionEpoch

    override suspend fun analyse() = analysis.analyse(null, null)

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
    ) = accepting.accept(suggestion, context, athleteId)

    override suspend fun threshold(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ) = thresholdWriter.write(athleteId, action)

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ) = detailsWriter.editGoal(record, seconds, beforeLayoff)

    override fun errorText(error: Exception): String =
        when (error) {
            is IntervalsApiException -> readError(error)
            is PreferencesException -> error.message ?: "Browser safety history is unavailable."
            is IllegalArgumentException ->
                if (error.message == "Set your time zone in intervals.icu before editing.") {
                    error.message.orEmpty()
                } else {
                    "Could not read or write Suggestions. Try again."
                }
            else -> {
                println("Suggestions failed: ${error::class.simpleName}")
                "Could not read or write Suggestions. Try again."
            }
        }
}
