package com.runningcoach.app

import com.runningcoach.data.FitnessAnchorRecord
import com.runningcoach.data.PlanOrigin
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.PlanGoal
import com.runningcoach.domain.schedule

internal object GeneratedPlanRecordMapping {
    fun planRecord(
        plan: GeneratedPlan,
        folderId: Long,
        ownerId: String,
        athleteId: String,
        revisedFrom: Long? = null,
    ): PlanRecord {
        val spec = plan.spec
        val intent = plan.intent
        val (raceDate, raceDistanceM) =
            when (val goal = spec.goal) {
                is PlanGoal.Race -> goal.date to goal.distanceM
                is PlanGoal.PostRace -> goal.race.raceDate to goal.race.raceDistanceM
                is PlanGoal.Base, PlanGoal.Maintenance -> null to null
            }
        val record =
            PlanRecord(
                folderId = folderId,
                ownerId = ownerId,
                athleteId = athleteId,
                method = spec.method.id.name,
                raceDate = raceDate?.toString(),
                raceDistanceMeters = raceDistanceM,
                requestedStartDate = spec.startDate.toString(),
                runsPerWeek = spec.runsPerWeek,
                peakCeiling = spec.volumeCeiling,
                basis = PlanIntentMapping.progressionBasisRecord(spec.basis),
                goalTimeSec = spec.goalTimeSec,
                origin = PlanOrigin.GENERATED,
                downWeekEvery = spec.downWeekEvery,
                runDays = schedule(spec).runDays.map { it.name },
                longRunDay = spec.longRunDay.name,
                revisedFrom = revisedFrom,
                postRaceVolume = spec.currentVolume.takeIf { spec.goal is PlanGoal.PostRace },
                // Zero records that the past-year peak was considered even when none was found.
                buildPeakWeek = spec.basis.peakWeek ?: 0.0,
                pacesEstimated = spec.anchorEstimated,
                fitnessAnchor =
                    spec.anchor?.let {
                        FitnessAnchorRecord(
                            source = it.source.name,
                            date = it.date.toString(),
                            distanceMeters = it.distanceM,
                            timeSeconds = it.timeSec,
                            vdot = spec.anchorVdot,
                            activityId = it.activityId,
                            projected = spec.anchorProjected,
                        )
                    },
                // Miles stay unstated for compatibility with existing records.
                distanceUnit = spec.distanceUnit.takeIf { it != DistanceUnit.MI }?.name,
                // Generated plans count running distance without walks.
                walksCounted = false,
            )
        return PlanIntentMapping.withIntent(record, intent, spec.availability.limitedSpans())
    }
}
