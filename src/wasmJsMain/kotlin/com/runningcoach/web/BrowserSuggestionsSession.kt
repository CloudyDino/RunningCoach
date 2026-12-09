package com.runningcoach.web

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.RevisionService
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.updateScoped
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
    private val revisions: RevisionService? = null,
    private val readError: (IntervalsApiException) -> String,
) : WebSuggestionsSession {
    override val athleteId get() = session.selectedAthleteId.value
    override val selectionEpoch get() = session.selectionEpoch

    override suspend fun analyse() = analyse(null)

    override suspend fun analyse(folderId: Long?) = analysis.analyse(folderId, null)

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
    ) {
        val epoch = session.selectionEpoch
        require(session.selectedAthleteId.value == athleteId) { "The selected athlete changed. Try again." }
        session.verificationPreferences.preferences.updateScoped(setOf(PreferenceResources.athlete(athleteId))) { prefs ->
            require(session.selectedAthleteId.value == athleteId && session.selectionEpoch == epoch) {
                "The selected athlete changed. Try again."
            }
            prefs.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + fingerprint) }
        }
    }

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
    ) = acceptForSelection(suggestion, context, athleteId, session.selectionEpoch)

    override suspend fun acceptForSelection(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): com.runningcoach.app.AcceptResult {
        requireSelected(athleteId, selectionEpoch)
        return accepting.accept(suggestion, context, athleteId, selectionEpoch)
    }

    override suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: com.runningcoach.app.CalendarCheck,
        athleteId: String,
    ) = acceptCalendarForSelection(suggestion, check, athleteId, session.selectionEpoch)

    override suspend fun acceptCalendarForSelection(
        suggestion: Suggestion,
        check: com.runningcoach.app.CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): com.runningcoach.app.AcceptResult {
        requireSelected(athleteId, selectionEpoch)
        return accepting.acceptCalendar(suggestion, check, athleteId, selectionEpoch)
    }

    override suspend fun threshold(
        athleteId: String,
        action: SuggestionAction.WriteThreshold,
    ) = thresholdWriter.write(athleteId, action)

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ) = detailsWriter.editGoal(record, seconds, beforeLayoff)

    override suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): CreateResult {
        requireSelected(athleteId, selectionEpoch)
        val result =
            (revisions ?: return CreateResult.Failure("preflight", "Plan revisions are unavailable."))
                .replacing(context, athleteId)
        requireSelected(athleteId, selectionEpoch)
        return result
    }

    override suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: ReplaceToken,
    ): CreateResult {
        requireSelected(athleteId, selectionEpoch)
        return (revisions ?: return CreateResult.Failure("preflight", "Plan revisions are unavailable."))
            .acceptAway(suggestion, context, athleteId, token)
    }

    override fun errorText(error: Exception): String =
        when (error) {
            is IntervalsApiException -> readError(error)
            is PreferencesException -> error.message ?: "Browser safety history is unavailable."
            is com.runningcoach.data.PreferencesAccessException -> error.message ?: "Browser safety history is unavailable."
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

    private fun requireSelected(
        athleteId: String,
        selectionEpoch: Long,
    ) {
        require(session.selectedAthleteId.value == athleteId && session.selectionEpoch == selectionEpoch) {
            "The selected athlete changed. Try again."
        }
    }
}
