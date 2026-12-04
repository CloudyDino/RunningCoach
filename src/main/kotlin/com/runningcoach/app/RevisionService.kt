package com.runningcoach.app

import com.runningcoach.app.DtoMapping.withGoal
import com.runningcoach.app.DtoMapping.withIntent
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RevisionNames
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.mondayOnOrBefore
import java.time.LocalDate

/**
 * Writes the plans an Away card revises (SPEC AC 69–72, 215, 219, 225) and those a Realign card proposes (AC 146, 224):
 * in a new folder applied through [PlanWriter]'s replace prompt, with a fresh record. Nothing that exists in
 * intervals.icu is written to; [PlanWriter] deletes the replaced plan's planned workouts from tomorrow on once applied.
 */
class RevisionService(
    private val session: AthleteSession,
    private val writer: PlanWriter,
) {
    /**
     * Writes the plan [suggestion], a writable Away card, revises for [athleteId] from the folder [ctx] analysed: its
     * workouts after today with the card's ops, keeping their dates, in a folder named for today's revision from the
     * Monday on or before tomorrow, applied in place of the current plan once [replaceConfirmed] for [confirmedPlanId]
     * (SPEC AC 69, 70). Its record is [revisedRecord]'s. Under the athlete's write lock, before anything is sent, the
     * folder, its workouts, the athlete's settings and the record must read as the analysis read them, the record must
     * name [athleteId] and the owner, and the folder must be the athlete's applied plan; otherwise, or for an advisory
     * card, it is a preflight failure. Nothing is written then or before the replace prompt is confirmed.
     */
    suspend fun acceptAway(
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
    ): CreateResult {
        if (!suggestion.writable) return failure(ADVISORY)
        val action = requireNotNull(suggestion.action as? SuggestionAction.ReviseForAway) { "not an Away card: ${suggestion.ruleId}" }
        val replaced = checkNotNull(ctx.analysedRecord) { "a writable Away card's plan has a record" }
        // Built from what the analysis read; the preflight under the lock refuses it unless that is what is there now.
        val workouts = ctx.analysedWorkouts
        val ownerId = session.ownerId
        return replace(ctx, athleteId, REVISED, replaceConfirmed, confirmedPlanId) { folder, today ->
            val dated =
                when (val calendar = CalendarMapper.folderCalendar(folder.copy(startDate = ctx.preEditStartDate), workouts)) {
                    is FolderCalendar.Aligned -> calendar.dated
                    is FolderCalendar.Misaligned -> return failure(calendar.error)
                }
            val tomorrow = today.plusDays(1)
            // Manual check M1: applying from a Monday before today keeps every past planned event (SPEC AC 69, D1).
            val start = mondayOnOrBefore(tomorrow)
            val revised = PlanRevision.workouts(dated, action.ops, today, start)
            val plan =
                WorkoutClassifier.classify(
                    folder.copy(startDate = ctx.preEditStartDate),
                    workouts,
                    ctx.method,
                    ctx.raceDate,
                    requestedStartDate = replaced.requestedStartDate?.let(LocalDate::parse),
                )
            FolderToWrite(
                name = folder.name,
                folderStart = start,
                startDate = tomorrow,
                workouts = revised,
                method = ctx.method,
                raceDate = ctx.raceDate,
                record = { folderId ->
                    revisedRecord(
                        replaced,
                        plan,
                        folderId,
                        start,
                        tomorrow,
                        revised,
                        action,
                        ctx.athleteBasis,
                        ctx.runsPerWeek,
                        athleteId,
                        ownerId,
                    )
                },
            )
        }
    }

    /**
     * Writes [proposal], a Realign card's plan for the folder [ctx] analysed, for [athleteId]: exactly its workouts, in a
     * folder named for today's realignment from the Monday on or before tomorrow, applied in place of the current plan
     * once [replaceConfirmed] for [confirmedPlanId] (SPEC AC 146, 225). Its record is the proposed plan's own, with the
     * replaced record's goal unless the card moved it (AC 148, 224). The write is refused as [acceptAway]'s is, for a
     * proposal that fails its checks or cannot be written (AC 145), and for one proposed before today, so a workout it
     * holds is dated today or earlier ([NEW_DAY]).
     */
    suspend fun acceptRealign(
        proposal: RealignProposal,
        ctx: AcceptContext,
        athleteId: String,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
    ): CreateResult {
        if (!proposal.acceptable) return failure(if (proposal.encodable) FAILS_CHECKS else ADVISORY)
        val replaced = checkNotNull(ctx.analysedRecord) { "a realigned plan's record is the one it replaces" }
        val ownerId = session.ownerId
        val plan = proposal.plan
        return replace(ctx, athleteId, REALIGNED, replaceConfirmed, confirmedPlanId) { _, _ ->
            if (plan != null) {
                FolderToWrite.of(plan) {
                    DtoMapping
                        .planRecord(plan, it, ownerId, athleteId, revisedFrom = replaced.folderId)
                        .copy(goalTimeSec = replaced.goalTimeSec, goalBeforeLayoff = replaced.goalBeforeLayoff)
                        .withGoal(proposal.goal)
                }
            } else {
                val shifted = checkNotNull(proposal.shifted) { "an acceptable proposal has a plan" }
                FolderToWrite.of(shifted, raceDate = null) { shiftedRecord(replaced, proposal, it, athleteId, ownerId) }
            }
        }
    }

    /**
     * Writes the folder [build] makes from the folder [ctx] analysed, as the owner's folders list it now, and the athlete's
     * today, for [athleteId]: named for today's [verb] (SPEC AC 70), in place of that folder once [replaceConfirmed] for
     * [confirmedPlanId], and only while it reads as the analysis read it ([unchanged]). One holding a day before tomorrow,
     * built before today, is refused (AC 225).
     */
    private suspend inline fun replace(
        ctx: AcceptContext,
        athleteId: String,
        verb: String,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long?,
        build: (folder: FolderSnapshot, today: LocalDate) -> FolderToWrite,
    ): CreateResult {
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == ctx.folderId } ?: return failure(CHANGED)
        val today = session.today(session.trainingPlan(athleteId))
        val written = build(folder, today)
        if (written.startDate <= today || written.workouts.any { it.date <= today }) return failure(NEW_DAY)
        val revision =
            written.copy(
                name = RevisionNames.name(folder.name, verb, today, folders.map { it.name }.toSet()),
                revises = ctx.folderId,
                preflight = { unchanged(ctx, athleteId) },
            )
        return writer.write(revision, CreateMode.CREATE_AND_APPLY, replaceConfirmed, confirmedPlanId, athleteId)
    }

    /** Why [ctx]'s folder may not be revised for [athleteId] now: changed since the analysis, or another athlete's plan. */
    private suspend fun unchanged(
        ctx: AcceptContext,
        athleteId: String,
    ): String? {
        val record = session.analysedFolder(ctx, athleteId)?.record ?: return CHANGED
        return OTHER_ATHLETE.takeUnless { record.builtFor(athleteId, session.ownerId) }
    }

    companion object {
        /** The verb in a revised folder's name (SPEC AC 70). */
        const val REVISED = "revised"

        /** The verb in a realigned folder's name (SPEC AC 146). */
        const val REALIGNED = "realigned"

        /** How a Realign card and a refused Accept say a realigned plan fails its checks (SPEC AC 145). */
        const val REALIGNED_FAILS = "the realigned plan fails"

        /** [CreateResult.Failure.message] for a realigned plan that fails its checks (SPEC AC 145). */
        const val FAILS_CHECKS = "$REALIGNED_FAILS its checks"

        /**
         * [CreateResult.Failure.message] for a revised or realigned plan built before today, which holds a workout dated
         * today or earlier (SPEC AC 225), refused here or by [PlanWriter] just before its first write; a realigned one is
         * proposed again for today.
         */
        const val NEW_DAY = "the day changed since the plan was proposed; it is proposed again for today"

        /** [CreateResult.Failure.message] when the plan, its settings or its record changed since the analysis. */
        const val CHANGED = "the plan changed since the analysis; it is being analysed again"

        /** [CreateResult.Failure.message] for an advisory card (SPEC AC 61, 75). */
        const val ADVISORY = "the suggestion is advisory only"

        /** [CreateResult.Failure.message] for a plan whose record names another athlete or owner (SPEC AC 61). */
        const val OTHER_ATHLETE = "the plan was built for another athlete, so it is not revised for this one"

        private fun failure(message: String) = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, message)

        /**
         * The fresh record of the folder [folderId] revised from [replaced], the record of [plan], from [start] with
         * [workouts] and the requested start [tomorrow] (SPEC AC 72): the plan description copied; the athlete's [basis]
         * as of today; the replaced down weeks re-based to [start], one that ended the week before it kept as week -1, whose
         * week after it is exempt as it was; the levels of the same calendar weeks at [runsPerWeek] (AC 219); the
         * replaced away and limited stretches touching the folder or, for an away one, its return window, with the
         * accepted stretch; the card's moved goal when it has one (AC 215); and the replaced folder as its origin. It
         * names [athleteId] and [ownerId], those it is written for, never copied from [replaced].
         */
        internal fun revisedRecord(
            replaced: PlanRecord,
            plan: AnalysedPlan,
            folderId: Long,
            start: LocalDate,
            tomorrow: LocalDate,
            workouts: List<FolderWorkout>,
            action: SuggestionAction.ReviseForAway,
            basis: ProgressionBasis?,
            runsPerWeek: Int,
            athleteId: String,
            ownerId: String,
        ): PlanRecord {
            val last = maxOf(tomorrow, workouts.maxOfOrNull { it.date } ?: tomorrow)
            val replacedBasis = replaced.basis?.let(DtoMapping::progressionBasis)
            val weeks =
                PlanRevision.rebase(plan, DtoMapping.planIntent(replaced), replacedBasis, basis, runsPerWeek, start, tomorrow, last)
            return replaced
                .copy(
                    folderId = folderId,
                    ownerId = ownerId,
                    athleteId = athleteId,
                    requestedStartDate = tomorrow.toString(),
                    basis = basis?.let(DtoMapping::progressionBasisRecord),
                    downWeekIndexes = weeks.downWeekIndexes.sorted(),
                    replacedLongestRuns = weeks.replacedLongestRuns,
                    replacedVolumes = weeks.replacedVolumes,
                    stretches =
                        replaced.stretches.filter { touches(it, start, last) } +
                            DtoMapping.stretchRecord(action.stretch, Availability.UNAVAILABLE),
                    // Its capped days are judged by date, its accepted stretch's return window among them.
                    runCaps = null,
                    levels = weeks.levels?.let(DtoMapping::weekLevelsRecord),
                    revisedFrom = replaced.folderId,
                ).withGoal(action.goal)
        }

        /**
         * The fresh record of the folder [folderId] holding [replaced]'s workouts moved later as [proposal] shifted them
         * (SPEC AC 142, 224): the plan description copied; the proposal's intent, its down weeks, levels, the away and
         * limited stretches it was shifted around, each limited one with its cap, and its realigned layoff; the basis it
         * was judged by, the athlete's as of today; requested from its start; and the replaced folder as its origin. It
         * names [athleteId] and [ownerId], and the replaced goal unless the card moved it (AC 148).
         */
        internal fun shiftedRecord(
            replaced: PlanRecord,
            proposal: RealignProposal,
            folderId: Long,
            athleteId: String,
            ownerId: String,
        ): PlanRecord =
            replaced
                .copy(
                    folderId = folderId,
                    ownerId = ownerId,
                    athleteId = athleteId,
                    requestedStartDate = checkNotNull(proposal.shifted?.requestedStartDate).toString(),
                    basis = DtoMapping.progressionBasisRecord(proposal.basis),
                    revisedFrom = replaced.folderId,
                ).withIntent(proposal.intent, proposal.limitedSpans)
                .withGoal(proposal.goal)

        /** Whether [stretch], or an away stretch's return window, shares a day with [first] through [last]. */
        private fun touches(
            stretch: StretchRecord,
            first: LocalDate,
            last: LocalDate,
        ): Boolean {
            val days = DtoMapping.stretch(stretch)
            val window = GradedReturn.window(days).takeIf { Availabilities.parse(stretch.availability) == Availability.UNAVAILABLE }
            val reach = window?.last ?: days.last
            return days.first <= last && reach >= first
        }
    }
}
