package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.PlanWorkout
import kotlinx.coroutines.withContext
import kotlinx.datetime.toKotlinLocalDate

/** The folder an analysis read, read again unchanged: the [folder], its [workouts] and its stored [record]. */
internal class AnalysedRead(
    val folder: FolderSnapshot,
    val workouts: List<PlanWorkout>,
    val record: PlanRecord?,
)

/**
 * [ctx]'s folder read again for [athleteId]: null when it is gone, or when its start date, any of its workouts (notes
 * included), the athlete's settings (all but the rejected fingerprints, [forAccept]) or the folder's record changed since
 * the analysis. Every Accept path calls it under the athlete's write lock, so nothing it checked changes before it writes.
 */
internal suspend fun AthleteSession.analysedFolder(
    ctx: AcceptContext,
    athleteId: String,
): AnalysedRead? {
    val folder = ownerFolders().firstOrNull { it.id == ctx.folderId } ?: return null
    val workouts = folderWorkouts(folder.id)
    if (folder.startDate != ctx.preEditStartDate?.toKotlinLocalDate() || workouts != ctx.analysedWorkouts) return null
    val prefs = withContext(services.ioDispatcher) { services.prefs.load() }
    val record = prefs.plans[ctx.folderId.toString()]
    if (prefs.settings(athleteId).forAccept() != ctx.analysedSettings || record != ctx.analysedRecord) return null
    return AnalysedRead(folder, workouts, record)
}
