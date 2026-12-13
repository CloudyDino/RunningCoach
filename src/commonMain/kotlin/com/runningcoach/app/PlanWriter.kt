package com.runningcoach.app

import com.runningcoach.data.FolderCreateDto
import com.runningcoach.data.IntervalsApiException
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.TrainingPlanDto
import com.runningcoach.data.WorkoutCreateDto
import com.runningcoach.data.loadScoped
import com.runningcoach.data.updateScoped
import com.runningcoach.domain.CalendarEvent
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.VerificationScope
import com.runningcoach.domain.methodFor
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlin.math.roundToInt

/**
 * Writes plan folders to intervals.icu: a folder and its workouts under the owner, optionally applied to an athlete, with
 * the folder's record stored and the folder verified once read back.
 */
class PlanWriter internal constructor(
    private val session: PlanWriteSession,
    private val verifier: VerificationRunner,
    private val recovery: PlanWriteRecovery?,
    private val matching: PlanWriteMatching,
) {
    constructor(
        session: PlanWriteSession,
        verifier: VerificationRunner,
        recovery: PlanWriteRecovery? = defaultPlanWriteRecovery(),
    ) : this(session, verifier, recovery, SafePlanWriteMatching)

    /**
     * Writes the generated [plan] for [athleteId] (by default the athlete selected now) as [write] does, its record
     * [DtoMapping.planRecord]'s: the plan's own start date, the ceiling it was built under (SPEC AC 147) and its intent
     * (AC 185). The plan's optional race goal is kept in its record and shared plan details, not its workouts.
     */
    suspend fun create(
        plan: GeneratedPlan,
        mode: CreateMode,
        athleteId: String = session.selectedAthleteId.value,
        token: ReplaceToken? = null,
        carryCeilingFrom: PlanRecord? = null,
        startingFitness: Double? = null,
        startingFatigue: Double? = null,
    ): CreateResult =
        write(
            FolderToWrite.of(
                plan,
                startingCtl = startingFitness?.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt(),
                startingAtl = startingFatigue?.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt(),
            ) {
                val source =
                    carryCeilingFrom?.takeIf {
                        it.ownerId == session.analysisOwnerId && it.athleteId == athleteId && !it.external
                    }
                DtoMapping
                    .planRecord(plan, it, session.analysisOwnerId, athleteId)
                    .copy(
                        volumeCeilingMeters = source?.volumeCeilingMeters,
                        volumeCeilingSeconds = source?.volumeCeilingSeconds,
                        volumeCeilingMetersConfigured = source?.volumeCeilingMetersConfigured == true,
                        volumeCeilingSecondsConfigured = source?.volumeCeilingSecondsConfigured == true,
                    )
            },
            mode,
            athleteId,
            token,
        )

    /**
     * Writes [folder] for [athleteId] (by default the athlete selected now) under that athlete's write lock: the folder
     * at its Monday folder start, then its workouts in ascending day order, then in [CreateMode.CREATE_AND_APPLY] the
     * apply PUT from that Monday; then persists its record and verifies the folder read back. Nothing is sent when the
     * workouts' days do not match their dates from that Monday, and nothing is written when the folder name is taken,
     * when the folder has a date before today, or when applying would replace a plan that was not confirmed: [token],
     * that of the [CreateResult.NeedsReplaceConfirmation] the user confirmed, covers only the applied plan it named, and
     * any other applied plan is prompted for again. The first failed write stops the sequence. Once a confirmed replace
     * is applied, the replaced plan's workout events the [token]'s prompt announced and dated at or after the Monday on
     * or before the new start (or the first changeable day when later) are deleted (REQUEST 14), stopping at the first failed delete
     * ([CreateResult.Success.deleteFailure]); nothing else is ever removed from intervals.icu, and no workout or folder
     * that exists is written to (SPEC AC 71). A folder that [FolderToWrite.revises] a plan is refused unless that plan is
     * the one applied, and always raises the replace prompt first; its [token] stands only while the workouts it counted
     * are exactly those the replace deletes as read now, else the prompt is raised again with those. Its
     * [FolderToWrite.preflight] runs before anything
     * else under the lock, and one holding a day before today, or holding today once the athlete has run today, is refused
     * with [REVISION_NEW_DAY] (SPEC AC 225, REQUEST 14). That today, in the athlete's own time zone, and today's run
     * are read just before the first write and again just before the apply PUT; refused there, or when the zone is unknown
     * or the runs can't be read, the revision is not applied and its created folder stays unapplied ([UNAPPLIED_NOTICE]).
     *
     * With a [recovery] (the browser), the same checks and requests are made, but each step is recorded first so an
     * interrupted write is finished by [resume] rather than sent again, and a write whose last request is unresolved
     * fails with [CreateResult.Failure.pendingWriteId], replaced events left to remove included (docs/DOMAIN.md, "Plan
     * writes in the browser").
     */
    suspend fun write(
        folder: FolderToWrite,
        mode: CreateMode,
        athleteId: String = session.selectedAthleteId.value,
        token: ReplaceToken? = null,
        selectionEpoch: Long? = null,
    ): CreateResult = writeAtSelection(folder, mode, athleteId, token, selectionEpoch)

    private suspend fun writeAtSelection(
        folder: FolderToWrite,
        mode: CreateMode,
        athleteId: String,
        token: ReplaceToken?,
        selectionEpoch: Long?,
    ): CreateResult {
        if (!selectionHolds(athleteId, selectionEpoch)) return CreateResult.Failure(PREFLIGHT_CALL, OTHER_SELECTED_ATHLETE)
        return session.writes.runOrBusy(athleteId, CreateResult.Busy) {
            if (!selectionHolds(athleteId, selectionEpoch)) {
                return@runOrBusy CreateResult.Failure(PREFLIGHT_CALL, OTHER_SELECTED_ATHLETE)
            }
            val recovery = recovery
            if (recovery == null) {
                createExclusive(folder, mode, token, athleteId, selectionEpoch) { ready, release ->
                    send(folder, ready, token, athleteId, release)
                }
            } else {
                writeRecoverable(recovery, folder, mode, token, athleteId, selectionEpoch)
            }
        }
    }

    private fun selectionHolds(
        athleteId: String,
        selectionEpoch: Long?,
    ): Boolean = selectionEpoch == null || (session.selectedAthleteId.value == athleteId && session.selectionEpoch == selectionEpoch)

    /**
     * The plan writes left unfinished in this browser, optionally filtered by [athleteId] (empty on desktop).
     * Throws [PlanWriteRecoveryException] when browser safety history can't be read.
     */
    suspend fun pendingWrites(athleteId: String? = null): List<PendingPlanWrite> =
        recovery?.pending()?.filter { athleteId == null || it.athleteId == athleteId }.orEmpty()

    /**
     * Finishes the unfinished plan write [id], whichever athlete it is for, under that athlete's write lock: fresh reads
     * first establish whether its last request landed, and then only the steps not yet done are sent. A request not
     * found stays unresolved, nothing more is sent and its [CreateResult.Failure.pendingWriteId] remains, as the first
     * may still arrive; only once the user has checked intervals.icu may [retryUnresolved] send it again, accepting that
     * the first could still arrive later and duplicate it. A write that never sent anything is cleared instead.
     */
    suspend fun resume(
        id: String,
        retryUnresolved: Boolean = false,
    ): CreateResult {
        val recovery = recovery ?: return CreateResult.Failure(PREFLIGHT_CALL, NOT_PENDING)
        val athleteId =
            try {
                pendingWrite(recovery, id)?.athleteId
            } catch (e: PlanWriteRecoveryException) {
                return CreateResult.Failure(PREFLIGHT_CALL, e.message.orEmpty())
            } ?: return CreateResult.Failure(PREFLIGHT_CALL, NOT_PENDING)
        return session.writes.runOrBusy(athleteId, CreateResult.Busy) {
            val pending =
                try {
                    pendingWrite(recovery, id)
                } catch (e: PlanWriteRecoveryException) {
                    return@runOrBusy CreateResult.Failure(PREFLIGHT_CALL, e.message.orEmpty())
                } ?: return@runOrBusy CreateResult.Failure(PREFLIGHT_CALL, NOT_PENDING)
            Progress(recovery, pending).resume(retryUnresolved)
        }
    }

    /**
     * Releases the unfinished plan write [id] without sending anything, under its athlete's write lock, only once the
     * user has checked intervals.icu: whatever it created stays there, and its last request may still arrive. A folder
     * already holding all its workouts keeps its record first, so a late apply leaves a plan the app knows.
     */
    suspend fun abandon(id: String): PlanAbandonResult {
        val recovery = recovery ?: return PlanAbandonResult.NotPending
        val athleteId =
            try {
                pendingWrite(recovery, id)?.athleteId
            } catch (e: PlanWriteRecoveryException) {
                return PlanAbandonResult.Failure(e.message.orEmpty())
            } ?: return PlanAbandonResult.NotPending
        return session.writes.runOrBusy(athleteId, PlanAbandonResult.Busy) {
            try {
                val pending = pendingWrite(recovery, id) ?: return@runOrBusy PlanAbandonResult.NotPending
                if (pending.folderId != null && pending.workoutIds.size == pending.workouts.size && pending.toRemove == null) {
                    recovery.withPending(pending) { storeRecord(pending) }
                }
                if (!recovery.finish(pending)) return@runOrBusy PlanAbandonResult.Failure(PENDING_CHANGED)
                PlanAbandonResult.Abandoned(abandoned(pending))
            } catch (e: PlanWriteRecoveryException) {
                PlanAbandonResult.Failure(e.message.orEmpty())
            } catch (e: PreferencesException) {
                PlanAbandonResult.Failure("${e.message}; the plan write is still kept.")
            }
        }
    }

    private suspend fun pendingWrite(
        recovery: PlanWriteRecovery,
        id: String,
    ): PendingPlanWrite? = recovery.pending().firstOrNull { it.id == id }

    /**
     * Runs [folder]'s preflight, then [checkBeforeWrites] and, when nothing refuses, [write], holding the owner's
     * folder-name lock until its folder POST ends (when [write] calls its release) or it returns.
     */
    private suspend fun createExclusive(
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
        selectionEpoch: Long?,
        write: suspend (Ready, releaseNameLock: () -> Unit) -> CreateResult,
    ): CreateResult {
        if (!selectionHolds(athleteId, selectionEpoch)) return CreateResult.Failure(PREFLIGHT_CALL, OTHER_SELECTED_ATHLETE)
        folder.preflight?.invoke()?.let { return CreateResult.Failure(PREFLIGHT_CALL, it) }
        val description =
            try {
                sharedDescription(folder.record(PLACEHOLDER_FOLDER), athleteId)
            } catch (e: IllegalArgumentException) {
                return CreateResult.Failure(PREFLIGHT_CALL, "Plan details cannot be saved (${e.message}); nothing was written.")
            }
        try {
            val resources = preferenceReadResources(athleteId, session.analysisOwnerId, folder.revises)
            session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        } catch (e: PreferencesException) {
            return CreateResult.Failure(PREFERENCES_CALL, "${e.message}; nothing was written.")
        }
        val names = session.planOwnerFolderNames
        var held = true
        names.lock()
        try {
            val release = {
                if (held) {
                    held = false
                    names.unlock()
                }
            }
            return when (val checked = checkBeforeWrites(folder, mode, confirmed, athleteId)) {
                is Ready ->
                    if (selectionHolds(athleteId, selectionEpoch)) {
                        write(checked.copy(description = description), release)
                    } else {
                        CreateResult.Failure(PREFLIGHT_CALL, OTHER_SELECTED_ATHLETE)
                    }
                is Refused -> checked.result
            }
        } finally {
            if (held) names.unlock()
        }
    }

    /** What [checkBeforeWrites] decided: the writes may start ([Ready]) or nothing is written ([Refused]). */
    private sealed interface Checked

    /** The writes may start: the athlete's plan as read just before them ([planDto]), and whether this [applying]. */
    private data class Ready(
        val planDto: TrainingPlanDto,
        val applying: Boolean,
        val description: String = "",
    ) : Checked {
        /** The plan applied before the write, which a confirmed apply replaces. */
        val applied: Long? get() = planDto.trainingPlanId
    }

    private class Refused(
        val result: CreateResult,
    ) : Checked

    /**
     * The checks [write] makes before anything is sent, reading the owner's folders, the athlete's plan and, for a
     * replace or revision, what it replaces.
     */
    private suspend fun checkBeforeWrites(
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
    ): Checked {
        val folderStart = folder.folderStart
        // `R/AGENTS.md` §7: intervals.icu dates each workout as the Monday folder start + day, so they must not drift apart.
        if (folder.workouts.any { folderStart.plus(it.day, DateTimeUnit.DAY) != it.date }) {
            return Refused(CreateResult.Failure(PREFLIGHT_CALL, "workout days do not match their dates from folder Monday $folderStart"))
        }
        if (session.ownerFolders().any { it.name == folder.name }) return Refused(CreateResult.FolderExists(folder.name))
        val planDto = session.verificationTrainingPlan(athleteId)
        val today = session.verificationToday(planDto)
        val applying = mode == CreateMode.CREATE_AND_APPLY
        val applied = planDto.trainingPlanId
        // A revision replaces the plan it revises and no other, so that plan must still be the athlete's applied one.
        if (folder.revises != null && applied != folder.revises) return Refused(CreateResult.Failure(PREFLIGHT_CALL, NOT_APPLIED))
        if (applying && applied != null && applied != confirmed?.planId) {
            return try {
                Refused(prompt(athleteId, planDto, applied, folder.startDate))
            } catch (e: PreferencesException) {
                Refused(CreateResult.Failure(PREFERENCES_CALL, "${e.message}; nothing was written."))
            }
        }
        // So a revision is only ever written once the user confirmed it in place of that plan (SPEC AC 69).
        check(folder.revises == null || (applying && confirmed?.planId == folder.revises)) { "A revision is written only once confirmed" }
        if (folder.startDate < today || folder.workouts.any { it.date < today }) {
            // A revision was built for a day that has passed since, so it is proposed again (SPEC AC 225).
            return Refused(if (folder.revises != null) newDayFailure(PREFLIGHT_CALL) else CreateResult.Failure(PREFLIGHT_CALL, PAST_DATES))
        }
        // Midnight may have passed since the revision was built, so today is read again just before the first write; a
        // revision holding today is refused, too, once the athlete has run today (REQUEST 14).
        if (folder.revises != null) {
            revisionDayRefusal(folder.startDate, folder.workouts.map { it.date }, planDto, athleteId)?.let {
                return Refused(CreateResult.Failure(PREFLIGHT_CALL, it.message, it.newDay))
            }
            // Its token was read when its card was shown, so it covers only the same workouts as read now.
            val fresh =
                try {
                    prompt(athleteId, planDto, checkNotNull(confirmed).planId, folder.startDate)
                } catch (e: PreferencesException) {
                    return Refused(CreateResult.Failure(PREFERENCES_CALL, "${e.message}; nothing was written."))
                }
            if (fresh.token.eventIds != confirmed.eventIds || fresh.token.replacementStartDate != confirmed.replacementStartDate) {
                return Refused(fresh)
            }
        }
        return Ready(planDto, applying)
    }

    /** Desktop's write sequence for [folder], once [checkBeforeWrites] found it [ready]. */
    private suspend fun send(
        folder: FolderToWrite,
        ready: Ready,
        confirmed: ReplaceToken?,
        athleteId: String,
        releaseNameLock: () -> Unit,
    ): CreateResult {
        val folderStart = folder.folderStart
        val planDto = ready.planDto
        val applying = ready.applying
        val applied = ready.applied
        val ownerId = session.analysisOwnerId
        var createdFolderId: Long? = null
        val workoutIds = mutableListOf<Long>()
        var call = "POST /athlete/$ownerId/folders"
        var callWrites = true
        val folderId =
            try {
                val folderBody =
                    FolderCreateDto(
                        name = folder.name,
                        startDateLocal = "${folderStart}T00:00:00",
                        description = ready.description,
                        startingCtl = folder.startingCtl,
                        startingAtl = folder.startingAtl,
                    )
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
                    val currentDto = session.verificationTrainingPlan(athleteId)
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
                                revisionDayRefusal(folder.startDate, folder.workouts.map { it.date }, currentDto, athleteId)
                            } catch (e: IntervalsApiException) {
                                DayRefusal("today's run couldn't be checked (${e.message})")
                            }
                        if (refusal != null) return unapplied(call, id, workoutIds, refusal)
                    }
                    session.client.applyTrainingPlan(athleteId, id, folderStart)
                }
                id
            } catch (e: IntervalsApiException) {
                val uncertain = callWrites && (e.writeOutcomeUncertain || e.answeredSuccess || e.cause is IntervalsApiException)
                return failure(call, createdFolderId, workoutIds, "failed (${e.message})", uncertain)
            } catch (e: IllegalArgumentException) {
                return failure(call, createdFolderId, workoutIds, "failed (${e.message})")
            }

        // The workouts were created in day order, so each created id stands for the workout at that place in it.
        val createdIds =
            folder.workouts.indices
                .sortedBy { folder.workouts[it].day }
                .zip(workoutIds)
                .toMap()
        val deviations =
            folder.deviations.map { (i, d) ->
                val targets = d.targets.mapKeys { (id, _) -> createdIds.getValue(folder.deviationSlots.getValue(id)) }
                DtoMapping.acceptedDeviationRecord(d.copy(workoutId = createdIds.getValue(i), targets = targets))
            }
        val record = folder.record(folderId).copy(acceptedDeviations = deviations)
        try {
            session.verificationPreferences.preferencesIo("write") { access ->
                access.update { it.copy(plans = it.plans + (folderId.toString() to record)) }
            }
        } catch (e: PreferencesException) {
            val appliedNotice = if (applying) "; the plan was applied, and the replaced plan's workouts were not deleted" else ""
            return failure(PREFERENCES_CALL, folderId, workoutIds, "failed (${e.message})$appliedNotice")
        }
        val deleteFailure =
            if (applying && applied != null) {
                deleteConfirmed(athleteId, applied, planDto, confirmed)
            } else {
                null
            }
        val report =
            try {
                verifier.run(
                    folderId,
                    folder.workouts.size,
                    folder.method,
                    folder.raceDate,
                    VerificationScope.AfterCreate,
                    athleteId,
                )
            } catch (e: PreferencesException) {
                val appliedNotice = if (applying) "; the plan was applied" else ""
                val deleteNotice = deleteFailure?.let { " $it" }.orEmpty()
                return failure(PREFERENCES_CALL, folderId, workoutIds, "failed to verify (${e.message})$appliedNotice$deleteNotice")
            }
        val savedDescription =
            try {
                session.ownerFolders().firstOrNull { it.id == folderId }?.description
            } catch (e: IntervalsApiException) {
                return failure("GET /athlete/$ownerId/folders", folderId, workoutIds, "failed to verify plan details (${e.message})")
            }
        if (savedDescription != ready.description) {
            return failure("GET /athlete/$ownerId/folders", folderId, workoutIds, "plan details did not read back as sent")
        }
        return CreateResult.Success(folderId, workoutIds.toList(), applying, report, deleteFailure, folder.name)
    }

    private fun sharedDescription(
        record: PlanRecord,
        athleteId: String,
    ): String {
        require(record.ownerId == session.analysisOwnerId && record.athleteId == athleteId) { "Plan owner or athlete does not match" }
        return PlanDetailsBlock.descriptionFor(record, null)
    }

    /**
     * The replace prompt a plan applied for [athleteId] would raise now (AC 89), read without writing: what it replaces
     * of their applied plan and the token a write sends to replace exactly that; null when no plan is applied. A
     * revision's card shows it, and its Apply writes with its token (SPEC AC 69, 146).
     */
    suspend fun replacePrompt(
        athleteId: String,
        replacementStartDate: LocalDate? = null,
    ): CreateResult.NeedsReplaceConfirmation? {
        val planDto = session.verificationTrainingPlan(athleteId)
        return planDto.trainingPlanId?.let { prompt(athleteId, planDto, it, replacementStartDate) }
    }

    /**
     * The replace prompt for [athleteId]'s applied plan [applied], as [planDto] reads it: its name and the workouts at or
     * after [replacementStartDate] (or the first changeable day when absent).
     */
    private suspend fun prompt(
        athleteId: String,
        planDto: TrainingPlanDto,
        applied: Long,
        replacementStartDate: LocalDate? = null,
    ): CreateResult.NeedsReplaceConfirmation {
        // What is deleted is judged in the athlete's own zone only; without it nothing is counted or deleted.
        val replaced =
            session.analysisAthleteToday(planDto)?.let {
                replacedWorkouts(athleteId, applied, it, replacementStartDate)
            }
        val events = replaced?.events.orEmpty()
        val name = planDto.trainingPlan?.name ?: "plan $applied"
        return CreateResult.NeedsReplaceConfirmation(
            ReplaceInfo(name, events.size, replaced?.from),
            ReplaceToken(
                applied,
                events.map { it.id },
                events.associate { it.id to it.date },
                replacementStartDate,
            ),
        )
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
     * Why a revision from [startDate] holding workouts on [dates] may not be applied for [athleteId] now, or null:
     * [REVISION_NEW_DAY] when it holds a day before their first changeable day, today in their own time zone as [plan]
     * gives it, or tomorrow once they have a run dated today and it holds today (REQUEST 14); [REVISION_TIMEZONE_UNKNOWN]
     * when that zone is missing or invalid, so today can't be told. Today's runs are read only when it holds today; a failed read throws.
     */
    private suspend fun revisionDayRefusal(
        startDate: LocalDate,
        dates: List<LocalDate>,
        plan: TrainingPlanDto,
        athleteId: String,
    ): DayRefusal? {
        val today = session.analysisAthleteToday(plan) ?: return DayRefusal(REVISION_TIMEZONE_UNKNOWN)
        val holdsToday = startDate <= today || dates.any { it <= today }
        val first = if (holdsToday) session.planFirstChangeableDay(today, athleteId) else today
        return NEW_DAY_REFUSAL.takeIf {
            startDate < first || dates.any { it < first }
        }
    }

    /** Why a revision may not be applied today: its [message], and whether that is a [newDay] ([CreateResult.Failure.newDay]). */
    private class DayRefusal(
        val message: String,
        val newDay: Boolean = false,
    )

    /**
     * A revision refused for [refusal] once its folder [folderId] and [workoutIds] were created, with [call], the apply,
     * not sent: the folder stays in the library unapplied, which changes nothing on the calendar.
     */
    private fun unapplied(
        call: String,
        folderId: Long,
        workoutIds: List<Long>,
        refusal: DayRefusal,
    ): CreateResult.Failure {
        val created = if (workoutIds.isEmpty()) "folder $folderId" else "folder $folderId and workouts ${workoutIds.joinToString(", ")}"
        return CreateResult.Failure(call, "${refusal.message}. Created $created; $UNAPPLIED_NOTICE", refusal.newDay)
    }

    /** The planned workouts replacing a plan deletes, [events], dated [from] or later. */
    private class Replaced(
        val from: LocalDate,
        val events: List<CalendarEvent>,
    )

    /**
     * [athleteId]'s planned workouts applied from the plan [planId] and dated at or after the later of [today]'s first
     * changeable day and the Monday on or before [replacementStartDate], in the athlete's own timezone: what replacing
     * that plan deletes (REQUEST 13, 14). Workouts before that boundary stay on the calendar. They are its events by their plan link, and those its
     * record maps to its workouts on the athlete's calendar since a move dropped their link, and that are linked to no
     * other folder or workout ([MovedEvents]), each once (move SPEC AC 129, 155). A workout planned today stays once the athlete has a run dated today, so they are counted from tomorrow
     * then; their runs are read only when one is planned today. Races, notes, sick, injured and holiday days, other
     * plans' workouts and anything before today are never among them, and completed activities are not calendar events.
     */
    private suspend fun replacedWorkouts(
        athleteId: String,
        planId: Long,
        today: LocalDate,
        replacementStartDate: LocalDate? = null,
    ): Replaced {
        val future = session.verificationFutureEvents(today, athleteId)
        val resources = preferenceReadResources(athleteId, session.analysisOwnerId, planId)
        val prefs = session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        // A record kept for another account's folder of the same id maps nothing of this one, nor any event linked elsewhere.
        val mapped = MovedEvents.of(prefs.plans[planId.toString()], planId, session.analysisOwnerId, athleteId, future)
        val events =
            future.filter {
                it.category == CalendarEvent.WORKOUT &&
                    (it.planFolderId == planId || it.id in mapped) &&
                    it.date >= today
            }
        val replacementWeekStart = replacementStartDate?.let(::mondayOnOrBefore) ?: today
        val firstChangeable =
            if (replacementWeekStart <= today && events.any { it.date == today }) {
                session.planFirstChangeableDay(today, athleteId)
            } else {
                today
            }
        val from = maxOf(firstChangeable, replacementWeekStart)
        return Replaced(from, events.filter { it.date >= from })
    }

    /**
     * Deletes, once [athleteId]'s confirmed replace of the plan [planId] is applied, its workouts that the [confirmed]
     * prompt announced and that are still [replacedWorkouts] of it as read now, stopping at the first failed delete;
     * returns how many were left then, or null. Without the athlete's own time zone nothing is deleted
     * ([TIMEZONE_UNKNOWN]).
     */
    private suspend fun deleteConfirmed(
        athleteId: String,
        planId: Long,
        planDto: TrainingPlanDto,
        confirmed: ReplaceToken?,
    ): String? {
        val announced = confirmed?.eventIds.orEmpty()
        val today = session.analysisAthleteToday(planDto) ?: return TIMEZONE_UNKNOWN
        if (announced.isEmpty()) return null
        val doomed =
            try {
                replacedWorkouts(athleteId, planId, today, confirmed?.replacementStartDate).events.map { it.id }.filter { it in announced }
            } catch (e: IntervalsApiException) {
                return notDeleted(announced.size, announced.size)
            } catch (e: PreferencesException) {
                return "${notDeleted(announced.size, announced.size)} Safety history could not be read: ${e.message}"
            }
        val failed = deleteReplaced(athleteId, doomed)
        return failed?.let { notDeleted(doomed.size - it, doomed.size) }
    }

    /**
     * Deletes [doomed], replaced workouts' events of [athleteId], each alone by id, in order; returns the index of the
     * first that failed, or null once every one was answered. [before] runs before each request and stops the deletions
     * when it returns false.
     */
    private suspend fun deleteReplaced(
        athleteId: String,
        doomed: List<Long>,
        before: suspend (Long) -> Boolean = { true },
    ): Int? {
        doomed.forEachIndexed { i, id ->
            if (!before(id)) return i
            try {
                session.client.deleteEvent(athleteId, id)
            } catch (e: IntervalsApiException) {
                return i
            }
        }
        return null
    }

    /**
     * The browser's write of [folder]: refused while an earlier plan write of [athleteId] or of the same folder name is
     * unfinished; otherwise its reservation and intent are saved before anything is read for it, the same checks as
     * desktop's run, and only then is anything sent, by [Progress]. Nothing sent, the intent is released.
     */
    private suspend fun writeRecoverable(
        recovery: PlanWriteRecovery,
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
        selectionEpoch: Long?,
    ): CreateResult {
        val begun =
            try {
                // Under the write lock no other write is running, so an intent that sent nothing can't send anything.
                val earlier = recovery.pending().filter { !it.neverSent || !recovery.finish(it) }
                earlier.firstOrNull { it.athleteId == athleteId || it.folderName == folder.name }?.let {
                    return CreateResult.Failure(PREFLIGHT_CALL, PENDING_WRITE, pendingWriteId = it.id)
                }
                val draft = draft(folder, mode, confirmed, athleteId) ?: return CreateResult.Failure(PREFLIGHT_CALL, NOT_RECOVERABLE)
                recovery.begin(draft) ?: return CreateResult.Failure(PREFLIGHT_CALL, RESERVED)
            } catch (e: PlanWriteRecoveryException) {
                return CreateResult.Failure(PREFLIGHT_CALL, e.message.orEmpty())
            }
        var started = false
        try {
            return recovery.withPending(begun) {
                createExclusive(folder, mode, confirmed, athleteId, selectionEpoch) { ready, release ->
                    started = true
                    val first = begun.copy(replacesApplied = ready.applying && ready.applied != null)
                    Progress(recovery, begun, selectionEpoch).start(first, release)
                }
            }
        } finally {
            if (!started) finishQuietly(recovery, begun)
        }
    }

    /**
     * [folder] as a [PendingPlanWrite] that can be finished without it, or null when it can't be: its record must
     * depend on the folder id alone, and its method must be one [methodFor] gives back.
     */
    private fun draft(
        folder: FolderToWrite,
        mode: CreateMode,
        confirmed: ReplaceToken?,
        athleteId: String,
    ): PendingPlanWrite? =
        try {
            val template = folder.record(PLACEHOLDER_FOLDER)
            val portable =
                folder.method == methodFor(folder.method.id) &&
                    folder.record(PLACEHOLDER_FOLDER + 1) == template.copy(folderId = PLACEHOLDER_FOLDER + 1)
            // Workouts are sent in day order, so a deviation names each workout by its place in that order.
            val order = folder.workouts.indices.sortedBy { folder.workouts[it].day }
            val position = order.withIndex().associate { (place, index) -> index to place.toLong() }
            val deviations =
                folder.deviations.map { (i, d) ->
                    val targets = d.targets.mapKeys { (id, _) -> position.getValue(folder.deviationSlots.getValue(id)) }
                    DtoMapping.acceptedDeviationRecord(d.copy(workoutId = position.getValue(i), targets = targets))
                }
            val applying = mode == CreateMode.CREATE_AND_APPLY
            PendingPlanWrite(
                id = "",
                athleteId = athleteId,
                ownerId = session.analysisOwnerId,
                folderName = folder.name,
                folderStart = folder.folderStart,
                startDate = folder.startDate,
                apply = applying,
                method = folder.method.id,
                raceDate = folder.raceDate,
                revises = folder.revises,
                confirmedPlan = confirmed?.planId?.takeIf { applying },
                confirmedEvents = if (applying) confirmed?.eventIds.orEmpty().sorted() else emptyList(),
                confirmedEventDates = if (applying) confirmed?.eventDates.orEmpty() else emptyMap(),
                replacementStartDate = confirmed?.replacementStartDate?.takeIf { applying },
                workouts = order.map { folder.workouts[it].let { w -> PendingPlanWorkout(w.day, w.name, w.description) } },
                record = template.copy(acceptedDeviations = emptyList()),
                deviations = deviations,
                sharedDescription = sharedDescription(template, athleteId),
                startingCtl = folder.startingCtl,
                startingAtl = folder.startingAtl,
            ).takeIf { portable }
        } catch (e: RuntimeException) {
            // Refused before anything is sent, rather than failing once the folder exists.
            null
        }

    /** [pending]'s record for its created folder, its deviations under the created workouts' ids. */
    private fun recordOf(pending: PendingPlanWrite): PlanRecord {
        val ids = pending.workoutIds
        val deviations =
            pending.deviations.map { d ->
                d.copy(workoutId = ids[d.workoutId.toInt()], targets = d.targets.mapKeys { (place, _) -> ids[place.toInt()] })
            }
        return pending.record.copy(folderId = checkNotNull(pending.folderId), acceptedDeviations = deviations)
    }

    /** Stores [pending]'s record; run in [PlanWriteRecovery.withPending] with its stored state. */
    private suspend fun storeRecord(pending: PendingPlanWrite) {
        val record = recordOf(pending)
        session.verificationPreferences.preferencesIo("write") { access ->
            access.updateScoped(setOf(PreferenceResources.plan(record.folderId.toString()))) {
                it.copy(plans = it.plans + (record.folderId.toString() to record))
            }
        }
    }

    /** What an abandoned [pending] may have left in intervals.icu. */
    private fun abandoned(pending: PendingPlanWrite): String {
        val maybe = if (pending.sent) " Its last request may have taken effect, or may still arrive." else ""
        val partial =
            if (pending.folderId != null && pending.workoutIds.size < pending.workouts.size) {
                " $PARTIAL_FOLDER_NOTICE Its name stays taken until you remove it in intervals.icu."
            } else {
                ""
            }
        // Before the record step nothing was removed, so every workout the prompt counted may remain once applied.
        val applying = pending.applied || (pending.step == PlanWriteStep.APPLY && pending.sent)
        val left =
            pending.toRemove?.count { it !in pending.removed }
                ?: pending.confirmedEvents.size.takeIf { pending.replacesApplied }
                ?: 0
        val old = if (applying && left > 0) " Up to $left old workouts may remain; remove them in intervals.icu." else ""
        return "The plan write was released. ${created(pending)}$maybe$partial$old"
    }

    /** What [pending] has created so far. */
    private fun created(pending: PendingPlanWrite): String {
        val folderId =
            pending.folderId
                ?: return if (pending.sent) "A folder named ${pending.folderName} may have been created." else "Nothing was created."
        val ids = pending.workoutIds
        val made = if (ids.isEmpty()) "Created folder $folderId" else "Created folder $folderId and workouts ${ids.joinToString(", ")}"
        return if (pending.applied) "$made, and applied it." else "$made."
    }

    private suspend fun finishQuietly(
        recovery: PlanWriteRecovery,
        pending: PendingPlanWrite,
    ): Boolean =
        try {
            recovery.finish(pending)
        } catch (e: PlanWriteRecoveryException) {
            false
        }

    /**
     * A browser plan write's requests, each recorded as sent before it goes and its result recorded before the next
     * one, so the write can be finished from fresh reads after a crash. [stored] is the state the journal holds.
     */
    private inner class Progress(
        private val recovery: PlanWriteRecovery,
        private var stored: PendingPlanWrite,
        private val selectionEpoch: Long? = null,
    ) {
        private val athleteId get() = stored.athleteId

        /** Whether the apply about to be sent repeats one whose outcome is unknown, as the user allowed. */
        private var resendingApply = false

        /** Whether the removals left were worked out in this run, as desktop does just before it sends them. */
        private var removalsChecked = false

        /** The removal about to be sent again although its first request may still arrive, as the user allowed. */
        private var resendingRemoval: Long? = null
        private val ownerId get() = stored.ownerId

        /** Sends [first], a write just checked, from its folder on; [releaseNameLock] once its folder POST is answered. */
        suspend fun start(
            first: PendingPlanWrite,
            releaseNameLock: () -> Unit,
        ): CreateResult = advance(first, releaseNameLock)

        /** Finishes [stored] from fresh reads, sending an unresolved request again only when [retry]. */
        suspend fun resume(retry: Boolean): CreateResult {
            if (stored.neverSent) {
                return if (finishQuietly(recovery, stored)) {
                    CreateResult.Failure(PREFLIGHT_CALL, NOTHING_SENT)
                } else {
                    CreateResult.Failure(PREFLIGHT_CALL, NOT_RECORDED, pendingWriteId = stored.id)
                }
            }
            val pending = if (stored.sent) reconcile(stored, retry).let { it as? Found ?: return (it as Stop).result }.pending else stored
            return advance(pending, {})
        }

        private suspend fun advance(
            start: PendingPlanWrite,
            releaseNameLock: () -> Unit,
        ): CreateResult {
            var p = start
            if (p.folderId != null) {
                val mismatch = folderDetailsMismatch(p)
                if (mismatch != null) return unresolved(p, READ_BACK_CALL, mismatch)
            }
            while (true) {
                if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                    return unresolved(p, PREFLIGHT_CALL, "$OTHER_SELECTED_ATHLETE No further requests were sent")
                }
                when (p.step) {
                    PlanWriteStep.FOLDER -> {
                        val call = "POST /athlete/$ownerId/folders"
                        p = markSent(p) ?: return notRecorded(p)
                        if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                            p = p.copy(sent = false)
                            if (!save(p)) return notRecorded(p)
                            return unresolved(p, call, "$OTHER_SELECTED_ATHLETE No request was sent")
                        }
                        val body =
                            FolderCreateDto(
                                name = p.folderName,
                                startDateLocal = "${p.folderStart}T00:00:00",
                                description = p.sharedDescription,
                                startingCtl = p.startingCtl,
                                startingAtl = p.startingAtl,
                            )
                        val id =
                            try {
                                session.client.createFolder(ownerId, body).id
                            } catch (e: IntervalsApiException) {
                                return unresolved(p, call, "may have taken effect (${e.message})")
                            }
                        releaseNameLock()
                        p = p.copy(folderId = id, sent = false)
                        if (!save(p)) return notRecorded(p)
                        val mismatch = folderDetailsMismatch(p)
                        if (mismatch != null) return unresolved(p, READ_BACK_CALL, mismatch)
                    }
                    PlanWriteStep.WORKOUT -> {
                        val workout = p.workouts[p.workoutIds.size]
                        val call = "POST /athlete/$ownerId/workouts (day ${workout.day})"
                        p = markSent(p) ?: return notRecorded(p)
                        if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                            p = p.copy(sent = false)
                            if (!save(p)) return notRecorded(p)
                            return unresolved(p, call, "$OTHER_SELECTED_ATHLETE No request was sent")
                        }
                        val body =
                            WorkoutCreateDto(
                                folderId = checkNotNull(p.folderId),
                                day = workout.day,
                                name = workout.name,
                                description = workout.description,
                            )
                        val id =
                            try {
                                session.client.createWorkout(ownerId, body).id
                            } catch (e: IntervalsApiException) {
                                return unresolved(p, call, "may have taken effect (${e.message})")
                            }
                        p = p.copy(workoutIds = p.workoutIds + id, sent = false)
                    }
                    PlanWriteStep.APPLY -> p = apply(p).let { it as? Found ?: return (it as Stop).result }.pending
                    PlanWriteStep.RECORD -> p = record(p).let { it as? Found ?: return (it as Stop).result }.pending
                    PlanWriteStep.REMOVE -> {
                        if (!removalsChecked) {
                            p = recheckRemovals(p).let { it as? Found ?: return (it as Stop).result }.pending
                            continue
                        }
                        val id = checkNotNull(p.toRemove).first { it !in p.removed }
                        var current = p
                        var selectionStop: String? = null
                        val failed =
                            deleteReplaced(athleteId, listOf(id)) {
                                val marked = markSent(current) ?: return@deleteReplaced false
                                current = marked
                                if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                                    val notSent = marked.copy(sent = false)
                                    if (save(notSent)) {
                                        current = notSent
                                        selectionStop = "$OTHER_SELECTED_ATHLETE No request was sent"
                                    } else {
                                        selectionStop = "$OTHER_SELECTED_ATHLETE No request was sent; safety history could not be updated"
                                    }
                                    false
                                } else {
                                    true
                                }
                            }
                        p = current
                        when {
                            failed == null -> p = p.copy(removed = p.removed + id, sent = false)
                            selectionStop != null -> return unresolved(p, "remove event $id", selectionStop)
                            !p.sent -> return notRecorded(p)
                            else -> return unresolved(p, "remove event $id", "may have taken effect")
                        }
                    }
                    PlanWriteStep.VERIFY -> return verify(p)
                }
            }
        }

        /** Applies [p]'s folder once the applied plan is still the one it replaces and, for a revision, the day allows. */
        private suspend fun apply(p: PendingPlanWrite): Next {
            val folderId = checkNotNull(p.folderId)
            val call = "PUT /athlete/$athleteId/training-plan"
            val current =
                try {
                    session.verificationTrainingPlan(athleteId)
                } catch (e: IntervalsApiException) {
                    return Stop(unresolved(p, "GET /athlete/$athleteId/training-plan", "failed (${e.message})"))
                }
            if (current.trainingPlanId == folderId) return Found(p.copy(applied = true))
            val expected = if (p.replacesApplied) p.confirmedPlan else null
            // Sending an unresolved apply again was allowed, but the first may still arrive, so the write is kept.
            val retrying = resendingApply
            if (current.trainingPlanId != expected) {
                val changed = "the applied plan changed from ${expected ?: "none"} to ${current.trainingPlanId ?: "none"}"
                if (retrying) return Stop(unresolved(p, call, "was not sent again ($changed); the first may still arrive"))
                return Stop(closed(p, failure(call, folderId, p.workoutIds, "was not sent ($changed)")))
            }
            if (p.revises != null) {
                val dates = p.workouts.map { p.folderStart.plus(it.day, DateTimeUnit.DAY) }
                val refusal =
                    try {
                        revisionDayRefusal(p.startDate, dates, current, athleteId)
                    } catch (e: IntervalsApiException) {
                        DayRefusal("today's run couldn't be checked (${e.message})")
                    }
                if (refusal != null && retrying) {
                    return Stop(unresolved(p, call, "was not sent again (${refusal.message}); the first may still arrive"))
                }
                if (refusal != null) return Stop(closed(p, unapplied(call, folderId, p.workoutIds, refusal)))
            }
            if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                return Stop(unresolved(p, call, "$OTHER_SELECTED_ATHLETE No request was sent"))
            }
            val sent = markSent(p) ?: return Stop(notRecorded(p))
            if (selectionEpoch != null && !selectionHolds(athleteId, selectionEpoch)) {
                val notSent = sent.copy(sent = false)
                if (!save(notSent)) return Stop(notRecorded(notSent))
                return Stop(unresolved(notSent, call, "$OTHER_SELECTED_ATHLETE No request was sent"))
            }
            try {
                session.client.applyTrainingPlan(athleteId, folderId, p.folderStart)
            } catch (e: IntervalsApiException) {
                return Stop(unresolved(sent, call, "may have taken effect (${e.message})"))
            }
            return Found(sent.copy(applied = true, sent = false))
        }

        /** Stores [p]'s record, then the replaced events its confirmed prompt counted that are still to remove. */
        private suspend fun record(p: PendingPlanWrite): Next {
            if (!save(p)) return Stop(notRecorded(p))
            try {
                recovery.withPending(stored) { storeRecord(p) }
            } catch (e: PreferencesException) {
                return Stop(unresolved(p, PREFERENCES_CALL, "failed (${e.message})"))
            }
            val replaced = p.confirmedPlan?.takeIf { p.replacesApplied } ?: return Found(p.copy(toRemove = emptyList()))
            val call = "GET /athlete/$athleteId/events"
            return try {
                val today =
                    session.analysisAthleteToday(session.verificationTrainingPlan(athleteId))
                        ?: return Found(p.copy(toRemove = emptyList(), keptNotice = TIMEZONE_UNKNOWN))
                if (p.confirmedEvents.isEmpty()) return Found(p.copy(toRemove = emptyList()))
                val events =
                    recovery
                        .withPending(stored) {
                            replacedWorkouts(athleteId, replaced, today, p.replacementStartDate)
                        }.events
                removalsChecked = true
                Found(p.copy(toRemove = matching.removals(p, events.map { it.id }), removeFrom = today))
            } catch (e: IntervalsApiException) {
                Stop(unresolved(p, call, "failed (${e.message})"))
            } catch (e: PreferencesException) {
                Stop(unresolved(p, PREFERENCES_CALL, "failed (${e.message})"))
            }
        }

        /**
         * Narrows [p]'s removals left to those still replaced workouts of today or later, today's kept once run, as
         * [record] would work them out now: a write resumed on a later day removes nothing that has since passed.
         */
        private suspend fun recheckRemovals(p: PendingPlanWrite): Next {
            val toRemove = checkNotNull(p.toRemove)
            return try {
                val (today, eligible) = eligibleRemovals(p)
                val kept = matching.kept(p, toRemove.filter { it !in p.removed }, eligible)
                // Read again since Send again found it removable: it is not dropped while its first request may arrive.
                resendingRemoval?.takeIf { it in kept }?.let { return Stop(unresolved(stored, "remove event $it", NOT_SENT_AGAIN_PASSED)) }
                removalsChecked = true
                val next =
                    if (today == null) p.copy(keptNoZone = p.keptNoZone + kept) else p.copy(keptPassed = p.keptPassed + kept)
                Found(next.copy(toRemove = toRemove.filter { it !in kept }, removeFrom = today ?: p.removeFrom))
            } catch (e: IntervalsApiException) {
                Stop(unresolved(p, "${e.method} ${e.path}", "failed, so nothing more was removed (${e.message})"))
            } catch (e: PreferencesException) {
                Stop(unresolved(p, PREFERENCES_CALL, "failed, so nothing more was removed (${e.message})"))
            }
        }

        /**
         * The athlete's today and the replaced workouts that may be removed now, today's left out once run; both null
         * without the athlete's time zone. A failed read throws.
         */
        private suspend fun eligibleRemovals(p: PendingPlanWrite): Pair<LocalDate?, List<Long>?> {
            val today = session.analysisAthleteToday(session.verificationTrainingPlan(athleteId)) ?: return null to null
            val replaced = checkNotNull(p.confirmedPlan)
            return today to
                recovery
                    .withPending(stored) {
                        replacedWorkouts(athleteId, replaced, today, p.replacementStartDate)
                    }.events
                    .map { it.id }
        }

        /** Reads [p]'s writes back, verifies the folder and, when every write reads back as sent, releases its intent. */
        private suspend fun verify(p: PendingPlanWrite): CreateResult {
            if (!save(p)) return notRecorded(p)
            val folderId = checkNotNull(p.folderId)
            val mismatch =
                try {
                    readBackMismatch(p, folderId)
                } catch (e: IntervalsApiException) {
                    "couldn't be read back (${e.message})"
                }
            if (mismatch != null) return unresolved(p, READ_BACK_CALL, mismatch)
            val report =
                try {
                    recovery.withPending(stored) {
                        verifier.run(folderId, p.workouts.size, methodFor(p.method), p.raceDate, VerificationScope.AfterCreate, athleteId)
                    }
                } catch (e: PreferencesException) {
                    return unresolved(p, PREFERENCES_CALL, "failed to verify (${e.message})")
                } catch (e: IntervalsApiException) {
                    return unresolved(p, "${e.method} ${e.path}", "failed to verify (${e.message})")
                }
            if (!finishQuietly(recovery, stored)) return unresolved(p, PREFERENCES_CALL, "was not cleared from safety history")
            return CreateResult.Success(folderId, p.workoutIds, p.apply, report, p.removalNotice, p.folderName)
        }

        /** Why [p]'s folder, workouts and apply don't read back as they were sent, or null. */
        private suspend fun readBackMismatch(
            p: PendingPlanWrite,
            folderId: Long,
        ): String? {
            val folder = session.ownerFolders().firstOrNull { it.id == folderId } ?: return "folder $folderId is not listed"
            if (folder.name != p.folderName || folder.startDate != p.folderStart) return "folder $folderId reads back changed"
            if (p.sharedDescription != null &&
                folder.description != p.sharedDescription
            ) {
                return "folder $folderId plan details read back changed"
            }
            val sent = p.workoutIds.zip(p.workouts).associate { (id, w) -> id to (w.day to w.name) }
            val listed = session.folderWorkouts(folderId).associate { it.id to (it.day to it.name) }
            if (listed != sent) return "the workouts of folder $folderId read back changed"
            if (!p.apply) return null
            val applied = session.verificationTrainingPlan(athleteId).trainingPlanId
            return if (applied == folderId) null else "the applied plan reads back as ${applied ?: "none"}, not folder $folderId"
        }

        private suspend fun folderDetailsMismatch(p: PendingPlanWrite): String? {
            val description = p.sharedDescription ?: return null
            val folderId = checkNotNull(p.folderId)
            return try {
                val folder = session.ownerFolders().firstOrNull { it.id == folderId }
                if (folder?.description == description) null else "folder $folderId plan details did not read back as sent"
            } catch (e: IntervalsApiException) {
                "folder $folderId plan details couldn't be read back (${e.message})"
            }
        }

        /**
         * Whether [p]'s unresolved request landed, by fresh reads: its result is adopted when found; when it is not, the
         * request may still arrive, so it stays unresolved unless the user allowed it to be sent again ([retry]).
         */
        private suspend fun reconcile(
            p: PendingPlanWrite,
            retry: Boolean,
        ): Next {
            val again = if (retry) Found(p.copy(sent = false)).also { resendingApply = p.step == PlanWriteStep.APPLY } else null
            return try {
                when (p.step) {
                    PlanWriteStep.FOLDER -> {
                        val call = "POST /athlete/$ownerId/folders"
                        when (val match = matching.folder(p, folderCandidates(p))) {
                            is PlanWriteMatch.Found -> Found(p.copy(folderId = match.id, sent = false))
                            PlanWriteMatch.Missing -> again ?: Stop(unresolved(p, call, NOT_FOUND))
                            is PlanWriteMatch.Unclear -> Stop(unresolved(p, call, "can't be checked: ${match.reason}"))
                        }
                    }
                    PlanWriteStep.WORKOUT -> {
                        val folderId = checkNotNull(p.folderId)
                        val listed = session.folderWorkouts(folderId)
                        val extra = listed.filter { it.id !in p.workoutIds }
                        val call = "POST /athlete/$ownerId/workouts (day ${p.workouts[p.workoutIds.size].day})"
                        if (!listed.map { it.id }.containsAll(p.workoutIds)) {
                            return Stop(unresolved(p, call, "can't be checked: folder $folderId changed"))
                        }
                        when (val match = matching.workout(p, extra)) {
                            is PlanWriteMatch.Found -> Found(p.copy(workoutIds = p.workoutIds + match.id, sent = false))
                            PlanWriteMatch.Missing -> again ?: Stop(unresolved(p, call, NOT_FOUND))
                            is PlanWriteMatch.Unclear -> Stop(unresolved(p, call, "can't be checked: ${match.reason}"))
                        }
                    }
                    PlanWriteStep.APPLY ->
                        if (session.verificationTrainingPlan(athleteId).trainingPlanId == p.folderId) {
                            Found(p.copy(applied = true, sent = false))
                        } else {
                            again ?: Stop(unresolved(p, "PUT /athlete/$athleteId/training-plan", NOT_FOUND))
                        }
                    PlanWriteStep.REMOVE -> {
                        val id = checkNotNull(p.toRemove).first { it !in p.removed }
                        val events = session.verificationFutureEvents(checkNotNull(p.removeFrom), athleteId)
                        when {
                            events.none { it.id == id } -> Found(p.copy(removed = p.removed + id, sent = false))
                            again == null -> Stop(unresolved(p, "remove event $id", NOT_FOUND))
                            // Sent again only while it may still be removed; meanwhile the first removal request keeps it reserved.
                            eligibleRemovals(p).second?.contains(id) != true ->
                                Stop(unresolved(p, "remove event $id", NOT_SENT_AGAIN_PASSED))
                            else -> again.also { resendingRemoval = id }
                        }
                    }
                    PlanWriteStep.RECORD, PlanWriteStep.VERIFY -> Found(p.copy(sent = false))
                }
            } catch (e: IntervalsApiException) {
                Stop(unresolved(p, "${e.method} ${e.path}", "failed, so the last request can't be checked (${e.message})"))
            } catch (e: PreferencesException) {
                Stop(unresolved(p, PREFERENCES_CALL, "failed, so the last request can't be checked (${e.message})"))
            }
        }

        /** The owner's folders with [p]'s name and start, with what each holds. */
        private suspend fun folderCandidates(p: PendingPlanWrite): List<FolderCandidate> {
            val matches = session.ownerFolders().filter { it.name == p.folderName && it.startDate == p.folderStart }
            if (matches.isEmpty()) return emptyList()
            val applied = session.verificationTrainingPlan(athleteId).trainingPlanId
            return matches.map { folder ->
                val resources = preferenceReadResources(athleteId, ownerId, folder.id)
                val plans =
                    recovery.withPending(stored) {
                        session.verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }.plans
                    }
                FolderCandidate(folder.id, session.folderWorkouts(folder.id).size, folder.id == applied, folder.id.toString() in plans)
            }
        }

        /** Records [p]'s next request as sent; null when that couldn't be recorded, so it must not be sent. */
        private suspend fun markSent(p: PendingPlanWrite): PendingPlanWrite? = p.copy(sent = true).takeIf { save(it) }

        /** Saves [next] as the journal's state; false when the journal refused or failed, so nothing more may be sent. */
        private suspend fun save(next: PendingPlanWrite): Boolean {
            if (next == stored) return true
            val saved =
                try {
                    recovery.update(stored, next)
                } catch (e: PlanWriteRecoveryException) {
                    false
                }
            if (saved) stored = next
            return saved
        }

        /** [p] stopped with its last request, [call], unresolved or failed; it stays pending, to resume or abandon. */
        private fun unresolved(
            p: PendingPlanWrite,
            call: String,
            reason: String,
        ): CreateResult.Failure = CreateResult.Failure(call, "$call $reason. ${created(p)} $PENDING_NOTICE", pendingWriteId = stored.id)

        /** Nothing more could be recorded, so nothing more was sent; a write that sent nothing is released. */
        private suspend fun notRecorded(p: PendingPlanWrite): CreateResult.Failure =
            if (stored.neverSent && finishQuietly(recovery, stored)) {
                CreateResult.Failure(PREFLIGHT_CALL, NOT_RECORDED_NOTHING_SENT)
            } else {
                CreateResult.Failure(PREFERENCES_CALL, "$NOT_RECORDED ${created(p)} $PENDING_NOTICE", pendingWriteId = stored.id)
            }

        /** [result], a write stopped for good with nothing in flight: its intent is released. */
        private suspend fun closed(
            p: PendingPlanWrite,
            result: CreateResult.Failure,
        ): CreateResult.Failure = if (save(p) && finishQuietly(recovery, stored)) result else result.copy(pendingWriteId = stored.id)
    }

    /** One step's outcome: go on with [Found.pending], or [Stop] with a result. */
    private sealed interface Next

    private class Found(
        val pending: PendingPlanWrite,
    ) : Next

    private class Stop(
        val result: CreateResult,
    ) : Next

    companion object {
        private val NEW_DAY_REFUSAL = DayRefusal(REVISION_NEW_DAY, newDay = true)

        /** A revision refused at [call] because the day changed since it was proposed ([CreateResult.Failure.newDay]). */
        internal fun newDayFailure(call: String) = CreateResult.Failure(call, REVISION_NEW_DAY, newDay = true)

        /** [CreateResult.Failure.failedCall] when the plan was rejected before any write. */
        const val PREFLIGHT_CALL = "preflight"

        const val BROWSER_WRITE_RECOVERY = "Browser plan write recovery is not configured; no change was sent."

        /** A browser plan write refused while an earlier one is unfinished ([CreateResult.Failure.pendingWriteId]). */
        const val PENDING_WRITE =
            "An earlier plan write for this athlete or folder name is unfinished; check it again or abandon it first. Nothing was sent."

        /** How an unfinished browser plan write's failure ends. */
        const val PENDING_NOTICE = "The write is kept: check intervals.icu, then check again to finish it or abandon it."

        const val NOT_RECOVERABLE = "This plan can't be written with browser recovery; nothing was sent."

        const val RESERVED = "Another change to this plan or its workouts must be reconciled first; nothing was sent."

        const val NOT_RECORDED = "Browser safety history couldn't record the next step, so nothing more was sent."

        const val NOT_RECORDED_NOTHING_SENT = "Browser safety history couldn't record the write; nothing was sent."

        const val NOTHING_SENT = "The earlier plan write had sent nothing, so it was cleared; review the plan again."

        const val NOT_PENDING = "That plan write is no longer pending."

        const val PENDING_CHANGED = "That plan write changed since it was read; check it again."

        /** Why an unresolved request stays so: not found, it may still arrive. */
        const val NOT_FOUND = "was not found in intervals.icu, but may still arrive"

        /** [CreateResult.Failure.failedCall] when a browser plan write reads back differently from what it sent. */
        const val READ_BACK_CALL = "read-back"

        /** The folder id a pending write's record holds until its folder is created. */
        private const val PLACEHOLDER_FOLDER = 1L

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

        /** Why a removal is not sent again: the user allowed it, but its workout may no longer be removed. */
        const val NOT_SENT_AGAIN_PASSED =
            "was not sent again: its day has passed, it was run, or the athlete's time zone is unknown; the first may still arrive"

        /** [CreateResult.Success.deleteFailure] when a resumed browser write kept [kept] replaced workouts, their zone unknown. */
        fun keptNoTimeZone(kept: Int) =
            "$kept old workouts weren't deleted because the athlete's time zone is unknown; remove them in intervals.icu."

        /** [CreateResult.Success.deleteFailure] when a resumed browser write kept [kept] replaced workouts that have passed since. */
        fun keptReplaced(kept: Int) =
            "$kept old workouts were kept because their day has passed or they were run since the plan was applied."

        /** [CreateResult.Success.deleteFailure]: [left] of the replaced plan's [total] workouts to delete are still there. */
        fun notDeleted(
            left: Int,
            total: Int,
        ) = "$left of $total old workouts couldn't be deleted; remove them in intervals.icu."
    }
}
