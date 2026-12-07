package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.ProgressionBasis
import com.runningcoach.domain.SuggestionAction
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/** [RevisionService.revisedRecord] for desktop tests that hold `java.time` dates. */
internal fun RevisionService.Companion.revisedRecord(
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
): PlanRecord =
    revisedRecord(
        replaced,
        plan,
        folderId,
        start.toKotlinLocalDate(),
        first.toKotlinLocalDate(),
        today.toKotlinLocalDate(),
        workouts,
        action,
        basis,
        runsPerWeek,
        athleteId,
        ownerId,
    )
