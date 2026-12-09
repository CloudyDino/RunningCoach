package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.data.loadScoped
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout

/** The folder an analysis read, read again unchanged: the [folder], its [workouts] and its stored [record]. */
internal class AnalysedRead(
    val folder: FolderSnapshot,
    val workouts: List<PlanWorkout>,
    val record: PlanRecord?,
)

/** Owner-scoped folder lists may omit athleteId; if present, it must confirm the owner. */
internal fun FolderSnapshot.isOwnedBy(ownerId: String): Boolean = (athleteId ?: ownerId) == ownerId

/**
 * [ctx]'s folder read again for [athleteId]: null when it is gone, or when its start date, any of its workouts (notes
 * included), the athlete's settings (all but the rejected fingerprints, [forAccept]) or the folder's record changed since
 * the analysis. Every Accept path calls it under the athlete's write lock, so nothing it checked changes before it writes.
 */
internal suspend fun AnalysisSession.analysedFolder(
    ctx: AcceptContext,
    athleteId: String,
): AnalysedRead? {
    val folder = ownerFolders().firstOrNull { it.id == ctx.folderId }?.takeIf { it.isOwnedBy(analysisOwnerId) } ?: return null
    val workouts = folderWorkouts(folder.id)
    if (folder.startDate != ctx.preEditStartDate || workouts != ctx.analysedWorkouts) return null
    val resources =
        preferenceReadResources(athleteId, verificationOwnerId, ctx.folderId) +
            analysisAvailabilityReservation(athleteId, ctx.analysedToday)
    val prefs = verificationPreferences.preferencesIo("read") { it.loadScoped(resources) }
    val record = prefs.plans[ctx.folderId.toString()]
    if (prefs.settings(athleteId).forAccept() != ctx.analysedSettings || record != ctx.analysedRecord) return null
    return AnalysedRead(folder, workouts, record)
}
