package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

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
internal suspend fun AthleteSession.readPlan(
    folderId: Long,
    athleteId: String,
): PlanRead? {
    val planDto = trainingPlan(athleteId)
    val folder = ownerFolders().firstOrNull { it.id == folderId } ?: return null
    val workouts = folderWorkouts(folderId)
    val prefs = services.preferencesIo("read") { it.load() }
    // A record kept for another account's folder of the same id is no record of this one.
    val record = prefs.plans[folderId.toString()]?.takeIf { it.ownerId == ownerId }
    val sharedWith = athleteIds.filter { it != athleteId }.firstOrNull { trainingPlan(it).trainingPlanId == folderId }
    val appliedStart = planDto.trainingPlanStartDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    return PlanRead(
        athleteId,
        folder,
        workouts,
        AnalysisService.classify(folder, workouts, record),
        record,
        prefs.settings(athleteId),
        planDto.trainingPlanId == folderId,
        AppliedPlanRef(planDto.trainingPlanId, appliedStart?.toKotlinLocalDate()),
        athleteToday(planDto),
        sharedWith,
        prefs.athleteNames,
    )
}

/** Whether [athleteId] has a run dated [today], their own today, after which today's workout stays (REQUEST 14). */
internal suspend fun AthleteSession.ranToday(
    today: LocalDate,
    athleteId: String,
): Boolean = firstChangeableDay(today, athleteId) != today
