package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AcceptService
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AppSession
import com.runningcoach.app.CalendarCheck
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanDetailsBlock
import com.runningcoach.app.PlanDetailsWriteResult
import com.runningcoach.app.PlanDetailsWriter
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.RevisionService
import com.runningcoach.app.ThresholdWriter
import com.runningcoach.app.preferencesIo
import com.runningcoach.data.GoalBeforeLayoffRecord
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.updateScoped
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import kotlinx.datetime.LocalTime

/**
 * The desktop's [SuggestionsSession]: the session's [AnalysisService] analyses; [AcceptService],
 * [ThresholdWriter], [PlanDetailsWriter] and [RevisionService] write with no recoveries, so a failure restores on
 * failure and the engines gain no mid-write refusals (B-R6) — the epoch is passed to them for UI and result
 * acceptance only. The rejected fingerprint and the goal record are stored through this device's preferences, scoped
 * to the athlete's or the plan's partition, which on the desktop is the whole file; a record another owner or
 * athlete's is left as it was and the holder says so visibly.
 */
internal class DesktopSuggestionsSession(
    private val session: AppSession,
    private val analysis: AnalysisService,
    private val accept: AcceptService,
    private val threshold: ThresholdWriter,
    private val planDetails: PlanDetailsWriter,
    private val revisions: RevisionService,
) : SuggestionsSession,
    SuggestionNamer {
    override val selectedAthleteId get() = session.selectedAthleteId
    override val writes get() = session.writes
    override val selectionEpoch get() = session.selectionEpoch
    override val athleteIds get() = session.athleteIds
    override val ownerId get() = session.ownerId
    override val client get() = session.client

    // As the desktop's holder did before the unification, the header's "Analysed …" reads the session's device clock.
    override fun now(): LocalTime = session.deviceNow().time

    override val athleteName: (String) -> String get() = session.athleteName

    override suspend fun analyse(
        folderId: Long?,
        method: MethodId?,
    ): AnalysisContext = analysis.analyse(folderId, method)

    override suspend fun accept(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = accept.accept(suggestion, context, athleteId)

    override suspend fun acceptCalendar(
        suggestion: Suggestion,
        check: CalendarCheck,
        athleteId: String,
        selectionEpoch: Long,
    ): AcceptResult = accept.acceptCalendar(suggestion, check, athleteId)

    override suspend fun threshold(
        athleteId: String,
        write: SuggestionAction.WriteThreshold,
    ): AcceptResult = threshold.write(athleteId, write)

    override suspend fun editGoal(
        record: PlanRecord,
        seconds: Int,
        beforeLayoff: GoalBeforeLayoffRecord?,
    ): PlanDetailsWriteResult = planDetails.updateGoal(record)

    override suspend fun replacing(
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
    ): CreateResult = revisions.replacing(context, athleteId)

    override suspend fun reviseAway(
        suggestion: Suggestion,
        context: AcceptContext,
        athleteId: String,
        selectionEpoch: Long,
        token: ReplaceToken?,
    ): CreateResult = revisions.acceptAway(suggestion, context, athleteId, token)

    override suspend fun reject(
        athleteId: String,
        fingerprint: String,
    ) {
        session.verificationPreferences.preferencesIo("use") { store ->
            store.updateScoped(setOf(PreferenceResources.athlete(athleteId))) { p ->
                p.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + fingerprint) }
            }
        }
    }

    override suspend fun saveGoal(
        key: String,
        athleteId: String,
        transform: (PlanRecord) -> PlanRecord,
    ): PlanRecord? {
        val stored = session.verificationPreferences.preferencesIo("read") { it.load() }.plans[key]
        if (stored != null && (stored.ownerId != session.ownerId || stored.athleteId != athleteId)) return stored
        var saved: PlanRecord? = null
        session.verificationPreferences.preferencesIo("use") { store ->
            store.updateScoped(setOf(PreferenceResources.plan(key))) { p ->
                val record = p.plans[key]
                if (record != null && record.ownerId == session.ownerId && record.athleteId == athleteId) {
                    val changed =
                        transform(record).copy(
                            sharedDetailsPending = record.sharedDetailsPending + PlanDetailsBlock.GOAL,
                        )
                    saved = changed
                    p.copy(plans = p.plans + (key to changed))
                } else {
                    p
                }
            }
        }
        return saved
    }

    override fun errorText(e: Exception): String =
        when (e) {
            is IntervalsApiException -> readLoadErrorText(e, session.client.oauth, session.athleteIds, session.athleteName)
            is PreferencesException -> e.message ?: "The preferences file could not be written."
            else -> {
                println("Suggestions failed: ${e::class.simpleName}")
                "Could not read or write Suggestions. Try again."
            }
        }
}
