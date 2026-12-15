package com.runningcoach.app

import com.runningcoach.app.DtoMapping.withGoal
import com.runningcoach.app.DtoMapping.withIntent
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availability
import com.runningcoach.domain.AvailabilityRules
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.FitnessProjection
import com.runningcoach.domain.FitnessStartSource
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.LOOKBACK_WEEKS
import com.runningcoach.domain.PlanDeviations
import com.runningcoach.domain.PlanIntent
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.RealignProposal
import com.runningcoach.domain.RealignedPlan
import com.runningcoach.domain.RevisionNames
import com.runningcoach.domain.Rule
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.mondayOnOrBefore
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlin.math.roundToInt

/**
 * Writes the plans an Away card revises (SPEC AC 69–72, 215, 219, 225) and those a Realign card proposes (AC 146, 224):
 * in a new folder applied with the [ReplaceToken] of what its card shows it replaces ([replacing]), with a fresh record. Nothing that exists in
 * intervals.icu is written to; [PlanWriter] deletes the replaced plan's planned workouts from the Monday on or before
 * the replacement's first day, or its first changeable day when later, keeping earlier weeks on the calendar. Each
 * plan holds workouts from its first day, today, or tomorrow once the athlete has run today (REQUEST 14).
 */
class RevisionService(
    private val session: PlanWriteSession,
    private val writer: PlanWriter,
) {
    /**
     * Writes the plan [suggestion], a writable Away card, revises for [athleteId] from the folder [ctx] analysed: its
     * workouts from its first day with the card's ops, keeping their dates, in a folder named for today's revision from
     * the Monday on or before that day, applied in place of the current plan with [token], read as its card was built
     * ([replacing], SPEC AC 69, 70). Its record is [revisedRecord]'s. Under the athlete's write lock, before anything is sent, the
     * folder, its workouts, the athlete's settings and the record must read as the analysis read them, the record must
     * name [athleteId] and the owner, and the folder must be the athlete's applied plan; otherwise, or for an advisory
     * card, it is a preflight failure. Nothing is written then, nor without a [token] that still holds ([PlanWriter.write]).
     */
    suspend fun acceptAway(
        suggestion: Suggestion,
        ctx: AcceptContext,
        athleteId: String,
        token: ReplaceToken? = null,
    ): CreateResult {
        val selectionEpoch = session.selectionEpoch
        if (!selected(athleteId, selectionEpoch)) return failure(OTHER_SELECTED_ATHLETE)
        if (!suggestion.writable) return failure(ADVISORY)
        val action = requireNotNull(suggestion.action as? SuggestionAction.ReviseForAway) { "not an Away card: ${suggestion.ruleId}" }
        val replaced = checkNotNull(ctx.analysedRecord) { "a writable Away card's plan has a record" }
        // Built from what the analysis read; the preflight under the lock refuses it unless that is what is there now. A
        // deleted workout still in the folder is not revised back onto the calendar (availability SPEC AC 117).
        val workouts = ctx.analysedWorkouts.filterNot { it.id in replaced.recordedDeletions }
        val ownerId = session.analysisOwnerId
        return replace(ctx, athleteId, REVISED, token, selectionEpoch) { folder, first, today ->
            val dated =
                when (
                    val calendar =
                        CalendarMapper.folderCalendar(
                            folder.copy(startDate = ctx.preEditStartDate),
                            workouts,
                        )
                ) {
                    is FolderCalendar.Aligned -> calendar.dated
                    is FolderCalendar.Misaligned -> return failure(calendar.error)
                }
            // Manual check M1: applying from a Monday before today keeps every past planned event (SPEC AC 69, D1).
            val start = mondayOnOrBefore(first)
            val revised = PlanRevision.workouts(dated, action.ops, first.minus(1, DateTimeUnit.DAY), start)
            val plan = analysed(ctx, folder, replaced)
            val carry = PlanDeviations.carry(DtoMapping.acceptedDeviations(replaced), plan, revised)
            val storedBasis =
                replaced.requestedStartDate
                    ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    ?.takeIf { it > today }
                    ?.let { replaced.basis?.let(DtoMapping::progressionBasis) }
            val revisionBasis = storedBasis ?: ctx.athleteBasis
            FolderToWrite(
                name = folder.name,
                folderStart = start,
                startDate = first,
                workouts = revised,
                method = ctx.method,
                raceDate = ctx.raceDate,
                record = { folderId ->
                    revisedRecord(
                        replaced,
                        plan,
                        folderId,
                        start,
                        first,
                        today,
                        revised,
                        action,
                        revisionBasis,
                        ctx.runsPerWeek,
                        athleteId,
                        ownerId,
                    )
                },
                deviations = carry.carried,
                deviationSlots = carry.heldAt,
            )
        }
    }

    /**
     * The folder [ctx] analysed, [folder] as listed now with [replaced] its record, read as the analysis read it: without
     * the workouts [replaced] lists as deleted.
     */
    private fun analysed(
        ctx: AcceptContext,
        folder: FolderSnapshot,
        replaced: PlanRecord,
    ): AnalysedPlan =
        WorkoutClassifier.classify(
            folder.copy(startDate = ctx.preEditStartDate),
            ctx.analysedWorkouts.filterNot { it.id in replaced.recordedDeletions },
            ctx.method,
            ctx.raceDate,
            requestedStartDate = replaced.requestedStartDate?.let(LocalDate::parse),
            external = replaced.external,
            distanceUnit = replaced.planUnit,
            walksCounted = replaced.walksCountedIn,
        )

    /**
     * Writes [proposal], a Realign card's plan for the folder [ctx] analysed, for [athleteId]: exactly its workouts, in a
     * folder named for today's realignment from the Monday on or before its first day, applied in place of the current
     * plan with [token], read as its card opened ([replacing], SPEC AC 146, 225). Its record is the proposed plan's own, with
     * the replaced record's goal unless the card moved it (AC 148, 224). The write is refused as [acceptAway]'s is, for a
     * proposal that fails its checks or cannot be written (AC 145), and for one proposed for an earlier first day, before
     * today or before a run done today since, so a workout it holds is dated before the first day now ([NEW_DAY]).
     */
    suspend fun acceptRealign(
        proposal: RealignProposal,
        ctx: AcceptContext,
        athleteId: String,
        token: ReplaceToken? = null,
    ): CreateResult {
        val selectionEpoch = session.selectionEpoch
        if (!selected(athleteId, selectionEpoch)) return failure(OTHER_SELECTED_ATHLETE)
        val realigned =
            proposal.realigned?.takeIf { proposal.acceptable }
                ?: return failure(if (proposal.encodable) FAILS_CHECKS else ADVISORY)
        val replaced = checkNotNull(ctx.analysedRecord) { "a realigned plan's record is the one it replaces" }
        val ownerId = session.analysisOwnerId
        return replace(ctx, athleteId, REALIGNED, token, selectionEpoch) { folder, _, _ ->
            val written =
                when (realigned) {
                    is RealignedPlan.Rebuilt ->
                        FolderToWrite.of(realigned.plan) {
                            DtoMapping
                                .planRecord(realigned.plan, it, ownerId, athleteId, revisedFrom = replaced.folderId)
                                .copy(
                                    goalTimeSec = replaced.goalTimeSec,
                                    goalBeforeLayoff = replaced.goalBeforeLayoff,
                                    volumeCeilingMeters = replaced.volumeCeilingMeters,
                                    volumeCeilingSeconds = replaced.volumeCeilingSeconds,
                                    volumeCeilingMetersConfigured = replaced.volumeCeilingMetersConfigured,
                                    volumeCeilingSecondsConfigured = replaced.volumeCeilingSecondsConfigured,
                                ).withGoal(proposal.goal)
                        }
                    is RealignedPlan.Shifted ->
                        FolderToWrite.of(realigned.plan, raceDate = null) { shiftedRecord(replaced, proposal, it, athleteId, ownerId) }
                }
            val carry =
                PlanDeviations.carry(
                    DtoMapping.acceptedDeviations(replaced),
                    analysed(ctx, folder, replaced),
                    written.workouts,
                    keepsPlanCheck(replaced, written.record(replaced.folderId)),
                )
            written.copy(deviations = carry.carried, deviationSlots = carry.heldAt)
        }
    }

    /**
     * Whether a plan-wide deviation labelled as given still answers for the plan [after] that realigns [before] (RR-2):
     * only while the plan type, the taper and the goal race are the same and it names the realigned plan's own rule 5
     * check, as the analysis names it (an external plan's intent being none).
     */
    private fun keepsPlanCheck(
        before: PlanRecord,
        after: PlanRecord,
    ): (String) -> Boolean {
        val intent = { r: PlanRecord -> r.takeUnless { it.external }?.let(DtoMapping::planIntent) ?: PlanIntent.NONE }
        val was = intent(before)
        val now = intent(after)
        val same =
            was.planType == now.planType &&
                was.peakWeeksBeforeRace == now.peakWeeksBeforeRace &&
                before.goalRaceDate == after.goalRaceDate
        return { label -> same && label == Rule.R5.checkName(now) }
    }

    /**
     * What applying a revision of the plan [ctx] analysed would replace for [athleteId] now, read without writing: the
     * prompt [PlanWriter.replacePrompt] reads, which an Away or Realign card shows and whose token its Apply writes with
     * (SPEC AC 69, 146); or, once that plan is no longer the applied one, the failure the write would meet.
     */
    suspend fun replacing(
        ctx: AcceptContext,
        athleteId: String,
    ): CreateResult {
        val plan = session.verificationTrainingPlan(athleteId)
        val today = session.verificationToday(plan)
        val first = session.planFirstChangeableDay(today, athleteId)
        return writer.replacePrompt(athleteId, first)?.takeIf { it.token.planId == ctx.folderId } ?: failure(PlanWriter.NOT_APPLIED)
    }

    /**
     * Writes the folder [build] makes from the folder [ctx] analysed, as the owner's folders list it now, the athlete's
     * first changeable day ([PlanWriteSession.planFirstChangeableDay]: today, or tomorrow once today's run is done) and today, for
     * [athleteId]: named for today's [verb] (SPEC AC 70), in place of that folder with [token] ([PlanWriter.write]), and only while it reads as the analysis read it ([unchanged]). One holding a day before that
     * first day, built for an earlier one, is refused (AC 225, REQUEST 14).
     */
    private suspend inline fun replace(
        ctx: AcceptContext,
        athleteId: String,
        verb: String,
        token: ReplaceToken?,
        selectionEpoch: Long,
        build: (folder: FolderSnapshot, first: LocalDate, today: LocalDate) -> FolderToWrite,
    ): CreateResult {
        if (!selected(athleteId, selectionEpoch)) return failure(OTHER_SELECTED_ATHLETE)
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == ctx.folderId } ?: return failure(CHANGED)
        val today = session.verificationToday(session.verificationTrainingPlan(athleteId))
        val first = session.planFirstChangeableDay(today, athleteId)
        if (!selected(athleteId, selectionEpoch)) return failure(OTHER_SELECTED_ATHLETE)
        val written = build(folder, first, today)
        if (written.startDate < first || written.workouts.any { it.date < first }) {
            return PlanWriter.newDayFailure(PlanWriter.PREFLIGHT_CALL)
        }
        val startingValues = replacementFitnessValue(folder, written.startDate, today)
        val revision =
            written.copy(
                name = RevisionNames.name(folder.name, verb, today, folders.map { it.name }.toSet()),
                revises = ctx.folderId,
                startingCtl = startingValues.first,
                startingAtl = startingValues.second,
                preflight = {
                    if (!selected(athleteId, selectionEpoch)) OTHER_SELECTED_ATHLETE else unchanged(ctx, athleteId)
                },
            )
        return writer.write(revision, CreateMode.CREATE_AND_APPLY, athleteId, token, selectionEpoch)
    }

    private suspend fun replacementFitnessValue(
        source: FolderSnapshot,
        startDate: LocalDate,
        today: LocalDate,
    ): Pair<Int?, Int?> {
        val wellness =
            try {
                session.analysisWellness(
                    today.minus(LOOKBACK_WEEKS, DateTimeUnit.WEEK),
                    maxOf(today, startDate.minus(1, DateTimeUnit.DAY)),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        val values = FitnessProjection.startingValues(wellness, today, startDate)
        val readValues =
            values.takeUnless {
                it.source == FitnessStartSource.NO_HISTORY ||
                    it.source == FitnessStartSource.UNAVAILABLE ||
                    it.source == FitnessStartSource.PROJECTED_RUNS_NO_HISTORY ||
                    it.source == FitnessStartSource.PROJECTED_RUNS_UNAVAILABLE
            }
        return (readValues?.fitness?.roundToInt() ?: source.startingCtl) to
            (readValues?.fatigue?.roundToInt() ?: source.startingAtl)
    }

    private fun selected(
        athleteId: String,
        selectionEpoch: Long,
    ): Boolean = session.selectedAthleteId.value == athleteId && session.selectionEpoch == selectionEpoch

    /** Why [ctx]'s folder may not be revised for [athleteId] now: changed since the analysis, or another athlete's plan. */
    private suspend fun unchanged(
        ctx: AcceptContext,
        athleteId: String,
    ): String? {
        val record = session.analysedFolder(ctx, athleteId)?.record ?: return CHANGED
        return OTHER_ATHLETE.takeUnless { record.builtFor(athleteId, session.analysisOwnerId) }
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
         * [CreateResult.Failure.message] for a revised or realigned plan built for an earlier first day, before today or
         * before today's run was done, which holds a workout dated before the first day now (SPEC AC 225, REQUEST 14),
         * refused here or by [PlanWriter] just before its first write; a realigned one is proposed again from that day.
         */
        const val NEW_DAY = REVISION_NEW_DAY

        /** [CreateResult.Failure.message] when the plan, its settings or its record changed since the analysis. */
        const val CHANGED = "the plan changed since the analysis; it is being analysed again"

        /** [CreateResult.Failure.message] for an advisory card (SPEC AC 61, 75). */
        const val ADVISORY = "the suggestion is advisory only"

        /** [CreateResult.Failure.message] for a plan whose record names another athlete or owner (SPEC AC 61). */
        const val OTHER_ATHLETE = "the plan was built for another athlete, so it is not revised for this one"

        private fun failure(message: String) = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, message)

        /**
         * The fresh record of the folder [folderId] revised from [replaced], the record of [plan], on [today], from [start]
         * with [workouts] and the requested start [first], its first day (SPEC AC 72): the plan description copied; the athlete's [basis]
         * as of today; the replaced down weeks re-based to [start], one that ended the week before it kept as week -1, whose
         * week after it is exempt as it was; the longest run each week the card changes held before it
         * ([PlanRevision.withChangedLongestRuns]); the levels of the same calendar weeks at [runsPerWeek] (AC 219); the
         * replaced away and limited stretches touching the folder or, for an away one, its return window, with the
         * accepted stretch; the card's moved goal when it has one (AC 215); and the replaced folder as its origin. It
         * names [athleteId] and [ownerId], those it is written for, never copied from [replaced], and none of its moves,
         * deletions or deviations, whose workout ids are the replaced folder's ([PlanWriter] stores those carried under the
         * new ids).
         */
        internal fun revisedRecord(
            replaced: PlanRecord,
            plan: AnalysedPlan,
            folderId: Long,
            start: LocalDate,
            first: LocalDate,
            today: LocalDate,
            workouts: List<FolderWorkout>,
            action: SuggestionAction.ReviseForAway,
            basis: ProgressionBasis?,
            runsPerWeek: Int,
            athleteId: String,
            ownerId: String,
        ): PlanRecord {
            val last = maxOf(first, workouts.maxOfOrNull { it.date } ?: first)
            val replacedBasis = replaced.basis?.let(DtoMapping::progressionBasis)
            val weeks =
                PlanRevision.rebase(
                    plan,
                    DtoMapping.planIntent(replaced),
                    replacedBasis,
                    basis,
                    runsPerWeek,
                    start,
                    first,
                    last,
                )
            return replaced
                .copy(
                    folderId = folderId,
                    ownerId = ownerId,
                    athleteId = athleteId,
                    requestedStartDate = first.toString(),
                    basis = basis?.let(DtoMapping::progressionBasisRecord),
                    downWeekIndexes = weeks.downWeekIndexes.sorted(),
                    replacedLongestRuns =
                        PlanRevision.withChangedLongestRuns(weeks.replacedLongestRuns, plan, action.ops, start),
                    replacedVolumes = weeks.replacedVolumes,
                    guardHeldWeeks = weeks.guardHeldWeeks.sorted(),
                    stretches =
                        replaced.stretches.filter { touches(it, start, last) } +
                            DtoMapping.stretchRecord(action.stretch, Availability.UNAVAILABLE),
                    // Its capped days are judged by date, its accepted stretch's return window among them.
                    runCaps = null,
                    levels = weeks.levels?.let(DtoMapping::weekLevelsRecord),
                    revisedFrom = replaced.folderId,
                    buildPeakWeek = buildPeakWeek(replaced, basis),
                    // Only the away stretch's weeks change, so a layoff the replaced plan was not built after still returns.
                    builtOn = replaced.builtOn,
                    // The replaced folder's moves name its own workouts and events, none of which the new folder holds.
                    movedEvents = emptyMap(),
                    movedWorkouts = emptyMap(),
                    acceptedDeviations = emptyList(),
                    deletedWorkouts = emptyMap(),
                ).withGoal(action.goal)
        }

        /**
         * The fresh record of the folder [folderId] holding [replaced]'s workouts moved later as [proposal] shifted them
         * (SPEC AC 142, 224): the plan description copied; the proposal's intent, its down weeks, levels, the away and
         * limited stretches it was shifted around, each limited one with its cap, and its realigned layoff; the basis it
         * was judged by, the athlete's as of today; requested from its start; and the replaced folder as its origin. It
         * names [athleteId] and [ownerId], and the replaced goal unless the card moved it (AC 148), and none of its moves,
         * deletions or deviations, as [revisedRecord] does.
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
                    buildPeakWeek = buildPeakWeek(replaced, proposal.basis),
                    movedEvents = emptyMap(),
                    movedWorkouts = emptyMap(),
                    acceptedDeviations = emptyList(),
                    deletedWorkouts = emptyMap(),
                ).withIntent(proposal.intent, proposal.limitedSpans)
                .withGoal(proposal.goal)

        /**
         * The past-year peak a plan revised from [replaced] on [basis] keeps (too-hard COR-1): its workouts were built under
         * [replaced]'s, so the larger of that and [basis]'s; none for a record from before it was stored, as [replaced] has.
         */
        private fun buildPeakWeek(
            replaced: PlanRecord,
            basis: ProgressionBasis?,
        ): Double? = replaced.buildPeakWeek?.let { maxOf(it, basis?.peakWeek ?: 0.0) }

        /** Whether [stretch], or an away stretch's return window, shares a day with [first] through [last]. */
        private fun touches(
            stretch: StretchRecord,
            first: LocalDate,
            last: LocalDate,
        ): Boolean {
            val days = DtoMapping.stretch(stretch)
            val window = GradedReturn.window(days).takeIf { AvailabilityRules.parse(stretch.availability) == Availability.UNAVAILABLE }
            val reach = window?.last ?: days.last
            return days.first <= last && reach >= first
        }
    }
}
