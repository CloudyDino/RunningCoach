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
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.ui.SuggestionsRecovery
import com.runningcoach.ui.SuggestionsSession
import com.runningcoach.ui.ThresholdWriteRecovery

internal class BrowserSuggestionsSession(
    private val session: BrowserSession,
    private val analysis: AnalysisService,
    private val accepting: AcceptService,
    private val thresholdWriter: ThresholdWriteRecovery,
    private val detailsWriter: PlanDetailsWriter,
    private val revisions: RevisionService? = null,
    private val recovery: SuggestionsRecovery,
    private val readError: (IntervalsApiException) -> String,
) : SuggestionsSession {
    override val selectedAthleteId get() = session.selectedAthleteId
    override val writes get() = session.writes
    override val selectionEpoch get() = session.selectionEpoch
    override val selectionChanges get() = session.selectionChanges
    override val athleteIds get() = session.athleteIds
    override val ownerId get() = session.ownerId
    override val client get() = session.client

    override suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ) = analysis.analyse(folderId, method)

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
        selectionEpoch: Long,
    ) {
        requireSelected(athleteId, selectionEpoch)
        session.verificationPreferences.preferences.updateScoped(setOf(PreferenceResources.athlete(athleteId))) { prefs ->
            requireSelected(athleteId, selectionEpoch)
            prefs.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + fingerprint) }
        }
    }

    override suspend fun accept(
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
        token: ReplaceToken?,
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

    override suspend fun afterWrite() = recovery.refresh()

    override fun log(message: String) = println(message)
}
