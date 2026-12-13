package com.runningcoach.app

import com.runningcoach.data.AcceptedDeviationRecord
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.MethodId
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/** One workout of a [PendingPlanWrite], in the order its POSTs are sent (by day). */
@Serializable
data class PendingPlanWorkout(
    val day: Int,
    val name: String,
    val description: String,
)

/**
 * A plan write whose requests may still be changing intervals.icu. It is saved, with its reservations, before the
 * first request, and again before each later one, so a write cut short (a crash, a closed tab, a lost response) is
 * finished from fresh reads rather than repeated.
 *
 * It holds everything needed to finish without the reviewed plan: the folder [folderName] from [folderStart], its
 * [workouts], whether to [apply] it, the plan the user confirmed replacing ([confirmedPlan]) and the events that prompt
 * counted ([confirmedEvents]) and the replacement boundary ([replacementStartDate]), the [record] to store (its folder
 * id a placeholder) and its [deviations] (workout ids are positions in [workouts]). Progress so far: the created [folderId]
 * and [workoutIds], whether it was [applied],
 * the replaced events to remove ([toRemove], judged on [removeFrom] once the record is stored) and those [removed], those
 * a later run kept because their day had passed or they were run ([keptPassed]) or the athlete's time zone was unknown
 * ([keptNoZone]), and a [keptNotice] for the user. [sent] means the next request was sent and its outcome is not known.
 */
@Serializable
data class PendingPlanWrite(
    val id: String,
    val athleteId: String,
    val ownerId: String,
    val folderName: String,
    val folderStart: LocalDate,
    val startDate: LocalDate,
    val apply: Boolean,
    val method: MethodId,
    val raceDate: LocalDate? = null,
    val revises: Long? = null,
    val confirmedPlan: Long? = null,
    val confirmedEvents: List<Long> = emptyList(),
    val confirmedEventDates: Map<Long, LocalDate> = emptyMap(),
    val replacementStartDate: LocalDate? = null,
    val workouts: List<PendingPlanWorkout>,
    val record: PlanRecord,
    val deviations: List<AcceptedDeviationRecord> = emptyList(),
    val replacesApplied: Boolean = false,
    val folderId: Long? = null,
    val workoutIds: List<Long> = emptyList(),
    val applied: Boolean = false,
    val toRemove: List<Long>? = null,
    val removeFrom: LocalDate? = null,
    val removed: List<Long> = emptyList(),
    val keptPassed: List<Long> = emptyList(),
    val keptNoZone: List<Long> = emptyList(),
    val keptNotice: String? = null,
    val sent: Boolean = false,
    val sharedDescription: String? = null,
    val startingCtl: Int? = null,
    val startingAtl: Int? = null,
) {
    /** The next thing to do, derived from progress alone. */
    val step: PlanWriteStep
        get() =
            when {
                folderId == null -> PlanWriteStep.FOLDER
                workoutIds.size < workouts.size -> PlanWriteStep.WORKOUT
                apply && !applied -> PlanWriteStep.APPLY
                toRemove == null -> PlanWriteStep.RECORD
                toRemove.any { it !in removed } -> PlanWriteStep.REMOVE
                else -> PlanWriteStep.VERIFY
            }

    /** What the user is told about replaced workouts left on the calendar, over every run of the write, or null. */
    val removalNotice: String?
        get() {
            val zone =
                when {
                    keptNoZone.isEmpty() -> null
                    removed.isEmpty() && keptPassed.isEmpty() -> PlanWriter.TIMEZONE_UNKNOWN
                    else -> PlanWriter.keptNoTimeZone(keptNoZone.size)
                }
            val passed = keptPassed.takeIf { it.isNotEmpty() }?.let { PlanWriter.keptReplaced(it.size) }
            return listOfNotNull(keptNotice, passed, zone).joinToString(" ").ifEmpty { null }
        }

    /** Whether nothing was ever sent, so dropping it can lose nothing. */
    val neverSent: Boolean get() = folderId == null && !sent
}

/** The steps of a plan write, in order; only FOLDER, WORKOUT, APPLY and REMOVE send a request. */
enum class PlanWriteStep { FOLDER, WORKOUT, APPLY, RECORD, REMOVE, VERIFY }

/**
 * Durable progress of browser plan writes. [begin] reserves every resource the write may touch, atomically refusing
 * any conflicting reservation; [update] records progress, only growing the reservation; only a caller that has
 * established the outcome may [finish] it. Preferences read or written by the plan write must run in [withPending]
 * with the latest stored state.
 */
interface PlanWriteRecovery {
    /** Every unfinished plan write of this browser's account. */
    suspend fun pending(): List<PendingPlanWrite>

    /** Saves [draft] under a new id; null when another operation holds a conflicting reservation. */
    suspend fun begin(draft: PendingPlanWrite): PendingPlanWrite?

    suspend fun update(
        previous: PendingPlanWrite,
        next: PendingPlanWrite,
    ): Boolean

    suspend fun finish(pending: PendingPlanWrite): Boolean

    suspend fun <T> withPending(
        pending: PendingPlanWrite,
        block: suspend () -> T,
    ): T
}

class PlanWriteRecoveryException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Null on desktop, whose writes keep their own behaviour; in a browser, one that refuses until recovery is wired. */
internal expect fun defaultPlanWriteRecovery(): PlanWriteRecovery?

/** The outcome of [PlanWriter.abandon]. */
sealed interface PlanAbandonResult {
    /** The pending write was released without sending anything; [message] says what may remain in intervals.icu. */
    data class Abandoned(
        val message: String,
    ) : PlanAbandonResult

    data class Failure(
        val message: String,
    ) : PlanAbandonResult

    data object NotPending : PlanAbandonResult

    data object Busy : PlanAbandonResult
}
