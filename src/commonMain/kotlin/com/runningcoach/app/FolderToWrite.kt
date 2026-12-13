package com.runningcoach.app

import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AcceptedDeviation
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.FolderWorkout
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.folderWorkouts
import kotlinx.datetime.LocalDate

/**
 * A plan folder to write: its [name], Monday [folderStart] and requested [startDate], its [workouts], the [method] and
 * [raceDate] it is verified against, and the [record] stored for it once created, given its folder id, holding the
 * accepted [deviations] a revision carries, each stored for the created workout at its index in [workouts], and its
 * targets for those at their indexes by [deviationSlots] (old workout id to index, `DeviationCarry.heldAt`; move SPEC
 * AC 147, 148). A generated plan, a plan revised from the applied one and a realigned plan are each written as one.
 * A folder that [revises] a plan is written only while that plan is applied, in its place once confirmed.
 * [preflight] runs first under the athlete's write lock: a message it returns refuses the write with it.
 */
data class FolderToWrite(
    val name: String,
    val folderStart: LocalDate,
    val startDate: LocalDate,
    val workouts: List<FolderWorkout>,
    val method: TrainingMethod,
    val raceDate: LocalDate?,
    val record: (folderId: Long) -> PlanRecord,
    val revises: Long? = null,
    val preflight: (suspend () -> String?)? = null,
    val deviations: List<IndexedValue<AcceptedDeviation>> = emptyList(),
    val deviationSlots: Map<Long, Int> = emptyMap(),
    val startingCtl: Int? = null,
    val startingAtl: Int? = null,
) {
    companion object {
        /** [plan] as a folder to write, named, dated and verified as its spec says. */
        fun of(
            plan: GeneratedPlan,
            startingCtl: Int? = null,
            startingAtl: Int? = null,
            record: (folderId: Long) -> PlanRecord,
        ): FolderToWrite {
            val spec = plan.spec
            return FolderToWrite(
                name = spec.name,
                folderStart = spec.folderStart,
                startDate = spec.startDate,
                workouts = plan.folderWorkouts(),
                method = spec.method,
                raceDate = spec.raceDate,
                record = record,
                startingCtl = startingCtl,
                startingAtl = startingAtl,
            )
        }

        /** A realigned plan's shifted workouts as a folder to write. */
        fun of(
            plan: AnalysedPlan,
            raceDate: LocalDate?,
            startingCtl: Int? = null,
            startingAtl: Int? = null,
            record: (folderId: Long) -> PlanRecord,
        ): FolderToWrite =
            FolderToWrite(
                name = plan.folder.name,
                folderStart = checkNotNull(plan.folder.startDate) { "A plan to write starts on a Monday" },
                startDate = checkNotNull(plan.requestedStartDate) { "A plan to write has its requested start" },
                workouts = plan.folderWorkouts(),
                method = plan.method,
                raceDate = raceDate,
                record = record,
                startingCtl = startingCtl,
                startingAtl = startingAtl,
            )
    }
}
