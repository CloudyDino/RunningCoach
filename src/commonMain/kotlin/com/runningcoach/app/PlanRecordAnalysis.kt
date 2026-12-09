package com.runningcoach.app

import com.runningcoach.data.AthleteSettings
import com.runningcoach.data.PlanRecord
import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.Analytics
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FolderSnapshot
import com.runningcoach.domain.MethodId
import com.runningcoach.domain.PlanType
import com.runningcoach.domain.PlanWorkout
import com.runningcoach.domain.RealignInput
import com.runningcoach.domain.Realigner
import com.runningcoach.domain.Revisable
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutClassifier
import com.runningcoach.domain.methodFor
import kotlinx.datetime.LocalDate

/** The athlete's own volume ceiling in [unit], metres or seconds; null for the default. */
internal fun AthleteSettings.ceiling(unit: VolumeUnit): Double? =
    when (unit) {
        VolumeUnit.DISTANCE_M -> volumeCeilingMeters
        VolumeUnit.TIME_SEC -> volumeCeilingSeconds
    }

/** These settings with the volume ceiling in [unit] set to [value]; null removes it, so the default applies. */
internal fun AthleteSettings.withCeiling(
    unit: VolumeUnit,
    value: Double?,
): AthleteSettings =
    when (unit) {
        VolumeUnit.DISTANCE_M -> copy(volumeCeilingMeters = value)
        VolumeUnit.TIME_SEC -> copy(volumeCeilingSeconds = value)
    }

/** A plan-specific ceiling override in the plan method's unit. */
internal fun PlanRecord.ceiling(unit: VolumeUnit): Double? =
    when (unit) {
        VolumeUnit.DISTANCE_M -> volumeCeilingMeters
        VolumeUnit.TIME_SEC -> volumeCeilingSeconds
    }

/** Whether [ceiling] is an explicit plan setting, including an explicit clear. */
internal fun PlanRecord.hasCeilingSetting(unit: VolumeUnit): Boolean =
    when (unit) {
        VolumeUnit.DISTANCE_M -> volumeCeilingMetersConfigured
        VolumeUnit.TIME_SEC -> volumeCeilingSecondsConfigured
    }

/** The method this record names, null for a name the app does not know. */
val PlanRecord.methodId: MethodId? get() = MethodId.entries.firstOrNull { it.name == method }

/**
 * What this record says its plan was built from, for realigning it (SPEC AC 133); null for a plan that is not realigned:
 * one not built here, a Post-race plan, a Race plan without its race, or one recorded before its run days were, which
 * therefore offers no Realign action anywhere.
 */
val PlanRecord.realignInput: RealignInput?
    get() {
        if (external || planType == PlanType.POST_RACE.name) return null
        val days = runDays ?: return null
        val longRun = longRunDay ?: return null
        val race = raceDistanceMeters.takeIf { goalRaceDate != null }
        if (planType == PlanType.RACE.name && race == null) return null
        return RealignInput(
            race,
            days.map(kotlinx.datetime.DayOfWeek::valueOf).toSet(),
            kotlinx.datetime.DayOfWeek.valueOf(longRun),
            peakCeiling,
            downWeekEvery,
            buildPeakWeek,
        )
    }

/**
 * What the Realign card realigns the plan [generated] records from, for [athleteId] under [ownerId] (SPEC AC 133, 226,
 * 227): its [realignInput], when [Realigner.realignable] says the plan, [applied] or not, is realigned for them; else null.
 * The analysis, and so the automatic card and an Away card's Realign action, and the Plan screen's action all ask it.
 */
internal fun realignInput(
    generated: PlanRecord?,
    applied: Boolean,
    athleteId: String,
    ownerId: String,
): RealignInput? =
    generated?.realignInput?.takeIf {
        Realigner.realignable(DtoMapping.planIntent(generated).planType, revisable(generated, applied, athleteId, ownerId))
    }

/** Whether this record names [athleteId] and [ownerId], those its plan was built here for (SPEC AC 61). */
fun PlanRecord.builtFor(
    athleteId: String,
    ownerId: String,
): Boolean = this.athleteId == athleteId && this.ownerId == ownerId

/**
 * Whether the plan [generated] records, built here, may be revised or realigned for [athleteId] under [ownerId]: only
 * the athlete's [applied] plan, built for them (SPEC AC 61).
 */
internal fun revisable(
    generated: PlanRecord?,
    applied: Boolean,
    athleteId: String,
    ownerId: String,
): Revisable =
    when {
        generated == null -> Revisable.NOT_BUILT_HERE
        !applied -> Revisable.NOT_APPLIED
        !generated.builtFor(athleteId, ownerId) -> Revisable.OTHER_ATHLETE
        else -> Revisable.YES
    }

/** The method a plan with this record is read under: the one it names, else Daniels, also with no record. */
val PlanRecord?.trainingMethod: TrainingMethod get() = this?.methodId?.let(::methodFor) ?: DanielsMethod()

/**
 * The unit a plan with this record is written in (QA-6): the one it names, else miles, the unit of every plan written
 * before units were stored, of an external plan and with no record.
 */
val PlanRecord?.planUnit: DistanceUnit get() =
    this?.distanceUnit?.let { u -> DistanceUnit.entries.firstOrNull { it.name == u } }
        ?: DistanceUnit.MI

/**
 * Whether a plan with this record measures its volume with walks counted ([com.runningcoach.domain.AnalysedPlan.walksCounted],
 * COR-1): unless the record says its plan was sized in running distance, as every plan generated since QA-24 is. A plan
 * written before, an external plan and one with no record count them, as they were sized or are read.
 */
val PlanRecord?.walksCountedIn: Boolean get() = this?.walksCounted != false

/**
 * The weekly runs [plan]'s rules judge it at: [record]'s, else its busiest week's count. An empty folder has no runs to
 * share a week's volume between; one keeps the per-run division defined.
 */
internal fun runsPerWeek(
    record: PlanRecord?,
    plan: AnalysedPlan?,
): Int = (record?.runsPerWeek ?: plan?.let { p -> (0 until p.weekCount).maxOfOrNull { p.week(it).size } } ?: 1).coerceAtLeast(1)

/**
 * The ceiling rule 1 holds [plan] to, in [unit]. As the analysis reads it (SPEC AC 147): [settings]' override, else for
 * the [applied] plan the peak its [record] stores, else that plan's highest week; a plan that is not applied sets none.
 * A plan's own checks ([asBuilt]: the plan builder's, and a move's rule table, move SPEC AC 56) hold a generated plan to
 * the ceiling it was built under, its record's stored peak, applied or not and whatever the override; an external plan,
 * or a generated one whose record predates stored peaks, is held to the analysis's (move SPEC AC 64).
 */
internal fun planCeiling(
    settings: AthleteSettings,
    unit: VolumeUnit,
    plan: AnalysedPlan?,
    applied: Boolean,
    record: PlanRecord?,
    asBuilt: Boolean = false,
): Double? =
    record?.takeIf { asBuilt && !it.external }?.peakCeiling
        ?: run {
            val generatedApplied = record?.takeIf { applied && !it.external }
            val shared = generatedApplied?.takeIf { it.hasCeilingSetting(unit) }
            shared?.ceiling(unit) ?: Analytics.effectiveCeiling(
                settings.ceiling(unit).takeUnless { generatedApplied != null },
                plan?.takeIf { applied },
                record?.peakCeiling,
            )
        }

/** Classifies a folder without restoring workouts recorded as deleted, even if they remain in the remote folder. */
internal fun classifyPlan(
    folder: FolderSnapshot,
    workouts: List<PlanWorkout>,
    record: PlanRecord?,
    method: TrainingMethod = record.trainingMethod,
): AnalysedPlan =
    WorkoutClassifier.classify(
        folder,
        workouts.filterNot { it.id in record?.recordedDeletions.orEmpty() },
        method,
        record?.goalRaceDate?.let(LocalDate::parse),
        requestedStartDate = record?.requestedStartDate?.let(LocalDate::parse),
        external = record?.external ?: true,
        distanceUnit = record.planUnit,
        walksCounted = record.walksCountedIn,
    )
