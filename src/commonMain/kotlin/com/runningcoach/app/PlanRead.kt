package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanRevision
import com.runningcoach.domain.PlanWorkout
import kotlinx.datetime.LocalDate

/**
 * What a change to the workouts of a plan folder reads for [athleteId] (move SPEC AC 6–10; availability SPEC AC 82–84):
 * the [folder], its [workouts] as listed and as the analysis classifies them ([plan]), its [record], the athlete's
 * [settings], whether it is their [applied] plan, their own [today] (null without a valid time zone), and another
 * connected athlete it is also applied to ([sharedWith]), if any.
 */
internal class PlanRead(
    val athleteId: String,
    val folder: FolderSnapshot,
    val workouts: List<PlanWorkout>,
    val plan: AnalysedPlan,
    val record: PlanRecord?,
    val settings: AthleteSettings,
    val applied: Boolean,
    val appliedPlan: AppliedPlanRef,
    val today: LocalDate?,
    val sharedWith: String?,
    private val names: Map<String, String>,
) {
    /** Athlete [id]'s name as stored, else the id. */
    fun name(id: String): String = names[id] ?: id
}

/** Folder [folderId] read for [athleteId] as a [PlanRead]; null when the owner's folders do not list it. */
internal suspend fun CalendarEditSession.readPlan(
    folderId: Long,
    athleteId: String,
): PlanRead? {
    val shared = sharedPlanRead(folderId, athleteId) ?: return null
    return PlanRead(
        shared.athleteId,
        shared.folder,
        shared.workouts,
        shared.plan,
        shared.record,
        shared.settings,
        shared.applied,
        shared.appliedPlan,
        shared.today,
        shared.sharedWith,
        shared.names,
    )
}

/** Whether [athleteId] has a run dated [today], their own today, after which today's workout stays (REQUEST 14). */
internal suspend fun CalendarEditSession.ranToday(
    today: LocalDate,
    athleteId: String,
): Boolean = PlanRevision.firstChangeableDay(today, analysisActivities(today, today, athleteId = athleteId)) != today
