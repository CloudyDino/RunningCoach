package com.runningcoach.ui

import com.runningcoach.app.AthleteSession
import com.runningcoach.app.CreateResult
import com.runningcoach.app.PlanWriter
import com.runningcoach.app.ReplaceInfo
import com.runningcoach.app.ReplaceToken
import com.runningcoach.app.prefsIo
import com.runningcoach.data.IntervalsApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import java.io.IOException

/**
 * A plan written through the replace prompt (SPEC AC 69, 89, 90, 146), as the plan builder, an Away card and the Realign
 * card write theirs: [launch] runs [write] for an athlete and a payload [P]. A write that needs the go-ahead to replace
 * the applied plan wrote nothing: its payload waits, for that athlete and that prompt only, and [onPrompt] shows the
 * prompt; [confirm] writes it again with that prompt's [ReplaceToken], in the place of the plan it named and deleting
 * only what it counted, [decline] drops it. [decline] and [clear] also void every write in flight, whose prompt then
 * never shows, so a prompt dropped while its write was still running cannot arrive late. [onLaunch] runs as each write
 * starts. Any other result goes to [onResult], with the prompt the user confirmed for that write (null for a write that replaced
 * nothing, or wrote without a prompt), which the receipt names; a thrown intervals.icu, I/O or serialization failure,
 * after which what was written is unknown, to [onStopped]. Before either, [onApplied] hears of a write that may have
 * changed which plan is applied ([appliedBy]): only one whose payload [applies] a plan, never a Create-only one (RR-1).
 */
internal class ReplaceWrite<P>(
    private val scope: CoroutineScope,
    private val session: AthleteSession,
    private val write: suspend (payload: P, athleteId: String, confirmed: ReplaceToken?) -> CreateResult,
    private val onPrompt: (ReplaceInfo?) -> Unit,
    private val onResult: suspend (athleteId: String, result: CreateResult, replaced: ReplaceInfo?) -> Unit,
    private val onStopped: (athleteId: String, failure: Exception) -> Unit,
    private val onLaunch: () -> Unit = {},
    private val applies: (payload: P) -> Boolean = { true },
    private val onApplied: (athleteId: String, folderId: Long?) -> Unit = { _, _ -> },
) {
    /** A [payload] awaiting the go-ahead for the replace prompt [info] and its [token], raised for [athleteId]. */
    private class Pending<P>(
        val athleteId: String,
        val payload: P,
        val token: ReplaceToken,
        val info: ReplaceInfo,
    )

    private var pending: Pending<P>? = null

    // Bumped by [clear]: a write launched before the last clear may not raise a prompt.
    private var generation = 0L

    /**
     * Writes [payload] for [athleteId], as the confirmed prompt [confirmed] allows when set; without it, the plan it
     * would replace raises the prompt instead, kept only while [promptStands], by default while the athlete is selected.
     */
    fun launch(
        athleteId: String,
        payload: P,
        confirmed: ReplaceToken? = null,
        promptStands: () -> Boolean = { athleteId == session.selectedAthleteId.value },
    ): Job = run(athleteId, payload, confirmed, null, promptStands)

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
        return run(athleteId, confirmed.payload, confirmed.token, confirmed.info) { athleteId == session.selectedAthleteId.value }
    }

    /** [launch], [replacing] the plan of the prompt the user confirmed, if any, which goes to [onResult] with the result. */
    private fun run(
        athleteId: String,
        payload: P,
        confirmed: ReplaceToken?,
        replacing: ReplaceInfo?,
        promptStands: () -> Boolean,
    ): Job {
        onLaunch()
        val launched = generation
        return scope.launch {
            val applying = applies(payload)
            val stopped = { e: Exception ->
                // What was written, and whether the plan was applied, is unknown.
                if (applying) onApplied(athleteId, null)
                onStopped(athleteId, e)
            }
            val result = stoppable(stopped) { write(payload, athleteId, confirmed) } ?: return@launch
            if (result !is CreateResult.NeedsReplaceConfirmation) {
                appliedBy(result, applying)?.let { onApplied(athleteId, it.folderId) }
                onResult(athleteId, result, replacing)
            } else if (launched == generation && promptStands()) {
                pending = Pending(athleteId, payload, result.token, result.info)
                onPrompt(result.info)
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

/**
 * [block]'s result, or null once [onStopped] has the intervals.icu, I/O or serialization failure that stopped it, after
 * which what was written is unknown: every write the screens launch stops on these alike.
 */
internal inline fun <R : Any> stoppable(
    onStopped: (Exception) -> Unit,
    block: () -> R,
): R? =
    try {
        block()
    } catch (e: IntervalsApiException) {
        onStopped(e)
        null
    } catch (e: IOException) {
        onStopped(e)
        null
    } catch (e: SerializationException) {
        onStopped(e)
        null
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

/** Whether a write for the selected athlete is in flight (SPEC AC 101). */
internal fun AthleteSession.writingFlow(): Flow<Boolean> = combine(writes.inFlight, selectedAthleteId) { ids, id -> id in ids }

/**
 * Stores [fingerprint] among [athleteId]'s rejected suggestions, so later analyses omit that card (AC 96, SPEC AC 147);
 * throws `PreferencesException` when the preferences file cannot be written.
 */
internal suspend fun AthleteSession.rejectFingerprint(
    athleteId: String,
    fingerprint: String,
) {
    services.prefsIo("use") { store ->
        store.update { p -> p.withAthlete(athleteId) { it.copy(rejectedFingerprints = it.rejectedFingerprints + fingerprint) } }
    }
}
