package com.runningcoach.app

import com.runningcoach.domain.PlanWorkout

/** A folder with an unresolved plan write's name and start: its [workoutCount], and whether it is [applied] or [recorded]. */
internal class FolderCandidate(
    val id: Long,
    val workoutCount: Int,
    val applied: Boolean,
    val recorded: Boolean,
)

/** Whether fresh reads found an unresolved request's result. */
internal sealed interface PlanWriteMatch {
    data class Found(
        val id: Long,
    ) : PlanWriteMatch

    /** Not there: the request may still arrive. */
    data object Missing : PlanWriteMatch

    /** Something is there that may not be this write's, so it can't be told. */
    data class Unclear(
        val reason: String,
    ) : PlanWriteMatch
}

/**
 * How a browser plan write recognises its own results and what it may remove. [SafePlanWriteMatching] is the only
 * production one; tests replace it to show that each of its checks is needed.
 */
internal interface PlanWriteMatching {
    /** The folder among [candidates], all with [pending]'s name and start, that its folder POST created. */
    fun folder(
        pending: PendingPlanWrite,
        candidates: List<FolderCandidate>,
    ): PlanWriteMatch

    /** The workout among [extra], those of the folder the write hasn't recorded, that its next workout POST created. */
    fun workout(
        pending: PendingPlanWrite,
        extra: List<PlanWorkout>,
    ): PlanWriteMatch

    /**
     * Which of [left], the removals not yet made, are kept: those not among [eligible], the replaced workouts that may be
     * removed now, or all of them when the athlete's time zone is unknown ([eligible] null).
     */
    fun kept(
        pending: PendingPlanWrite,
        left: List<Long>,
        eligible: List<Long>?,
    ): List<Long>

    /** Which of [replaced], the replaced plan's workouts that may be removed now, the write removes. */
    fun removals(
        pending: PendingPlanWrite,
        replaced: List<Long>,
    ): List<Long>
}

internal object SafePlanWriteMatching : PlanWriteMatching {
    override fun folder(
        pending: PendingPlanWrite,
        candidates: List<FolderCandidate>,
    ): PlanWriteMatch {
        val only = candidates.singleOrNull()
        return when {
            candidates.isEmpty() -> PlanWriteMatch.Missing
            only == null -> PlanWriteMatch.Unclear("several folders are named ${pending.folderName}")
            // This write sends no workout before it records its folder, so the folder it created is empty and unknown.
            only.workoutCount > 0 || only.applied || only.recorded ->
                PlanWriteMatch.Unclear("a folder named ${pending.folderName} already holds a plan; it may not be this write's")
            else -> PlanWriteMatch.Found(only.id)
        }
    }

    override fun workout(
        pending: PendingPlanWrite,
        extra: List<PlanWorkout>,
    ): PlanWriteMatch {
        val expected = pending.workouts[pending.workoutIds.size]
        val only = extra.singleOrNull()
        return when {
            extra.isEmpty() -> PlanWriteMatch.Missing
            only != null && only.day == expected.day && only.name == expected.name -> PlanWriteMatch.Found(only.id)
            else -> PlanWriteMatch.Unclear("folder ${pending.folderId} holds other workouts")
        }
    }

    override fun kept(
        pending: PendingPlanWrite,
        left: List<Long>,
        eligible: List<Long>?,
    ): List<Long> = if (eligible == null) left else left.filter { it !in eligible }

    override fun removals(
        pending: PendingPlanWrite,
        replaced: List<Long>,
    ): List<Long> = replaced.filter { it in pending.confirmedEvents }
}
