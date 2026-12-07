package com.runningcoach.domain

import com.runningcoach.domain.MoveCheck.volumeInWeekOf
import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toKotlinLocalDate
import java.time.LocalDate

/**
 * What deleting plan workout [workoutId] of [plan] is checked against (availability SPEC AC 80, 81, 87–90): the
 * athlete's [today] and whether they have completed a run today ([completedRunToday]); the plan's [raceDate], stored
 * [intent] and whether its record is [external]; and what its rule-table checks hold it to, as a move's are
 * ([MoveCheckInput]): [runsPerWeek], the [effectiveCeiling] and the progression [basis].
 */
data class DeleteCheckInput(
    val plan: AnalysedPlan,
    val workoutId: Long,
    val today: LocalDate,
    val completedRunToday: Boolean,
    val raceDate: LocalDate?,
    val intent: PlanIntent,
    val external: Boolean,
    val runsPerWeek: Int,
    val effectiveCeiling: Double?,
    val basis: ProgressionBasis,
)

/**
 * A deletion's verdict: the [hardBlocks] that forbid it, the planned volume of the workout's Monday–Sunday week with and
 * without it ([weekVolume], in [volumeUnit]; null when the workout is not in the plan), and each plan-check rule
 * finding the plan without it has that the plan with it does not ([violations]). A violation only warns: the user
 * deletes anyway, and it is stored as accepted for the workout in [MoveViolation.workoutIds] (AC 110).
 */
data class DeleteCheckResult(
    val hardBlocks: List<String>,
    val weekVolume: MoveWeekVolume?,
    val violations: List<MoveViolation>,
    val volumeUnit: VolumeUnit,
)

/** Checks the deletion of one plan workout before anything is written (availability SPEC AC 87–90). Pure. */
object DeleteCheck {
    fun check(input: DeleteCheckInput): DeleteCheckResult {
        val unit = input.plan.method.volumeUnit
        // Both plans are classified alike, so only the deletion separates their findings.
        val current = MoveCheck.reclassify(input.plan, input.plan.workouts.map { it.workout }, input.raceDate, input.external)
        val target =
            current.workouts.firstOrNull { it.workout.id == input.workoutId }
                ?: return DeleteCheckResult(listOf(MoveCheck.NOT_IN_PLAN), null, emptyList(), unit)
        val blocks =
            buildList {
                if (target.date < input.today.toKotlinLocalDate()) add(MoveCheck.PAST)
                if (target.kind == WorkoutKind.RACE) add(MoveCheck.RACE_FIXED)
                if (input.completedRunToday && target.date == input.today.toKotlinLocalDate()) add(MoveCheck.RAN_TODAY)
            }
        val without =
            MoveCheck.reclassify(
                input.plan,
                current.workouts.filter { it !== target }.map { it.workout },
                input.raceDate,
                input.external,
            )
        val rules =
            RuleTableInput(
                input.today,
                input.runsPerWeek,
                input.effectiveCeiling,
                input.raceDate,
                input.basis,
                input.external,
                input.intent,
            )
        val violations =
            MoveCheck.newFindings(rules, current, without) { finding, detail ->
                // Stored for one workout: one the finding is about; else, for a finding about no workout, one of its week, or,
                // for one on the plan as a whole (rule 5's), the plan's next after the deleted one, so every listed finding is
                // stored (AC 110, COR-2) and answers for its findings that name no workout (PlanDeviations.acknowledges).
                val week = without.workouts.filter { mondayOnOrBefore(it.date).toJavaLocalDate() == finding.weekMonday }
                val slot =
                    week.firstOrNull()
                        ?: without.workouts.firstOrNull { it.date >= target.date }
                        ?: without.workouts.lastOrNull()
                setOfNotNull(detail.workouts.keys.minOrNull() ?: slot?.workout?.id)
            }
        val monday = mondayOnOrBefore(target.date).toJavaLocalDate()
        return DeleteCheckResult(
            blocks,
            MoveWeekVolume(monday, current.volumeInWeekOf(monday), without.volumeInWeekOf(monday)),
            violations,
            unit,
        )
    }
}
