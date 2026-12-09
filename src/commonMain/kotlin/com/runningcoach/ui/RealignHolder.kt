package com.runningcoach.ui

import com.runningcoach.app.AcceptContext
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.AnalysisService
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriteSession
import com.runningcoach.app.PreferencesException
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.RevisionService
import com.runningcoach.app.preferencesIo
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.updateScoped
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate

/** A realigned plan, [proposal] of [ctx]'s analysis, to write. */
private class RealignWrite(
    val proposal: RealignProposal,
    val ctx: AcceptContext,
)

/**
 * The Realign card shared by the Plan screen, which opens it on request (SPEC AC 226), and Suggestions, which shows the
 * automatic card and an Away card's Realign action (AC 77, 133). Proposals are computed on [compute]; Apply writes
 * through [RevisionService] in the place of what the card shows it replaces (AC 146), and [onChanged] runs after a
 * write or a rejection, so the suggestions are analysed again; before it, [onApplied] after a write that may have
 * changed which plan is applied ([appliedBy]), with the folder it applied, null when unknown. A card closed for a layoff stays closed for it while the
 * app runs, and an open one keeps its race date and option, however often the suggestions are analysed again.
 */
class RealignHolder(
    private val session: PlanWriteSession,
    private val analysis: AnalysisService,
    private val revisions: RevisionService,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val onChanged: () -> Unit = {},
    private val onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
    private val loadError: (IntervalsApiException) -> String = { it.message ?: "Could not read the applied plan." },
    private val log: (String) -> Unit = {},
) {
    private val mutableState = MutableStateFlow(RealignState())
    val state: StateFlow<RealignState> = mutableState.asStateFlow()
    private val loads =
        PortableLoadRunner(scope, loadError, log) { loading, error ->
            mutableState.update { it.copy(loading = loading, error = error) }
        }

    /** An analysis whose applied plan can be realigned, with the [input] that realigns it. */
    private class Realignable(
        val analysed: AnalysisContext,
        val input: AnalysisInput,
        val selectionEpoch: Long,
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
            {},
            ::written,
            ::stopped,
            { mutableState.update { it.copy(result = null, error = null) } },
            onApplied = onApplied,
            onReread = { athleteId, read -> mutableState.update { it.copy(replace = ReplaceRead(athleteId, read, changed = true)) } },
        )

    init {
        scope.launch {
            combine(session.writes.inFlight, session.selectedAthleteId) { ids, id -> id in ids }.collect { writing ->
                mutableState.update { it.copy(writing = writing) }
            }
        }
        scope.launch {
            session.selectedAthleteId.drop(1).collect {
                // Another athlete's card, what it replaces and analysis never carry over.
                context = null
                fingerprint = null
                replace.clear()
                loads.cancel()
                mutableState.update { RealignState(writing = it.writing) }
                refresh()
            }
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
        mutableState.update { it.copy(open = true, proposal = null, chart = null, result = null, replace = null) }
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
        selectionEpoch: Long = session.selectionEpoch,
    ): Job {
        if (selectionEpoch != session.selectionEpoch) return completedJob()
        val input = analysed.realignableInput ?: return completedJob()
        val shown = state.value
        if (suggestion != null) {
            if (session.selectedAthleteId.value to suggestion.fingerprint in closed) return completedJob()
            // The open card keeps its race date and option while the suggestions are analysed again.
            val holding = shown.proposal != null || shown.loading
            if (shown.open && holding && fingerprint == suggestion.fingerprint) return completedJob()
        }
        mutableState.update { it.copy(open = true, result = null, replace = null) }
        replace.clear()
        fingerprint = suggestion?.fingerprint
        val automatic = (suggestion?.action as? SuggestionAction.Realign)?.proposal
        return loads.launch {
            propose(Realignable(analysed, input, selectionEpoch), suggestion?.fingerprint) { automatic ?: Realigner.propose(it) }
            readReplace(analysed)
        }
    }

    /** The card realigned to race on [date] instead (SPEC AC 139). */
    fun setRaceDate(date: LocalDate): Job =
        again {
            input,
            proposal,
            ->
            Realigner.propose(input, date, proposal.option, proposal.tooHard, proposal.tooHardReason)
        }

    /** The card realigned by [option] instead (SPEC AC 141). */
    fun setOption(option: RealignOption): Job =
        again { input, proposal ->
            Realigner.propose(input, proposal.raceDate, option, proposal.tooHard, proposal.tooHardReason)
        }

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
     * Closes the card, dropping what it replaces and the last write's result; a card for a layoff stays closed for it
     * when the suggestions are analysed again, until the layoff's first or last day changes.
     */
    fun close() {
        loads.cancel()
        replace.clear()
        fingerprint?.let { closed += session.selectedAthleteId.value to it }
        mutableState.update { it.copy(open = false, proposal = null, loading = false, result = null, replace = null) }
    }

    /**
     * Writes the shown proposal when it can be accepted (SPEC AC 145), in the place of what the card shows it replaces
     * ([RealignState.replace], AC 146); nothing while that is unread or was read for another athlete.
     */
    fun accept(): Job {
        val athleteId = session.selectedAthleteId.value
        val proposal = state.value.proposal ?: return completedJob()
        val realignable = context ?: return completedJob()
        val ctx = realignable.analysed.accept ?: return completedJob()
        val read = state.value.replace?.applying(athleteId) ?: return completedJob()
        if (!proposal.acceptable || state.value.writing || realignable.selectionEpoch != session.selectionEpoch) return completedJob()
        return replace.launch(athleteId, RealignWrite(proposal, ctx), read) {
            athleteId == session.selectedAthleteId.value && realignable.selectionEpoch == session.selectionEpoch
        }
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
        val selectionEpoch = session.selectionEpoch
        return scope.launch {
            try {
                session.verificationPreferences.preferencesIo("use") { preferences ->
                    preferences.updateScoped(setOf(PreferenceResources.athlete(athleteId))) { prefs ->
                        require(session.selectedAthleteId.value == athleteId && session.selectionEpoch == selectionEpoch) {
                            "The selected athlete changed. Try again."
                        }
                        prefs.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + rejected) }
                    }
                }
            } catch (e: PreferencesException) {
                mutableState.update { it.copy(error = e.message) }
                return@launch
            } catch (e: IllegalArgumentException) {
                if (athleteId == session.selectedAthleteId.value) mutableState.update { it.copy(error = e.message) }
                return@launch
            }
            if (athleteId == session.selectedAthleteId.value && session.selectionEpoch == selectionEpoch) onChanged()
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
        if (realignable.selectionEpoch != session.selectionEpoch) return
        context = realignable
        fingerprint = cardFingerprint ?: proposed.layoff?.let(Realigner::fingerprint)
        mutableState.update { it.copy(proposal = proposed, chart = chart) }
    }

    /** The open card's plan realigned again by [proposal] from what its analysis read. */
    private fun again(proposal: (AnalysisInput, RealignProposal) -> RealignProposal): Job {
        val realignable = context ?: return completedJob()
        val shown = state.value.proposal ?: return completedJob()
        return loads.launch {
            propose(realignable, fingerprint) { proposal(it, shown) }
        }
    }

    /**
     * The applied plan analysed now and realigned by [proposal]; the card closes, its action disabled, when that plan
     * can no longer be realigned.
     */
    private fun reanalysed(proposal: (AnalysisInput) -> RealignProposal): Job {
        val athleteId = session.selectedAthleteId.value
        val selectionEpoch = session.selectionEpoch
        return loads.launch {
            val analysed = analysis.analyse(null, null)
            if (athleteId != session.selectedAthleteId.value || selectionEpoch != session.selectionEpoch) return@launch
            val input =
                analysed.realignableInput ?: run {
                    mutableState.update { it.copy(open = false, proposal = null, enabled = false) }
                    throw LoadException(DISABLED_TOOLTIP, IllegalStateException("the applied plan is not realigned"))
                }
            propose(Realignable(analysed, input, selectionEpoch), null, proposal)
            readReplace(analysed)
        }
    }

    /** Reads what Apply replaces of [analysed]'s plan, which the card shows; nothing without an accept context. */
    private suspend fun readReplace(analysed: AnalysisContext) {
        val athleteId = session.selectedAthleteId.value
        val selectionEpoch = session.selectionEpoch
        val ctx = analysed.accept ?: return
        val prompt =
            try {
                revisions.replacing(ctx, athleteId) as? CreateResult.NeedsReplaceConfirmation
            } catch (e: IntervalsApiException) {
                if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
                    mutableState.update { it.copy(error = loadError(e)) }
                }
                null
            } catch (e: PreferencesException) {
                if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
                    mutableState.update { it.copy(error = e.message) }
                }
                null
            }
        if (athleteId == session.selectedAthleteId.value && selectionEpoch == session.selectionEpoch) {
            mutableState.update { it.copy(replace = ReplaceRead(athleteId, prompt)) }
        }
    }

    /**
     * Shows [result], the write for [athleteId] in the place of what the card's read [replaced] named: whatever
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
            reanalysed {
                Realigner.propose(it, shown?.raceDate, shown?.option, shown?.tooHard == true, shown?.tooHardReason)
            }.join()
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
