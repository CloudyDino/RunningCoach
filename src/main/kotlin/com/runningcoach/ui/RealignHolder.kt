package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.PlanRequestValidator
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * The Realign card (SPEC AC 133, 139–147, 226, 227): [enabled] while the selected athlete's applied plan can be
 * realigned; [open] while the card shows, its [proposal] once computed, while [loading] it; [writing] while a write for
 * the athlete is in flight; [replacePrompt] the applied plan Accept would replace, awaiting the go-ahead, and [replaced]
 * the one the user confirmed replacing for [result] (null when it replaced none); [result] the last write and [error] the
 * last failure. [chart] is what the card
 * draws of the proposal ([realignChart]).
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
    val chart: RealignChart? = null,
    val replaced: ReplaceInfo? = null,
)

/** A realigned plan, [proposal] of [ctx]'s analysis, to write. */
private class RealignWrite(
    val proposal: RealignProposal,
    val ctx: AcceptContext,
)

/**
 * The Realign card shared by the Plan screen, which opens it on request (SPEC AC 226), and Suggestions, which shows the
 * automatic card and an Away card's Realign action (AC 77, 133). Proposals are computed on [compute]; Accept writes
 * through [RevisionService] once the user confirms replacing the applied plan (AC 146), and [onChanged] runs after a
 * write or a rejection, so the suggestions are analysed again; before it, [onApplied] after a write that may have
 * changed which plan is applied ([appliedBy]), with the folder it applied, null when unknown. A card closed for a layoff stays closed for it while the
 * app runs, and an open one keeps its race date, option and prompt, however often the suggestions are analysed again.
 */
class RealignHolder(
    private val session: AthleteSession,
    private val analysis: AnalysisService,
    private val revisions: RevisionService,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val onChanged: () -> Unit = {},
    private val onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
) {
    private val mutableState = MutableStateFlow(RealignState())
    val state: StateFlow<RealignState> = mutableState.asStateFlow()
    private val loads = LoadRunner(scope) { loading, error -> mutableState.update { it.copy(loading = loading, error = error) } }

    /** An analysis whose applied plan can be realigned, with the [input] that realigns it. */
    private class Realignable(
        val analysed: AnalysisContext,
        val input: AnalysisInput,
    )

    // The analysis the open card realigns, and the fingerprint of the automatic card for its layoff, if any.
    private var context: Realignable? = null
    private var fingerprint: String? = null

    // The automatic cards closed, by athlete and fingerprint: each stays closed until its layoff changes.
    private val closed = mutableSetOf<Pair<String, String>>()

    private val replace =
        ReplaceWrite<RealignWrite>(
            scope,
            session,
            { w, athleteId, token -> revisions.acceptRealign(w.proposal, w.ctx, athleteId, token) },
            { info -> mutableState.update { it.copy(replacePrompt = info) } },
            ::written,
            ::stopped,
            { mutableState.update { it.copy(result = null, error = null) } },
            onApplied = onApplied,
        )

    init {
        scope.launch { session.writingFlow().collect { writing -> mutableState.update { it.copy(writing = writing) } } }
        session.onAthleteChange(scope) {
            // Another athlete's card, prompt and analysis never carry over.
            context = null
            fingerprint = null
            replace.clear()
            loads.cancel()
            mutableState.update { RealignState(writing = it.writing) }
            refresh()
        }
    }

    /**
     * Reads whether the selected athlete's applied plan can be realigned, as an analysis finds it
     * ([AnalysisService.realignable], SPEC AC 226, 227).
     */
    fun refresh(): Job {
        val athleteId = session.selectedAthleteId.value
        return scope.launch {
            val enabled =
                try {
                    analysis.realignable(athleteId)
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
     * Opens the card on request for the applied plan as analysed now, with or without a layoff; a rejected or closed
     * automatic card does not keep it from showing (SPEC AC 147, 226).
     */
    fun open(): Job {
        mutableState.update { it.copy(open = true, proposal = null, chart = null, result = null) }
        replace.clear()
        return reanalysed { Realigner.propose(it) }
    }

    /**
     * Shows the card for [analysed], the Suggestions screen's analysis: the automatic card [suggestion] (SPEC AC 133),
     * unless it was closed for its layoff or is open already, or, without one, the plan realigned on request, as an Away
     * card's Realign action asks (AC 77).
     */
    fun show(
        analysed: AnalysisContext,
        suggestion: Suggestion?,
    ): Job {
        val input = analysed.realignableInput ?: return completedJob()
        val shown = state.value
        if (suggestion != null) {
            if (session.selectedAthleteId.value to suggestion.fingerprint in closed) return completedJob()
            // The open card keeps its race date, option and prompt while the suggestions are analysed again.
            val holding = shown.proposal != null || shown.loading || shown.replacePrompt != null
            if (shown.open && holding && fingerprint == suggestion.fingerprint) return completedJob()
        }
        mutableState.update { it.copy(open = true, result = null) }
        replace.clear()
        fingerprint = suggestion?.fingerprint
        val automatic = (suggestion?.action as? SuggestionAction.Realign)?.proposal
        return loads.launch { propose(Realignable(analysed, input), suggestion?.fingerprint) { automatic ?: Realigner.propose(it) } }
    }

    /** The card realigned to race on [date] instead (SPEC AC 139). */
    fun setRaceDate(date: LocalDate): Job =
        again { input, proposal -> Realigner.propose(input, date, proposal.option, proposal.tooHard, proposal.tooHardReason) }

    /** The card realigned by [option] instead (SPEC AC 141). */
    fun setOption(option: RealignOption): Job =
        again { input, proposal -> Realigner.propose(input, proposal.raceDate, option, proposal.tooHard, proposal.tooHardReason) }

    /**
     * Whether the card's race date field offers [date]: after the realigned plan's first day (today, or tomorrow once
     * today's run is done) and 6 to 30 plan weeks from it, as the plan builder's race date (SPEC AC 139, 140; REQUEST 14).
     */
    fun raceDateSelectable(date: LocalDate): Boolean {
        val first = (context ?: return false).input.firstChangeableDay
        val weeks = PlanRequestValidator.PLAN_WEEKS
        return date > first && PlanRequestValidator.weeksBetween(first, date) in weeks.first.toLong()..weeks.last.toLong()
    }

    /**
     * Closes the card, dropping any pending prompt and the last write's result; a card for a layoff stays closed for it
     * when the suggestions are analysed again, until the layoff's first or last day changes.
     */
    fun close() {
        loads.cancel()
        replace.clear()
        fingerprint?.let { closed += session.selectedAthleteId.value to it }
        mutableState.update { it.copy(open = false, proposal = null, loading = false, result = null) }
    }

    /**
     * Writes the shown proposal when it can be accepted (SPEC AC 145); the applied plan it replaces raises
     * [RealignState.replacePrompt] first, and nothing is written until [confirmReplace] (AC 146).
     */
    fun accept(): Job {
        val proposal = state.value.proposal ?: return completedJob()
        val ctx = context?.analysed?.accept ?: return completedJob()
        if (!proposal.acceptable || state.value.writing) return completedJob()
        return replace.launch(session.selectedAthleteId.value, RealignWrite(proposal, ctx))
    }

    /**
     * Writes the proposal the pending replace prompt was raised for, whose receipt names that prompt
     * ([RealignState.replaced]); nothing when it belongs to another athlete.
     */
    fun confirmReplace(): Job = replace.confirm()

    /** Dismisses the replace prompt without sending anything. */
    fun declineReplace() = replace.decline()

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
                session.rejectFingerprint(athleteId, rejected)
            } catch (e: PreferencesException) {
                mutableState.update { it.copy(error = e.message) }
                return@launch
            }
            if (athleteId == session.selectedAthleteId.value) onChanged()
        }
    }

    /**
     * Shows [proposal] of [realignable]'s input on its card, with the chart it draws, both computed on [compute], and the
     * automatic card's [cardFingerprint].
     */
    private suspend fun propose(
        realignable: Realignable,
        cardFingerprint: String?,
        proposal: (AnalysisInput) -> RealignProposal,
    ) {
        val input = realignable.input
        val (proposed, chart) = withContext(compute) { proposal(input).let { it to realignChart(input, it) } }
        context = realignable
        fingerprint = cardFingerprint ?: proposed.layoff?.let(Realigner::fingerprint)
        mutableState.update { it.copy(proposal = proposed, chart = chart) }
    }

    /** The open card's plan realigned again by [proposal] from what its analysis read. */
    private fun again(proposal: (AnalysisInput, RealignProposal) -> RealignProposal): Job {
        val realignable = context ?: return completedJob()
        val shown = state.value.proposal ?: return completedJob()
        return loads.launch { propose(realignable, fingerprint) { proposal(it, shown) } }
    }

    /**
     * The applied plan analysed now and realigned by [proposal]; the card closes, its action disabled, when that plan
     * can no longer be realigned.
     */
    private fun reanalysed(proposal: (AnalysisInput) -> RealignProposal): Job {
        val athleteId = session.selectedAthleteId.value
        return loads.launch {
            val analysed = analysis.analyse(null, null)
            if (athleteId != session.selectedAthleteId.value) return@launch
            val input =
                analysed.realignableInput ?: run {
                    mutableState.update { it.copy(open = false, proposal = null, enabled = false) }
                    throw LoadException(DISABLED_TOOLTIP, IllegalStateException("the applied plan is not realigned"))
                }
            propose(Realignable(analysed, input), null, proposal)
        }
    }

    /**
     * Shows [result], the write for [athleteId] in the place of the plan the confirmed prompt [replaced] named: whatever
     * was written, or found changed, the shown proposal no longer stands, and the suggestions are analysed again. One
     * proposed before today, refused before its first write or before its apply, is proposed again from today's
     * analysis, with the race date and option it had (SPEC AC 225).
     */
    private suspend fun written(
        athleteId: String,
        result: CreateResult,
        replaced: ReplaceInfo?,
    ) {
        if (athleteId != session.selectedAthleteId.value) return
        if (result is CreateResult.Busy) {
            mutableState.update { it.copy(result = result, replaced = replaced) }
            return
        }
        val shown = state.value.proposal
        mutableState.update { it.copy(result = result, replaced = replaced, proposal = null) }
        if ((result as? CreateResult.Failure)?.newDay == true) {
            reanalysed { Realigner.propose(it, shown?.raceDate, shown?.option, shown?.tooHard == true, shown?.tooHardReason) }.join()
        }
        onChanged()
        refresh()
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
