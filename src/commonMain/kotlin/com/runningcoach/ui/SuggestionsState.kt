package com.runningcoach.ui

import com.runningcoach.app.AcceptResult
import com.runningcoach.app.AnalysisContext
import com.runningcoach.app.CreateResult
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.domain.SuggestionAction
import kotlinx.datetime.LocalTime

/** A threshold card's [write] awaiting the user's confirmation, for [athleteId], the athlete it was analysed for. */
data class PendingThreshold(
    val athleteId: String,
    val write: SuggestionAction.WriteThreshold,
)

/**
 * The selected athlete's last analysis, last Accept or threshold write outcome, and whether a write for them is in
 * flight (AC 101); [confirming] is the threshold write awaiting the user's confirmation. [analysedAt] is when the shown
 * analysis finished, on the app clock. [stale] marks an analysis whose inputs changed on another tab since it began.
 * [revision] is the last revised plan's write, [replace] what an Away card's revision would replace, read with the
 * analysis, which the card shows and its Apply writes with (SPEC AC 69), and [replaced] what [revision] was sent to
 * replace. [selectionEpoch] counts the changes of the selected athlete, so a write captured at one sees a switch away
 * and back that the athlete id alone would not (B-47). [notice] is the last goal edit's outcome, said once where the
 * policy says the device tells of one (only the browser's page did before the unification).
 */
data class SuggestionsState(
    /** The athlete this state is of: null until known. */
    val athleteId: String? = null,
    /** The selection epoch this state was read under; null until known. */
    val selectionEpoch: Long? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val planDetailsNotice: String? = null,
    val notice: String? = null,
    val context: AnalysisContext? = null,
    val selectedFolderId: Long? = null,
    val result: AcceptResult? = null,
    val writing: Boolean = false,
    val confirming: PendingThreshold? = null,
    val analysedAt: LocalTime? = null,
    val stale: Boolean = false,
    val revision: CreateResult? = null,
    val replace: ReplaceRead? = null,
    val replaced: ReplaceInfo? = null,
)
