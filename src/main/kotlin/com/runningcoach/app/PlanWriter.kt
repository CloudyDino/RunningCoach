package com.runningcoach.app

import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VerificationReport
import com.runningcoach.domain.VerificationScope
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Whether a new plan is only written to the owner's library or also applied to the selected athlete's calendar. */
enum class CreateMode { CREATE_ONLY, CREATE_AND_APPLY }

/**
 * The plan applying a new one would replace, and how many of its planned workouts, dated [deleteFrom] or later, the
 * replace deletes from the calendar (AC 89, 91): from today, or from tomorrow when the athlete has already run today and
 * has a workout of it planned today, which then stays (REQUEST 14). [deleteFrom] is null, and nothing is counted or
 * deleted, when the athlete's time zone is unknown.
 */
data class ReplaceInfo(
    val currentPlanId: Long,
    val currentPlanName: String,
    val futureWorkoutEventCount: Int,
    val deleteFrom: LocalDate?,
)

/**
 * One replace prompt as it was raised: the applied plan [planId] it named and the workout events [eventIds] it counted
 * for deleting. Confirming that prompt passes it back to [PlanWriter.write], so the replace deletes only what this
 * prompt announced, whatever other prompts were raised for the athlete since.
 */
class ReplaceToken internal constructor(
    val planId: Long,
    eventIds: Collection<Long>,
) {
    val eventIds: Set<Long> = Collections.unmodifiableSet(LinkedHashSet(eventIds))
}

sealed interface CreateResult {
    /**
     * Every write succeeded; [report] verifies the folder read back afterwards (AC 92). [deleteFailure] says how many of
     * the replaced plan's workouts were left on the calendar when deleting them failed.
     */
    data class Success(
        val folderId: Long,
        val workoutIds: List<Long>,
        val applied: Boolean,
        val report: VerificationReport,
        val deleteFailure: String? = null,
    ) : CreateResult

    /**
     * Applying needs the user's go-ahead to replace [info]'s plan; nothing was written (AC 89). Confirming it means
     * writing again with [token].
     */
    data class NeedsReplaceConfirmation(
        val info: ReplaceInfo,
        val token: ReplaceToken,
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

/**
 * A plan folder to write: its [name], Monday [folderStart] and requested [startDate], its [workouts], the [method] and
 * [raceDate] it is verified against, and the [record] stored for it once created, given its folder id. A generated plan
 * ([of]), a plan revised from the applied one (SPEC AC 69) and a realigned plan are each written as one. A folder that
 * [revises] a plan is written only while that plan is applied, in its place once the user confirmed replacing it.
 * [preflight] runs first under the athlete's write lock: a message it returns refuses the write with it.
 */
data class FolderToWrite(
    val name: String,
    val folderStart: LocalDate,
    val startDate: LocalDate,
    val workouts: List<FolderWorkout>,
    val method: TrainingMethod,
    val raceDate: LocalDate?,
    val record: (folderId: Long) -> PlanRecord,
    val revises: Long? = null,
    val preflight: (suspend () -> String?)? = null,
) {
    companion object {
        /** [plan] as a folder to write, named, dated and verified as its spec says, storing [record] once created. */
        fun of(
            plan: GeneratedPlan,
            record: (folderId: Long) -> PlanRecord,
        ): FolderToWrite {
            val spec = plan.spec
            return FolderToWrite(
                name = spec.name,
                folderStart = spec.folderStart,
                startDate = spec.startDate,
                workouts = plan.workouts.map { FolderWorkout(it.day, it.date, it.name, it.description) },
                method = spec.method,
                raceDate = spec.raceDate,
                record = record,
            )
        }

        /**
         * The workouts [plan] holds as a folder to write, a realigned plan's shifted workouts (SPEC AC 146): from its folder's
         * Monday, requested from its requested start, verified against [raceDate], storing [record] once created.
         */
        fun of(
            plan: AnalysedPlan,
            raceDate: LocalDate?,
            record: (folderId: Long) -> PlanRecord,
        ): FolderToWrite =
            FolderToWrite(
                name = plan.folder.name,
                folderStart = checkNotNull(plan.folder.startDate) { "A plan to write starts on a Monday" },
                startDate = checkNotNull(plan.requestedStartDate) { "A plan to write has its requested start" },
                workouts = plan.workouts.map { FolderWorkout(it.workout.day, it.date, it.workout.name, it.workout.description.orEmpty()) },
                method = plan.method,
                raceDate = raceDate,
                record = record,
            )
    }
}

/**
 * Writes plan folders to intervals.icu: a folder and its workouts under the owner, optionally applied to an athlete, with
 * the folder's record stored and the folder verified once read back.
 */
class PlanWriter(
    private val session: AthleteSession,
    private val verifier: VerificationRunner,
) {
    /**
     * Each athlete's last replace prompt, for a caller confirming without its [ReplaceToken]: a bare `replaceConfirmed`
     * confirms only its plan, and a replace deletes only its events. A caller holding the token confirms that prompt
     * alone, whatever was prompted since.
     */
    private val prompts = ConcurrentHashMap<String, ReplaceToken>()

    /**
     * Writes the generated [plan] for [athleteId] (by default the athlete selected now) as [write] does, its record
     * [DtoMapping.planRecord]'s: the plan's own start date, the ceiling it was built under (SPEC AC 147) and its intent
     * (AC 185). The plan's optional race goal is kept in its record only (SPEC AC 83).
     */
    suspend fun create(
        plan: GeneratedPlan,
        mode: CreateMode,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
        athleteId: String = session.selectedAthleteId.value,
        token: ReplaceToken? = null,
    ): CreateResult =
        write(
            FolderToWrite.of(plan) {
                DtoMapping.planRecord(plan, it, session.ownerId, athleteId)
            },
            mode,
            replaceConfirmed,
            confirmedPlanId,
            athleteId,
            token,
        )

    /**
     * Writes [folder] for [athleteId] (by default the athlete selected now) under that athlete's write lock: the folder
     * at its Monday folder start, then its workouts in ascending day order, then in [CreateMode.CREATE_AND_APPLY] the
     * apply PUT from that Monday; then persists its record and verifies the folder read back. Nothing is sent when the
     * workouts' days do not match their dates from that Monday, and nothing is written when the folder name is taken,
     * when the folder has a date before today, or when applying would replace a plan that was not confirmed: [token],
     * the [CreateResult.NeedsReplaceConfirmation] the user confirmed, covers only the applied plan it named; without it
     * [replaceConfirmed] covers only the applied plan [confirmedPlanId], by default the one the last prompt for
     * [athleteId] named, and any other applied plan is prompted for again. The first failed write stops the sequence.
     * Once a confirmed replace is applied, the replaced plan's workout events that the confirmed prompt (the [token], or
     * else the last prompt when it named that plan) announced and that are still dated today or later are deleted,
     * today's kept once the athlete has run today (REQUEST 14), stopping at the first failed delete
     * ([CreateResult.Success.deleteFailure]); nothing else is ever removed from intervals.icu, and no workout or folder
     * that exists is written to (SPEC AC 71). A folder that [FolderToWrite.revises] a plan is refused unless that plan is
     * the one applied, and always raises the replace prompt first; its [FolderToWrite.preflight] runs before anything
     * else under the lock, and one holding a day before today, or holding today once the athlete has run today, is refused
     * with [RevisionService.NEW_DAY] (SPEC AC 225, REQUEST 14). That today, in the athlete's own time zone, and today's run
     * are read just before the first write and again just before the apply PUT; refused there, or when the zone is unknown
     * or the runs can't be read, the revision is not applied and its created folder stays unapplied ([UNAPPLIED_NOTICE]).
     */
    suspend fun write(
        folder: FolderToWrite,
        mode: CreateMode,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
        athleteId: String = session.selectedAthleteId.value,
        token: ReplaceToken? = null,
    ): CreateResult {
        val confirmed = token ?: if (replaceConfirmed) lastPrompt(athleteId, confirmedPlanId) else null
        return session.writes.runOrBusy(athleteId, CreateResult.Busy) { createExclusive(folder, mode, confirmed, athleteId) }
    }

    /**
     * What a confirmation without its token confirms for [athleteId]: the last prompt, when it named [confirmedPlanId]
     * or none was given; else [confirmedPlanId] with no event counted, so nothing is deleted.
     */
    private fun lastPrompt(
        athleteId: String,
        confirmedPlanId: Long?,
    ): ReplaceToken? {
        val last = prompts[athleteId]
        return if (confirmedPlanId == null || last?.planId == confirmedPlanId) last else ReplaceToken(confirmedPlanId, emptySet())
    }

    /**
     * Runs [folder]'s preflight, then [createUnderNameLock] holding the owner's folder-name lock until its folder POST
     * ends (or it returns).
     */
    private suspend fun createExclusive(
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
    ): CreateResult {
        folder.preflight?.invoke()?.let { return CreateResult.Failure(PREFLIGHT_CALL, it) }
        val names = session.ownerFolderNames
        var held = true
        names.lock()
        try {
            return createUnderNameLock(folder, mode, confirmed, athleteId) {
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
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
        releaseNameLock: () -> Unit,
    ): CreateResult {
        val folderStart = folder.folderStart
        // `R/AGENTS.md` §7: intervals.icu dates each workout as the Monday folder start + day, so they must not drift apart.
        if (folder.workouts.any { folderStart.plusDays(it.day.toLong()) != it.date }) {
            return CreateResult.Failure(PREFLIGHT_CALL, "workout days do not match their dates from folder Monday $folderStart")
        }
        if (session.ownerFolders().any { it.name == folder.name }) return CreateResult.FolderExists(folder.name)
        val planDto = session.trainingPlan(athleteId)
        val today = session.today(planDto)
        val applying = mode == CreateMode.CREATE_AND_APPLY
        val applied = planDto.trainingPlanId
        // A revision replaces the plan it revises and no other, so that plan must still be the athlete's applied one.
        if (folder.revises != null && applied != folder.revises) return CreateResult.Failure(PREFLIGHT_CALL, NOT_APPLIED)
        if (applying && applied != null && applied != confirmed?.planId) {
            // What is deleted is judged in the athlete's own zone only; without it nothing is counted or deleted.
            val replaced = session.athleteToday(planDto)?.let { replacedWorkouts(athleteId, applied, it) }
            val events = replaced?.events.orEmpty()
            val token = ReplaceToken(applied, events.map { it.id })
            prompts[athleteId] = token
            val name = planDto.trainingPlan?.name ?: "plan $applied"
            return CreateResult.NeedsReplaceConfirmation(ReplaceInfo(applied, name, events.size, replaced?.from), token)
        }
        // So a revision is only ever written once the user confirmed it in place of that plan (SPEC AC 69).
        check(folder.revises == null || (applying && confirmed?.planId == folder.revises)) { "A revision is written only once confirmed" }
        if (folder.startDate < today || folder.workouts.any { it.date < today }) {
            // A revision was built for a day that has passed since, so it is proposed again (SPEC AC 225).
            return CreateResult.Failure(PREFLIGHT_CALL, if (folder.revises != null) RevisionService.NEW_DAY else PAST_DATES)
        }
        // Midnight may have passed since the revision was built, so today is read again just before the first write; a
        // revision holding today is refused, too, once the athlete has run today (REQUEST 14).
        if (folder.revises != null) revisionDayRefusal(folder, planDto, athleteId)?.let { return CreateResult.Failure(PREFLIGHT_CALL, it) }

        val ownerId = session.ownerId
        var createdFolderId: Long? = null
        val workoutIds = mutableListOf<Long>()
        var call = "POST /athlete/$ownerId/folders"
        var callWrites = true
        val folderId =
            try {
                val folderBody = FolderCreateDto(name = folder.name, startDateLocal = "${folderStart}T00:00:00")
                val id = session.client.createFolder(ownerId, folderBody).id
                releaseNameLock()
                createdFolderId = id
                for (workout in folder.workouts.sortedBy { it.day }) {
                    call = "POST /athlete/$ownerId/workouts (day ${workout.day})"
                    val body = WorkoutCreateDto(folderId = id, day = workout.day, name = workout.name, description = workout.description)
                    workoutIds += session.client.createWorkout(ownerId, body).id
                }
                if (applying) {
                    // Another client may have applied a plan during the POSTs; never replace one the user did not confirm.
                    call = "GET /athlete/$athleteId/training-plan"
                    callWrites = false
                    val currentDto = session.trainingPlan(athleteId)
                    val current = currentDto.trainingPlanId
                    call = "PUT /athlete/$athleteId/training-plan"
                    callWrites = true
                    if (current != planDto.trainingPlanId) {
                        val changed = "the applied plan changed from ${planDto.trainingPlanId ?: "none"} to ${current ?: "none"}"
                        return failure(call, id, workoutIds, "was not sent ($changed)")
                    }
                    // The POSTs take time: midnight, or today's run, may have come since the check before them (REQUEST 14).
                    if (folder.revises != null) {
                        val refusal =
                            try {
                                revisionDayRefusal(folder, currentDto, athleteId)
                            } catch (e: IntervalsApiException) {
                                "today's run couldn't be checked (${e.message})"
                            }
                        if (refusal != null) return unapplied(call, id, workoutIds, refusal)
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

        val record = folder.record(folderId)
        withContext(session.services.ioDispatcher) {
            session.services.prefs.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
        }
        val deleteFailure = if (applying && applied != null) deleteReplaced(athleteId, applied, planDto, confirmed) else null
        val report =
            verifier.run(
                folderId,
                folder.workouts.size,
                folder.method,
                folder.raceDate,
                VerificationScope.AfterCreate,
                athleteId,
            )
        return CreateResult.Success(folderId, workoutIds.toList(), applying, report, deleteFailure)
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

    /**
     * Why the revision [folder] may not be applied for [athleteId] now, or null: [RevisionService.NEW_DAY] when it holds a
     * day before their first changeable day, today in their own time zone as [plan] gives it, or tomorrow once they have
     * a run dated today and it holds today (REQUEST 14); [REVISION_TIMEZONE_UNKNOWN] when that zone is missing or invalid,
     * so today can't be told. Today's runs are read only when it holds today; a failed read throws.
     */
    private suspend fun revisionDayRefusal(
        folder: FolderToWrite,
        plan: TrainingPlanDto,
        athleteId: String,
    ): String? {
        val today = session.athleteToday(plan) ?: return REVISION_TIMEZONE_UNKNOWN
        val holdsToday = folder.startDate <= today || folder.workouts.any { it.date <= today }
        val first = if (holdsToday) session.firstChangeableDay(today, athleteId) else today
        return RevisionService.NEW_DAY.takeIf { folder.startDate < first || folder.workouts.any { it.date < first } }
    }

    /**
     * A revision refused for [reason] once its folder [folderId] and [workoutIds] were created, with [call], the apply,
     * not sent: the folder stays in the library unapplied, which changes nothing on the calendar.
     */
    private fun unapplied(
        call: String,
        folderId: Long,
        workoutIds: List<Long>,
        reason: String,
    ): CreateResult.Failure {
        val created = if (workoutIds.isEmpty()) "folder $folderId" else "folder $folderId and workouts ${workoutIds.joinToString(", ")}"
        return CreateResult.Failure(call, "$reason. Created $created; $UNAPPLIED_NOTICE")
    }

    /** The planned workouts replacing a plan deletes, [events], dated [from] or later. */
    private class Replaced(
        val from: LocalDate,
        val events: List<CalendarEvent>,
    )

    /**
     * [athleteId]'s planned workouts applied from the plan [planId] and dated [today] or later, in the athlete's own
     * timezone: what replacing that plan deletes (REQUEST 13, 14). A workout planned today stays once the athlete has a
     * run dated today, so they are counted from tomorrow then; their runs are read only when one is planned today. Races,
     * notes, sick, injured and holiday days, other plans' workouts and anything before today are never among them, and
     * completed activities are not calendar events.
     */
    private suspend fun replacedWorkouts(
        athleteId: String,
        planId: Long,
        today: LocalDate,
    ): Replaced {
        val events =
            session.futureEvents(today, athleteId).filter {
                it.category == CalendarEvent.WORKOUT && it.planFolderId == planId && it.date >= today
            }
        val from = if (events.any { it.date == today }) session.firstChangeableDay(today, athleteId) else today
        return Replaced(from, events.filter { it.date >= from })
    }

    /**
     * Deletes, once [athleteId]'s confirmed replace of the plan [planId] is applied, its workouts that the [confirmed]
     * prompt announced and that are still [replacedWorkouts] of it as read now, stopping at the first failed delete;
     * returns how many were left then, or null. Without the athlete's own time zone nothing is deleted
     * ([TIMEZONE_UNKNOWN]). The athlete's last prompt is spent, whichever plan it named.
     */
    private suspend fun deleteReplaced(
        athleteId: String,
        planId: Long,
        planDto: TrainingPlanDto,
        confirmed: ReplaceToken?,
    ): String? {
        prompts.remove(athleteId)
        val announced = confirmed?.eventIds.orEmpty()
        val today = session.athleteToday(planDto) ?: return TIMEZONE_UNKNOWN
        if (announced.isEmpty()) return null
        val doomed =
            try {
                replacedWorkouts(athleteId, planId, today).events.map { it.id }.filter { it in announced }
            } catch (e: IntervalsApiException) {
                return notDeleted(announced.size, announced.size)
            }
        doomed.forEachIndexed { i, id ->
            try {
                session.client.deleteEvent(athleteId, id)
            } catch (e: IntervalsApiException) {
                return notDeleted(doomed.size - i, doomed.size)
            }
        }
        return null
    }

    companion object {
        /** [CreateResult.Failure.failedCall] when the plan was rejected before any write. */
        const val PREFLIGHT_CALL = "preflight"

        /** [CreateResult.Failure.message] for a new plan holding a date before today (AC 104); only today or later is written. */
        const val PAST_DATES = "plan contains dates before today"

        /** [CreateResult.Failure.message] when a revised plan's original is not the athlete's applied plan (SPEC AC 61, 69). */
        const val NOT_APPLIED = "the plan is not the athlete's applied plan, so it is not revised; analyse the applied plan"

        /** [CreateResult.Success.deleteFailure] when the athlete's time zone is missing or invalid, so nothing was deleted. */
        const val TIMEZONE_UNKNOWN =
            "Old workouts weren't deleted because the athlete's time zone is unknown; remove them in intervals.icu."

        /**
         * [CreateResult.Failure.message] for a revision when the athlete's time zone is missing or invalid, so their today,
         * which decides what the revision may hold, can't be told; nothing is applied.
         */
        const val REVISION_TIMEZONE_UNKNOWN =
            "the athlete's time zone is unknown, so today can't be checked and the revised plan was not applied; set it in intervals.icu"

        /** The end of a failure message for a revision whose created folder was not applied. */
        const val UNAPPLIED_NOTICE =
            "it was not applied, so the calendar is unchanged and the folder is harmless; remove it in intervals.icu if you like."

        /** The last sentence of a failure message once a folder was created (AC 93). */
        const val PARTIAL_FOLDER_NOTICE = "The partial folder remains in intervals.icu."

        /** [CreateResult.Success.deleteFailure]: [left] of the replaced plan's [total] workouts to delete are still there. */
        fun notDeleted(
            left: Int,
            total: Int,
        ) = "$left of $total old workouts couldn't be deleted; remove them in intervals.icu."
    }
}
