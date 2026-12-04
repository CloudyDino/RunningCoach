package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.app.prefsIo
import com.runningcoach.app.realignInput
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.RealignOption
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.LocalDate

/**
 * The Realign card (SPEC AC 133, 139–147, 226, 227): [enabled] while the selected athlete's applied plan can be
 * realigned; [open] while the card shows, its [proposal] once computed, while [loading] it; [writing] while a write for
 * the athlete is in flight; [replacePrompt] the applied plan Accept would replace, awaiting the go-ahead; [result] the
 * last write and [error] the last failure.
 */
data class RealignState(
    val enabled: Boolean = false,
    val open: Boolean = false,
    val proposal: RealignProposal? = null,
    val loading: Boolean = false,
    val writing: Boolean = false,
    val replacePrompt: ReplaceInfo? = null,
    val result: CreateResult? = null,
    val error: String? = null,
)

/** A realigned plan, [proposal] of [ctx]'s analysis, awaiting the go-ahead to replace the applied plan [planId] for [athleteId]. */
private class PendingRealign(
    val athleteId: String,
    val proposal: RealignProposal,
    val ctx: AcceptContext,
    val planId: Long,
)

/**
 * The Realign card shared by the Plan screen, which opens it on request (SPEC AC 226), and Suggestions, which shows the
 * automatic card and an Away card's Realign action (AC 77, 133). Proposals are computed on [compute]; Accept writes
 * through [RevisionService] once the user confirms replacing the applied plan (AC 146), and [onChanged] runs after a
 * write or a rejection, so the suggestions are analysed again.
 */
class RealignHolder(
    private val session: AthleteSession,
    private val analysis: AnalysisService,
    private val revisions: RevisionService,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val onChanged: () -> Unit = {},
) {
    private val mutableState = MutableStateFlow(RealignState())
    val state: StateFlow<RealignState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    // The analysis the open card realigns, and the automatic card's fingerprint for its layoff, if any.
    private var context: AnalysisContext? = null
    private var fingerprint: String? = null
    private var pending: PendingRealign? = null

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }
                .collect { writing -> mutableState.update { it.copy(writing = writing) } }
        }
        session.onAthleteChange(scope) {
            // Another athlete's card, prompt and analysis never carry over.
            context = null
            fingerprint = null
            pending = null
            loads.cancel()
            mutableState.update { RealignState(writing = it.writing) }
            refresh()
        }
    }

    /**
     * Reads whether the selected athlete's applied plan can be realigned: built here for them, of type Race, Base or
     * Maintenance (SPEC AC 226, 227).
     */
    fun refresh(): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val enabled =
                try {
                    val applied = session.trainingPlan(athleteId).trainingPlanId
                    val prefs = session.services.prefsIo("read") { it.load() }
                    val record = applied?.let { prefs.plans[it.toString()] }
                    record?.realignInput != null && record.athleteId == athleteId && record.ownerId == session.ownerId
                } catch (e: IntervalsApiException) {
                    mutableState.update { it.copy(error = e.message) }
                    false
                } catch (e: PreferencesException) {
                    mutableState.update { it.copy(error = e.message) }
                    false
                }
            if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(enabled = enabled) }
        }
    }

    /**
     * Opens the card on request for the applied plan as analysed now, with or without a layoff; a rejected automatic
     * card does not keep it from showing (SPEC AC 147, 226).
     */
    fun open(): Job {
        val athleteId = session.selectedAthleteId.value
        mutableState.update { it.copy(open = true, proposal = null, result = null, replacePrompt = null) }
        pending = null
        return loads.launch {
            val analysed = analysis.analyse(null, null)
            if (athleteId != session.selectedAthleteId.value) return@launch
            if (analysed.realignableInput == null) {
                mutableState.update { it.copy(open = false, enabled = false, error = DISABLED_TOOLTIP) }
                return@launch
            }
            propose(analysed, null) { Realigner.propose(it) }
        }
    }

    /**
     * Shows the card for [analysed], the Suggestions screen's analysis: the automatic card [suggestion] (SPEC AC 133),
     * or, without one, the plan realigned on request, as an Away card's Realign action asks (AC 77).
     */
    fun show(
        analysed: AnalysisContext,
        suggestion: Suggestion?,
    ): Job {
        if (analysed.realignableInput == null) return completedJob()
        mutableState.update { it.copy(open = true, result = null, replacePrompt = null) }
        pending = null
        val automatic = (suggestion?.action as? SuggestionAction.Realign)?.proposal
        return loads.launch { propose(analysed, suggestion?.fingerprint) { automatic ?: Realigner.propose(it) } }
    }

    /** The card realigned to race on [date] instead (SPEC AC 139). */
    fun setRaceDate(date: LocalDate): Job = again { input, proposal -> Realigner.propose(input, date, proposal.option) }

    /** The card realigned by [option] instead (SPEC AC 141). */
    fun setOption(option: RealignOption): Job = again { input, proposal -> Realigner.propose(input, proposal.raceDate, option) }

    /** Closes the card, dropping any pending prompt. */
    fun close() {
        loads.cancel()
        pending = null
        mutableState.update { it.copy(open = false, proposal = null, replacePrompt = null, loading = false) }
    }

    /**
     * Writes the shown proposal when it can be accepted (SPEC AC 145); the applied plan it replaces raises
     * [RealignState.replacePrompt] first, and nothing is written until [confirmReplace] (AC 146).
     */
    fun accept(): Job {
        val proposal = state.value.proposal ?: return completedJob()
        val ctx = context?.accept ?: return completedJob()
        if (!proposal.acceptable || state.value.writing) return completedJob()
        return write(session.selectedAthleteId.value, proposal, ctx, null)
    }

    /** Writes the proposal the pending replace prompt was raised for; nothing when it belongs to another athlete. */
    fun confirmReplace(): Job {
        val confirmed = pending ?: return completedJob()
        pending = null
        mutableState.update { it.copy(replacePrompt = null) }
        if (confirmed.athleteId != session.selectedAthleteId.value) return completedJob()
        return write(confirmed.athleteId, confirmed.proposal, confirmed.ctx, confirmed.planId)
    }

    /** Dismisses the replace prompt without sending anything. */
    fun declineReplace() {
        pending = null
        mutableState.update { it.copy(replacePrompt = null) }
    }

    /**
     * Closes the card, storing the fingerprint of the automatic card for its layoff, so later analyses omit that card
     * until the layoff's first or last day changes (SPEC AC 147); a card without a layoff has none to store.
     */
    fun reject(): Job {
        val athleteId = session.selectedAthleteId.value
        val rejected = fingerprint
        close()
        if (rejected == null) return completedJob()
        return scope.launch {
            try {
                session.services.prefsIo("use") { store ->
                    store.update { p -> p.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + rejected) } }
                }
            } catch (e: PreferencesException) {
                mutableState.update { it.copy(error = e.message) }
                return@launch
            }
            if (athleteId == session.selectedAthleteId.value) onChanged()
        }
    }

    /** Shows [proposal] of [analysed] on its card, computed on [compute], with the automatic card's [cardFingerprint]. */
    private suspend fun propose(
        analysed: AnalysisContext,
        cardFingerprint: String?,
        proposal: (AnalysisInput) -> RealignProposal,
    ) {
        val input = checkNotNull(analysed.realignableInput)
        val proposed = withContext(compute) { proposal(input) }
        context = analysed
        fingerprint = cardFingerprint ?: proposed.layoff?.let(Realigner::fingerprint)
        mutableState.update { it.copy(proposal = proposed) }
    }

    /** The open card's plan realigned again by [proposal] from what its analysis read. */
    private fun again(proposal: (AnalysisInput, RealignProposal) -> RealignProposal): Job {
        val analysed = context ?: return completedJob()
        val shown = state.value.proposal ?: return completedJob()
        return loads.launch { propose(analysed, fingerprint) { proposal(it, shown) } }
    }

    /**
     * Writes [proposal] of [ctx]'s analysis for [athleteId], replacing the applied plan [confirmedPlanId] when set;
     * without it the plan to replace raises the prompt instead. A written or refused proposal is analysed again.
     */
    private fun write(
        athleteId: String,
        proposal: RealignProposal,
        ctx: AcceptContext,
        confirmedPlanId: Long?,
    ): Job {
        mutableState.update { it.copy(result = null, error = null) }
        return scope.launch {
            val result =
                try {
                    revisions.acceptRealign(proposal, ctx, athleteId, confirmedPlanId != null, confirmedPlanId)
                } catch (e: IntervalsApiException) {
                    stopped(athleteId, e)
                    return@launch
                } catch (e: IOException) {
                    stopped(athleteId, e)
                    return@launch
                } catch (e: SerializationException) {
                    stopped(athleteId, e)
                    return@launch
                }
            if (athleteId != session.selectedAthleteId.value) return@launch
            if (result is CreateResult.NeedsReplaceConfirmation) {
                pending = PendingRealign(athleteId, proposal, ctx, result.info.currentPlanId)
                mutableState.update { it.copy(replacePrompt = result.info) }
                return@launch
            }
            // Whatever was written, or found changed, the shown proposal no longer stands.
            mutableState.update { it.copy(result = result, proposal = if (result is CreateResult.Busy) it.proposal else null) }
            if (result !is CreateResult.Busy) {
                onChanged()
                refresh()
            }
        }
    }

    /** Reports a write [failure] for [athleteId], whose outcome is unknown. */
    private fun stopped(
        athleteId: String,
        failure: Exception,
    ) {
        if (athleteId != session.selectedAthleteId.value) return
        mutableState.update { it.copy(proposal = null, error = "Realigning stopped: ${failure.message}. $CHECK_INTERVALS") }
        onChanged()
    }

    companion object {
        /** The Plan screen's Realign tooltip while its action is disabled (SPEC AC 227). */
        const val DISABLED_TOOLTIP = "Realign works on Race, Base building and Maintenance plans built here."

        private const val CHECK_INTERVALS = "Check intervals.icu for the new plan folder and the applied plan."
    }
}
