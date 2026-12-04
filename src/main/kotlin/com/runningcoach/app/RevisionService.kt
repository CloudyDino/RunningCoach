package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.StretchRecord
import com.runningcoach.data.WeekLevelsRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Availabilities
import com.runningcoach.domain.Availability
import com.runningcoach.domain.CalendarMapper
import com.runningcoach.domain.DateStretch
import com.runningcoach.domain.FolderCalendar
import com.runningcoach.domain.FolderStartPolicy
import com.runningcoach.domain.GradedReturn
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.RevisedWorkout
import com.runningcoach.domain.RevisionNames
import com.runningcoach.domain.SuggestionAction
import com.runningcoach.domain.WeekLevels
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.Zone
import com.runningcoach.domain.leadInWeeks
import com.runningcoach.domain.weekIndexFrom
import kotlinx.coroutines.withContext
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
     * Writes the plan [action] revises for [athleteId] from the folder [ctx] analysed, read back unchanged since: its
     * workouts after today with the card's ops, keeping their dates, in a folder named for today's revision from the
     * Monday on or before tomorrow, applied in place of the current plan once [replaceConfirmed] for [confirmedPlanId]
     * (SPEC AC 69, 70). Its record is [revisedRecord]'s. A plan, setting or record changed since the analysis is a
     * preflight failure, as is a plan not built here (AC 75); nothing is written then or before the replace prompt.
     */
    suspend fun acceptAway(
        action: SuggestionAction.ReviseForAway,
        ctx: AcceptContext,
        athleteId: String,
        replaceConfirmed: Boolean,
        confirmedPlanId: Long? = null,
    ): CreateResult {
        val replaced = ctx.analysedRecord?.takeUnless { it.external } ?: return failure(NOT_BUILT_HERE)
        val folders = session.ownerFolders()
        val folder = folders.firstOrNull { it.id == ctx.folderId } ?: return failure(CHANGED)
        val workouts = session.folderWorkouts(folder.id)
        val prefs = withContext(session.services.ioDispatcher) { session.services.prefs.load() }
        val unchanged =
            folder.startDate == ctx.preEditStartDate &&
                workouts == ctx.analysedWorkouts &&
                prefs.settings(athleteId).forAccept() == ctx.analysedSettings &&
                prefs.plans[ctx.folderId.toString()] == replaced
        if (!unchanged) return failure(CHANGED)
        val dated =
            when (val calendar = CalendarMapper.folderCalendar(folder, workouts)) {
                is FolderCalendar.Aligned -> calendar.dated
                is FolderCalendar.Misaligned -> return failure(calendar.error)
            }
        val today = session.today(session.trainingPlan(athleteId))
        val tomorrow = today.plusDays(1)
        val start = PlanRevision.folderStart(today, FOLDER_START)
        val revised = PlanRevision.workouts(dated, action.ops, today, start)
        val plan =
            WorkoutClassifier.classify(
                folder,
                workouts,
                ctx.method,
                ctx.raceDate,
                requestedStartDate = replaced.requestedStartDate?.let(LocalDate::parse),
            )
        val revision =
            RevisionToWrite(
                name = RevisionNames.name(folder.name, REVISED, today, folders.map { it.name }.toSet()),
                folderStart = start,
                startDate = tomorrow,
                workouts = revised,
                method = ctx.method,
                raceDate = ctx.raceDate,
                record = { folderId -> revisedRecord(replaced, plan, folderId, start, tomorrow, revised, action, ctx.athleteBasis) },
            )
        return writer.createRevision(revision, replaceConfirmed, confirmedPlanId, athleteId)
    }

    companion object {
        /** Where revised folders start: Manual check M1 found applying from a past Monday keeps every past event. */
        val FOLDER_START: FolderStartPolicy = FolderStartPolicy.MONDAY_ON_OR_BEFORE_TOMORROW

        /** The verb in a revised folder's name (SPEC AC 70). */
        const val REVISED = "revised"

        /** [CreateResult.Failure.message] when the plan, its settings or its record changed since the analysis. */
        const val CHANGED = "the plan changed since the analysis; it is being analysed again"

        /** [CreateResult.Failure.message] for a plan with no record of being built here (SPEC AC 75). */
        const val NOT_BUILT_HERE = "the plan was not built in RunningCoach, so it is not revised here"

        private fun failure(message: String) = CreateResult.Failure(PlanWriter.PREFLIGHT_CALL, message)

        /**
         * The fresh record of the folder [folderId] revised from [replaced], the record of [plan], from [start] with
         * [workouts] and the requested start [tomorrow] (SPEC AC 72): the plan description copied; the athlete's [basis]
         * as of today; the replaced down weeks re-based to [start]; the levels of the same calendar weeks (AC 219); the
         * replaced away and limited stretches touching the folder or, for an away one, its return window, with the
         * accepted stretch; the card's moved goal when it has one (AC 215); and the replaced folder as its origin.
         */
        internal fun revisedRecord(
            replaced: PlanRecord,
            plan: AnalysedPlan,
            folderId: Long,
            start: LocalDate,
            tomorrow: LocalDate,
            workouts: List<RevisedWorkout>,
            action: SuggestionAction.ReviseForAway,
            basis: ProgressionBasis?,
        ): PlanRecord {
            val replacedStart = checkNotNull(plan.folder.startDate)
            val shift = { index: Int -> weekIndexFrom(start, replacedStart.plusWeeks(index.toLong())) }
            val rebased = { byWeek: Map<Int, Double> -> byWeek.mapKeys { shift(it.key) }.filterKeys { it >= 0 } }
            val last = maxOf(tomorrow, workouts.maxOfOrNull { it.date } ?: tomorrow)
            val goal = action.goal
            return replaced.copy(
                folderId = folderId,
                requestedStartDate = tomorrow.toString(),
                basis = basis?.let(DtoMapping::progressionBasisRecord),
                goalTimeSec = goal?.goalSec ?: replaced.goalTimeSec,
                goalBeforeLayoff = goal?.from?.let(DtoMapping::goalBeforeLayoffRecord) ?: replaced.goalBeforeLayoff,
                downWeekIndexes = replaced.downWeekIndexes.map(shift).filter { it >= 0 },
                replacedLongestRuns = rebased(replaced.replacedLongestRuns),
                replacedVolumes = rebased(replaced.replacedVolumes),
                stretches =
                    replaced.stretches.filter { touches(it, start, last) } +
                        StretchRecord(action.stretch.first.toString(), action.stretch.last.toString(), Availability.UNAVAILABLE.name),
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
            val days = DateStretch(LocalDate.parse(stretch.first), LocalDate.parse(stretch.last))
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
