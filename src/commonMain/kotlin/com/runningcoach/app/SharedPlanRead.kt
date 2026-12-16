package com.runningcoach.app

import com.runningcoach.data.AppPreferences
import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.data.PreferenceResources
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AppliedPlanRef
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import kotlinx.datetime.LocalDate

/** Fresh plan state used to check a reviewed move or deletion. */
internal class SharedPlanRead(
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
    val names: Map<String, String>,
)

internal suspend fun AnalysisSession.sharedPlanRead(
    folderId: Long,
    athleteId: String,
): SharedPlanRead? {
    val planDto = verificationTrainingPlan(athleteId)
    val folder = ownerFolders().firstOrNull { it.id == folderId }?.takeIf { it.isOwnedBy(analysisOwnerId) } ?: return null
    val workouts = folderWorkouts(folderId)
    val sharedWith =
        analysisAthleteIds.filter { it != athleteId }.firstOrNull {
            verificationTrainingPlan(it).trainingPlanId == folderId
        }
    val resources = preferenceReadResources(athleteId, analysisOwnerId, folderId)
    val initial =
        try {
            verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
        } catch (e: PreferencesException) {
            AppPreferences().takeIf { e.missing } ?: throw e
        }
    val nameIds =
        setOfNotNull(
            athleteId,
            sharedWith,
            initial.plans[folderId.toString()]?.takeIf { it.ownerId == analysisOwnerId }?.athleteId,
        )
    val nameResources = resources + nameIds.map(PreferenceResources::athlete)
    val prefs =
        if (nameResources == resources) {
            initial
        } else {
            try {
                verificationPreferences.preferencesIo("read") { it.loadScoped(nameResources) }
            } catch (e: PreferencesException) {
                AppPreferences().takeIf { e.missing } ?: throw e
            }
        }
    val record = prefs.plans[folderId.toString()]?.takeIf { it.ownerId == analysisOwnerId }
    val appliedStart = planDto.trainingPlanStartDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    return SharedPlanRead(
        athleteId,
        folder,
        workouts,
        AnalysisService.classify(folder, workouts, record),
        record,
        prefs.settings(athleteId),
        planDto.trainingPlanId == folderId,
        AppliedPlanRef(planDto.trainingPlanId, appliedStart),
        analysisAthleteToday(planDto),
        sharedWith,
        prefs.athleteNames.filterKeys { it in nameIds },
    )
}
