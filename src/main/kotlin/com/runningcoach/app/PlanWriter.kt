package com.runningcoach.app

import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import kotlinx.coroutines.withContext
import java.time.LocalDate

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
        val written: List<WrittenObject>,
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

    /** [failedCall] failed and nothing was written after it; [createdFolderId] and [createdWorkoutIds] remain (AC 93). */
    data class Failure(
        val failedCall: String,
        val createdFolderId: Long?,
        val createdWorkoutIds: List<Long>,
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
    /**
     * Writes [plan] under the selected athlete's write lock: the folder, then its workouts in ascending day order, then
     * in [CreateMode.CREATE_AND_APPLY] the apply PUT; then persists the folder's [PlanRecord] and verifies the folder
     * read back. Nothing is written when the
     * folder name is taken, when applying would replace a plan and [replaceConfirmed] is false, or when the plan has a
     * date before today; the first failed write stops the sequence. Nothing is ever removed from intervals.icu.
     */
    suspend fun create(
        plan: GeneratedPlan,
        mode: CreateMode,
        replaceConfirmed: Boolean,
    ): CreateResult {
        val athleteId = session.selectedAthleteId.value
        return when (val outcome = session.writes.runExclusive(athleteId) { createExclusive(plan, mode, replaceConfirmed, athleteId) }) {
            is Exclusive.Ran -> outcome.value
            Exclusive.Busy -> CreateResult.Busy
        }
    }

    private suspend fun createExclusive(
        plan: GeneratedPlan,
        mode: CreateMode,
        replaceConfirmed: Boolean,
        athleteId: String,
    ): CreateResult {
        val spec = plan.spec
        if (session.ownerFolders().any { it.name == spec.name }) return CreateResult.FolderExists(spec.name)
        val planDto = session.trainingPlan()
        val today = session.today(planDto)
        val applying = mode == CreateMode.CREATE_AND_APPLY
        if (applying && !replaceConfirmed) replaceInfo(planDto, today)?.let { return CreateResult.NeedsReplaceConfirmation(it) }
        if (spec.startDate < today || plan.workouts.any { it.date < today }) {
            return CreateResult.Failure(PREFLIGHT_CALL, null, emptyList(), "plan contains dates before today")
        }

        val ownerId = session.ownerId
        var createdFolderId: Long? = null
        val workoutIds = mutableListOf<Long>()
        var call = "POST /athlete/$ownerId/folders"
        val folderId =
            try {
                val folderBody = FolderCreateDto(name = spec.name, startDateLocal = "${spec.startDate}T00:00:00")
                val id = session.client.createFolder(ownerId, folderBody).id
                createdFolderId = id
                for (workout in plan.workouts.sortedBy { it.day }) {
                    call = "POST /athlete/$ownerId/workouts (day ${workout.day})"
                    val body = WorkoutCreateDto(folderId = id, day = workout.day, name = workout.name, description = workout.description)
                    workoutIds += session.client.createWorkout(ownerId, body).id
                }
                if (applying) {
                    call = "PUT /athlete/$athleteId/training-plan"
                    session.client.applyTrainingPlan(athleteId, id, spec.startDate)
                }
                id
            } catch (e: IntervalsApiException) {
                return failure(call, createdFolderId, workoutIds, e)
            } catch (e: IllegalArgumentException) {
                return failure(call, createdFolderId, workoutIds, e)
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
            )
        withContext(session.services.ioDispatcher) {
            session.services.prefs.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
        }
        val report =
            verifier.run(
                folderId,
                plan.workouts.size,
                spec.method,
                spec.startDate,
                spec.raceDate,
                spec.anchorVdot,
                VerificationScope.AfterCreate,
            )
        val written =
            listOf(WrittenObject(WrittenObject.FOLDER, folderId.toString())) +
                workoutIds.map { WrittenObject(WrittenObject.WORKOUT, it.toString()) } +
                listOfNotNull(WrittenObject(WrittenObject.TRAINING_PLAN, athleteId).takeIf { applying })
        return CreateResult.Success(folderId, workoutIds.toList(), applying, written, report)
    }

    /** A stopped write sequence; the message lists what was created before [call] failed (AC 93). */
    private fun failure(
        call: String,
        folderId: Long?,
        workoutIds: List<Long>,
        e: Exception,
    ): CreateResult.Failure {
        val created =
            when {
                folderId == null -> "Nothing was created."
                workoutIds.isEmpty() -> "Created folder $folderId. $PARTIAL_FOLDER_NOTICE"
                else -> "Created folder $folderId and workouts ${workoutIds.joinToString(", ")}. $PARTIAL_FOLDER_NOTICE"
            }
        return CreateResult.Failure(call, folderId, workoutIds.toList(), "$call failed (${e.message}). $created")
    }

    /** The selected athlete's applied plan in [dto], or null when none is applied; [today] is in the athlete's timezone. */
    private suspend fun replaceInfo(
        dto: TrainingPlanDto,
        today: LocalDate,
    ): ReplaceInfo? {
        val planId = dto.trainingPlanId ?: return null
        val futureCount =
            session.events(today, today.plusDays(FUTURE_EVENT_DAYS)).count {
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
