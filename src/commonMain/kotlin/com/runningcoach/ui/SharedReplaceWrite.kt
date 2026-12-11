package com.runningcoach.ui

import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.SelectedAthleteSession
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException

/**
 * [block]'s result, or null after [onStopped] once an intervals.icu failure or a response that can't be read stopped
 * it; anything else is rethrown, for [ReplaceWrite.launch] to log and stop the write the same way on every platform
 * (C-G15).
 */
internal inline fun <R : Any> stoppable(
    onStopped: (Exception) -> Unit,
    block: () -> R,
): R? =
    try {
        block()
    } catch (e: Exception) {
        if (e !is IntervalsApiException && e !is SerializationException) throw e
        onStopped(e)
        null
    }

/**
 * A plan written in the place of the applied one (SPEC AC 69, 89, 90, 146): [launch] runs [write] for an athlete and a
 * payload [P]. The plan builder writes through the replace prompt: a write that needs the go-ahead to replace the
 * applied plan wrote nothing, its payload waits, for that athlete and that prompt only, and [onPrompt] shows the prompt;
 * [confirm] writes it again with that prompt's [ReplaceToken], in the place of the plan it named and deleting only what
 * it counted, [decline] drops it. An Away or Realign card writes with the read its card shows ([ReplaceRead]) instead,
 * and a write that finds the calendar changed since goes to [onReread] with the fresh read, nothing held. [decline]
 * and [clear] also void every write in flight, whose prompt or read then never shows, so one dropped while its write was
 * still running cannot arrive late. [onLaunch] runs as each write starts. Any other result goes to [onResult], with the
 * prompt or read the user applied for that write (null for a write that replaced nothing), which the receipt names; a
 * thrown intervals.icu, I/O or serialization failure, after which what was written is unknown, to [onStopped]. Before
 * either, [onApplied] hears of a write that may have changed which plan is applied ([appliedBy]): only one whose payload
 * [applies] a plan, never a Create-only one (RR-1).
 */
internal class ReplaceWrite<P>(
    private val scope: CoroutineScope,
    private val session: SelectedAthleteSession,
    private val write: suspend (payload: P, athleteId: String, confirmed: ReplaceToken?) -> CreateResult,
    private val onPrompt: (ReplaceInfo?) -> Unit,
    private val onResult: suspend (athleteId: String, result: CreateResult, replaced: ReplaceInfo?) -> Unit,
    private val onStopped: (athleteId: String, failure: Exception) -> Unit,
    private val onLaunch: () -> Unit = {},
    private val applies: (payload: P) -> Boolean = { true },
    private val onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
    private val onReread: (athleteId: String, read: CreateResult.NeedsReplaceConfirmation) -> Unit = { _, _ -> },
    private val onFinished: suspend () -> Unit = {},
) {
    /** A [payload] awaiting the go-ahead for the replace [prompt] raised for [athleteId]. */
    private class Pending<P>(
        val athleteId: String,
        val payload: P,
        val prompt: CreateResult.NeedsReplaceConfirmation,
    )

    private var pending: Pending<P>? = null

    // Bumped by [clear]: a write launched before the last clear may not raise a prompt.
    private var generation = 0L

    /**
     * Writes [payload] for [athleteId], as the [read] its card shows allows when set, which goes to [onReread] afresh
     * when what the write replaces changed since; without it, the plan it would replace raises the prompt instead. Either
     * is kept only while [promptStands], by default while the athlete is selected.
     */
    fun launch(
        athleteId: String,
        payload: P,
        read: CreateResult.NeedsReplaceConfirmation? = null,
        promptStands: () -> Boolean = { athleteId == session.selectedAthleteId.value },
    ): Job = run(athleteId, payload, read, read != null, promptStands)

    /**
     * Writes the payload the pending prompt was raised for, with that prompt's token, while its athlete is selected
     * and it still [stands]; else nothing.
     */
    fun confirm(stands: (P) -> Boolean = { true }): Job {
        val confirmed = pending
        clear()
        if (confirmed == null || confirmed.athleteId != session.selectedAthleteId.value || !stands(confirmed.payload)) {
            return completedJob()
        }
        val athleteId = confirmed.athleteId
        return run(athleteId, confirmed.payload, confirmed.prompt, false) { athleteId == session.selectedAthleteId.value }
    }

    /**
     * [launch] in the place of the plan [confirmed] names, if any, which goes to [onResult] with the result; a write that
     * needs the go-ahead again goes to [onReread] when its read was [shown] on a card, else is held for [confirm].
     */
    private fun run(
        athleteId: String,
        payload: P,
        confirmed: CreateResult.NeedsReplaceConfirmation?,
        shown: Boolean,
        promptStands: () -> Boolean,
    ): Job {
        onLaunch()
        val launched = generation
        return scope.launch {
            try {
                val applying = applies(payload)
                val stopped = { e: Exception ->
                    // What was written, and whether the plan was applied, is unknown.
                    if (applying) onApplied(athleteId, null)
                    onStopped(athleteId, e)
                }
                val result =
                    try {
                        stoppable(stopped) { write(payload, athleteId, confirmed?.token) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        println("Plan write stopped: ${e::class.simpleName}")
                        stopped(e)
                        null
                    } ?: return@launch
                if (result !is CreateResult.NeedsReplaceConfirmation) {
                    appliedBy(result, applying)?.let { onApplied(athleteId, it.folderId) }
                    onResult(athleteId, result, confirmed?.info)
                } else if (launched == generation && promptStands()) {
                    if (shown) {
                        onReread(athleteId, result)
                    } else {
                        pending = Pending(athleteId, payload, result)
                        onPrompt(result.info)
                    }
                }
            } finally {
                onFinished()
            }
        }
    }

    /** Dismisses the prompt without sending anything. */
    fun decline() = clear()

    /** Drops the pending payload, whose inputs no longer hold, and the prompt with it, voiding any write in flight's. */
    fun clear() {
        generation++
        pending = null
        onPrompt(null)
    }
}

/** A plan write's effect on which plan is applied: [folderId] applied, or, when null, whichever plan is applied now. */
internal class AppliedChange(
    val folderId: Long?,
)

/**
 * What [result] of a write that was [applying] a plan, or not, did to the applied plan: the folder it applied; after a
 * failure of an applying write past its preflight, which may have stopped after its apply landed, an unknown plan; null
 * when the applied plan stayed as it was: nothing written, a failure before any write, or a Create-only write (RR-1).
 */
internal fun appliedBy(
    result: CreateResult,
    applying: Boolean = true,
): AppliedChange? =
    when (result) {
        is CreateResult.Success -> AppliedChange(result.folderId).takeIf { result.applied }
        is CreateResult.Failure -> AppliedChange(null).takeIf { applying && result.failedCall != PlanWriter.PREFLIGHT_CALL }
        is CreateResult.NeedsReplaceConfirmation, is CreateResult.FolderExists, CreateResult.Busy -> null
    }
