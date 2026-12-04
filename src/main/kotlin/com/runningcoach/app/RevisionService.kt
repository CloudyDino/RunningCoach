package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RevisionNames
import com.runningcoach.domain.Suggestion
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.leadInWeeks
import com.runningcoach.domain.mondayOnOrBefore
import com.runningcoach.domain.weekIndexFrom
import java.time.LocalDate

/**
 * Writes the plans an Away card revises (SPEC AC 69–72, 215, 219, 225): the applied plan's workouts after today with the
 * card's changes, in a new folder applied through [PlanWriter]'s replace prompt, with a fresh record. Nothing that exists
 * in intervals.icu is written to, and nothing is removed (AC 71).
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
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == ctx.folderId } ?: return failure(CHANGED)
        val workouts = ctx.analysedWorkouts
        val dated =
            when (val calendar = CalendarMapper.folderCalendar(folder.copy(startDate = ctx.preEditStartDate), workouts)) {
                is FolderCalendar.Aligned -> calendar.dated
                is FolderCalendar.Misaligned -> return failure(calendar.error)
            }
        val today = session.today(session.trainingPlan(athleteId))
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
        val ownerId = session.ownerId
        val revision =
            FolderToWrite(
                name = RevisionNames.name(folder.name, REVISED, today, folders.map { it.name }.toSet()),
                folderStart = start,
                startDate = tomorrow,
                workouts = revised,
                method = ctx.method,
                raceDate = ctx.raceDate,
                record = { folderId ->
                    revisedRecord(replaced, plan, folderId, start, tomorrow, revised, action, ctx.athleteBasis, athleteId, ownerId)
                },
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
        return OTHER_ATHLETE.takeUnless { record.athleteId == athleteId && record.ownerId == session.ownerId }
    }

    companion object {
        /** The verb in a revised folder's name (SPEC AC 70). */
        const val REVISED = "revised"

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
         * as of today; the replaced down weeks re-based to [start]; the levels of the same calendar weeks (AC 219); the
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
            athleteId: String,
            ownerId: String,
        ): PlanRecord {
            val replacedStart = checkNotNull(plan.folder.startDate)
            val shift = { index: Int -> weekIndexFrom(start, replacedStart.plusWeeks(index.toLong())) }
            val rebased = { byWeek: Map<Int, Double> -> byWeek.mapKeys { shift(it.key) }.filterKeys { it >= 0 } }
            val last = maxOf(tomorrow, workouts.maxOfOrNull { it.date } ?: tomorrow)
            val goal = action.goal
            return replaced.copy(
                folderId = folderId,
                ownerId = ownerId,
                athleteId = athleteId,
                requestedStartDate = tomorrow.toString(),
                basis = basis?.let(DtoMapping::progressionBasisRecord),
                goalTimeSec = goal?.goalSec ?: replaced.goalTimeSec,
                goalBeforeLayoff = goal?.from?.let(DtoMapping::goalBeforeLayoffRecord) ?: replaced.goalBeforeLayoff,
                downWeekIndexes = replaced.downWeekIndexes.map(shift).filter { it >= 0 },
                replacedLongestRuns = rebased(replaced.replacedLongestRuns),
                replacedVolumes = rebased(replaced.replacedVolumes),
                stretches =
                    replaced.stretches.filter { touches(it, start, last) } +
                        DtoMapping.stretchRecord(action.stretch, Availability.UNAVAILABLE),
                // Its capped days are judged by date, its accepted stretch's return window among them.
                runCaps = null,
                levels = levels(replaced, plan, start, tomorrow, last)?.let { WeekLevelsRecord(it.beforeWeek1, it.weeks) },
                revisedFrom = replaced.folderId,
            )
        }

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

        /**
         * The levels of the revised folder from [start] through [last], requested from [tomorrow], rebased from the
         * replaced record's stored levels, or those rule 1 recomputes for [plan] from its basis (SPEC AC 219).
         */
        private fun levels(
            replaced: PlanRecord,
            plan: AnalysedPlan,
            start: LocalDate,
            tomorrow: LocalDate,
            last: LocalDate,
        ): WeekLevels? {
            val step = ProgressionRule.perSessionStep(plan.method.volumeUnit, plan.paces[Zone.E]?.fastSecPerMi)
            val fullWeeks = (plan.weekCount - plan.leadInWeeks).coerceAtLeast(1)
            val levels =
                DtoMapping.planIntent(replaced).levels
                    ?: replaced.runsPerWeek?.let { runs ->
                        replaced.basis?.let { ProgressionRule.levels(DtoMapping.progressionBasis(it), runs, step, fullWeeks) }
                    }
                    ?: return null
            val leadIn = leadInWeeks(start, tomorrow)
            return PlanRevision.rebaseLevels(
                levels,
                checkNotNull(plan.folder.startDate).plusWeeks(plan.leadInWeeks.toLong()),
                start.plusWeeks(leadIn.toLong()),
                (weekIndexFrom(start, last) + 1 - leadIn).coerceAtLeast(0),
            )
        }
    }
}
