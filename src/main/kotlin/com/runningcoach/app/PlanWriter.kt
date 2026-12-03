package com.runningcoach.app

import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Whether a new plan is only written to the owner's library or also applied to the selected athlete's calendar. */
enum class CreateMode { CREATE_ONLY, CREATE_AND_APPLY }

/** The plan applying a new one would replace, and how many of its workouts are on the calendar from today on (AC 89, 91). */
data class ReplaceInfo(
    val currentPlanId: Long,
    val currentPlanName: String,
    val futureWorkoutEventCount: Int,
)

sealed interface CreateResult {
    /** Every write succeeded; [report] verifies the folder read back afterwards (AC 92). */
    data class Success(
        val folderId: Long,
        val workoutIds: List<Long>,
        val applied: Boolean,
        val report: VerificationReport,
    ) : CreateResult

    /** Applying needs the user's go-ahead to replace [info]'s plan; nothing was written (AC 89). */
    data class NeedsReplaceConfirmation(
        val info: ReplaceInfo,
    ) : CreateResult

    /** The owner already has a folder named exactly [name]; nothing was written (AC 86). */
    data class FolderExists(
        val name: String,
    ) : CreateResult

    /** [failedCall] failed and nothing was written after it; [message] lists what was created before it (AC 93). */
    data class Failure(
        val failedCall: String,
        val message: String,
    ) : CreateResult

    /** Another write for the selected athlete was in flight; nothing was sent. */
    data object Busy : CreateResult
}

/** Writes a generated plan to intervals.icu: a folder and its workouts under the owner, optionally applied to the selected athlete. */
class PlanWriter(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /** The plan id each athlete's last replace confirmation named; a bare `replaceConfirmed` confirms only that plan. */
    private val promptedPlanIds = ConcurrentHashMap<String, Long>()

    /**
     * Writes [plan] for [athleteId] (by default the athlete selected now) under that athlete's write lock: the folder
     * at the plan's Monday folder start, then its workouts in ascending day order, then in [CreateMode.CREATE_AND_APPLY]
     * the apply PUT from that Monday; then persists the folder's [PlanRecord] with the plan's own start date and the
     * ceiling it was built under (SPEC AC 147), and verifies the folder read back. Nothing is sent when the workouts'
     * days do not match their dates from that Monday, and nothing is written when the folder name is taken, when the
     * plan has a date before today, or when applying would replace a plan that was not confirmed: [replaceConfirmed]
     * covers only the applied plan [confirmedPlanId], by default the one the last
     * [CreateResult.NeedsReplaceConfirmation] for [athleteId] named, and any other applied plan is prompted for again.
     * The first failed write stops the sequence. Nothing is ever removed from intervals.icu. The optional race goal
     * [goalTimeSec] is kept in the record only (SPEC AC 83).
     */
    suspend fun create(
        plan: GeneratedPlan,
        mode: CreateMode,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
        athleteId: String = session.selectedAthleteId.value,
        goalTimeSec: Int? = null,
    ): CreateResult {
        val confirmed = if (replaceConfirmed) confirmedPlanId ?: promptedPlanIds[athleteId] else null
        val outcome = session.writes.runExclusive(athleteId) { createExclusive(plan, mode, confirmed, athleteId, goalTimeSec) }
        return when (outcome) {
            is Exclusive.Ran -> outcome.value
            Exclusive.Busy -> CreateResult.Busy
        }
    }

    /** Runs [createUnderNameLock] holding the owner's folder-name lock until its folder POST ends (or it returns). */
    private suspend fun createExclusive(
        plan: GeneratedPlan,
        mode: CreateMode,
        confirmedPlanId: Long?,
        athleteId: String,
        goalTimeSec: Int?,
    ): CreateResult {
        val names = session.ownerFolderNames
        var held = true
        names.lock()
        try {
            return createUnderNameLock(plan, mode, confirmedPlanId, athleteId, goalTimeSec) {
                if (held) {
                    held = false
                    names.unlock()
                }
            }
        } finally {
            if (held) names.unlock()
        }
    }

    private suspend fun createUnderNameLock(
        plan: GeneratedPlan,
        mode: CreateMode,
        confirmedPlanId: Long?,
        athleteId: String,
        goalTimeSec: Int?,
        releaseNameLock: () -> Unit,
    ): CreateResult {
        val spec = plan.spec
        val folderStart = spec.folderStart
        // `R/AGENTS.md` §7: intervals.icu dates each workout as the Monday folder start + day, so they must not drift apart.
        if (plan.workouts.any { folderStart.plusDays(it.day.toLong()) != it.date }) {
            return CreateResult.Failure(PREFLIGHT_CALL, "workout days do not match their dates from folder Monday $folderStart")
        }
        if (session.ownerFolders().any { it.name == spec.name }) return CreateResult.FolderExists(spec.name)
        val planDto = session.trainingPlan(athleteId)
        val today = session.today(planDto)
        val applying = mode == CreateMode.CREATE_AND_APPLY
        if (applying && planDto.trainingPlanId != null && planDto.trainingPlanId != confirmedPlanId) {
            val info = replaceInfo(athleteId, planDto, today)
            if (info != null) {
                promptedPlanIds[athleteId] = info.currentPlanId
                return CreateResult.NeedsReplaceConfirmation(info)
            }
        }
        if (spec.startDate < today || plan.workouts.any { it.date < today }) {
            return CreateResult.Failure(PREFLIGHT_CALL, "plan contains dates before today")
        }

        val ownerId = session.ownerId
        var createdFolderId: Long? = null
        val workoutIds = mutableListOf<Long>()
        var call = "POST /athlete/$ownerId/folders"
        var callWrites = true
        val folderId =
            try {
                val folderBody = FolderCreateDto(name = spec.name, startDateLocal = "${folderStart}T00:00:00")
                val id = session.client.createFolder(ownerId, folderBody).id
                releaseNameLock()
                createdFolderId = id
                for (workout in plan.workouts.sortedBy { it.day }) {
                    call = "POST /athlete/$ownerId/workouts (day ${workout.day})"
                    val body = WorkoutCreateDto(folderId = id, day = workout.day, name = workout.name, description = workout.description)
                    workoutIds += session.client.createWorkout(ownerId, body).id
                }
                if (applying) {
                    // Another client may have applied a plan during the POSTs; never replace one the user did not confirm.
                    call = "GET /athlete/$athleteId/training-plan"
                    callWrites = false
                    val current = session.trainingPlan(athleteId).trainingPlanId
                    call = "PUT /athlete/$athleteId/training-plan"
                    callWrites = true
                    if (current != planDto.trainingPlanId) {
                        val changed = "the applied plan changed from ${planDto.trainingPlanId ?: "none"} to ${current ?: "none"}"
                        return failure(call, id, workoutIds, "was not sent ($changed)")
                    }
                    session.client.applyTrainingPlan(athleteId, id, folderStart)
                }
                id
            } catch (e: IntervalsApiException) {
                val uncertain = callWrites && (e.answeredSuccess || e.cause is IntervalsApiException)
                return failure(call, createdFolderId, workoutIds, "failed (${e.message})", uncertain)
            } catch (e: IllegalArgumentException) {
                return failure(call, createdFolderId, workoutIds, "failed (${e.message})")
            }

        val record =
            PlanRecord(
                folderId = folderId,
                ownerId = ownerId,
                athleteId = athleteId,
                method = spec.method.id.name,
                raceDate = spec.raceDate.toString(),
                raceDistanceMeters = spec.raceDistanceM,
                requestedStartDate = spec.startDate.toString(),
                runsPerWeek = spec.runsPerWeek,
                peakCeiling = spec.volumeCeiling,
                basis = DtoMapping.progressionBasisRecord(spec),
                goalTimeSec = goalTimeSec,
                origin = PlanOrigin.GENERATED,
            )
        withContext(session.services.ioDispatcher) {
            session.services.prefs.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
        }
        val report =
            verifier.run(
                folderId,
                plan.workouts.size,
                spec.method,
                spec.raceDate,
                VerificationScope.AfterCreate,
                athleteId,
            )
        return CreateResult.Success(folderId, workoutIds.toList(), applying, report)
    }

    /** A stopped write sequence: [call] then [reason]; the message lists what was created before it (AC 93). */
    private fun failure(
        call: String,
        folderId: Long?,
        workoutIds: List<Long>,
        reason: String,
        uncertain: Boolean = false,
    ): CreateResult.Failure {
        // The call may have taken effect anyway: a 2xx with an unreadable body, or a failed duplicate check.
        val maybe = if (uncertain) "$call may have taken effect anyway; check intervals.icu. " else ""
        val created =
            when {
                folderId == null && uncertain -> maybe.trimEnd()
                folderId == null -> "Nothing was created."
                workoutIds.isEmpty() -> "Created folder $folderId. $maybe$PARTIAL_FOLDER_NOTICE"
                else -> "Created folder $folderId and workouts ${workoutIds.joinToString(", ")}. $maybe$PARTIAL_FOLDER_NOTICE"
            }
        return CreateResult.Failure(call, "$call $reason. $created")
    }

    /** [athleteId]'s applied plan in [dto], or null when none is applied; [today] is in the athlete's timezone. */
    private suspend fun replaceInfo(
        athleteId: String,
        dto: TrainingPlanDto,
        today: LocalDate,
    ): ReplaceInfo? {
        val planId = dto.trainingPlanId ?: return null
        val futureCount =
            session.futureEvents(today, athleteId).count {
                it.category == CalendarEvent.WORKOUT && it.planFolderId == planId && it.date >= today
            }
        return ReplaceInfo(planId, dto.trainingPlan?.name ?: "plan $planId", futureCount)
    }

    companion object {
        /** [CreateResult.Failure.failedCall] when the plan was rejected before any write. */
        const val PREFLIGHT_CALL = "preflight"

        /** The last sentence of a failure message once a folder was created (AC 93). */
        const val PARTIAL_FOLDER_NOTICE = "The partial folder remains in intervals.icu."
    }
}
