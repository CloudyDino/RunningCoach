package com.runningcoach.domain

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** A workout read back from a plan folder; [day] is its offset from the folder start, [doc] null when unparsed. */
data class PlanWorkout(
    val id: Long,
    val folderId: Long,
    val day: Int,
    val name: String,
    val description: String?,
    val doc: WorkoutDoc?,
)

/** A plan folder; [startDate] is null when intervals.icu stores none. */
data class FolderSnapshot(
    val id: Long,
    val name: String,
    val startDate: LocalDate?,
)

/**
 * A dated workout with its kind and per-zone volume. [volume] is in the plan method's unit; [zoneDistanceM] and
 * [zoneTimeSec] hold only the zones the workout has leaves in.
 */
data class ClassifiedWorkout(
    val workout: PlanWorkout,
    val date: LocalDate,
    val weekIndex: Int,
    val kind: WorkoutKind,
    val zoneDistanceM: Map<Zone, Double>,
    val zoneTimeSec: Map<Zone, Double>,
    val volume: Double,
    val hasHillSprints: Boolean,
    val hasStrides: Boolean,
    val fullyEncodable: Boolean,
)

/**
 * A folder's workouts classified under [method], in folder order; week 0 starts on the folder start date. [paces] are
 * the plan's own paces by zone ([WorkoutClassifier.labelledPaces]), which edits to it are written at.
 */
data class AnalysedPlan(
    val folder: FolderSnapshot,
    val method: TrainingMethod,
    val paces: Map<Zone, PaceBand>,
    val workouts: List<ClassifiedWorkout>,
    /** The bands the plan was classified against when a caller supplied them (the pace-based [WorkoutClassifier.classify]). */
    val bands: MethodBands? = null,
    /** The plan's stored start date, null when none is stored, so the plan starts on its folder start (SPEC AC 136). */
    val requestedStartDate: LocalDate? = null,
    /**
     * Whether the plan is external, not one RunningCoach generated (no [PlanIntent]): its race week keeps its fallback
     * long run ([WorkoutClassifier.classify]).
     */
    val external: Boolean = false,
    /**
     * The unit the plan is written in (QA-6): the titles, distance steps and paces its edits write, and the unit its
     * reasons state distances in. A plan stored without one, and an external plan, is in miles.
     */
    val distanceUnit: DistanceUnit = DistanceUnit.MI,
    /**
     * Whether a walk's distance counts in the plan's volume ([LeafStep.volume]): true for a plan whose record predates
     * QA-24, whose runs were sized with their walk backs counted, and for an external plan; false for one RunningCoach
     * generated since, sized in running distance (COR-1). Every reading of the plan, and every edit to it, measures so.
     */
    val walksCounted: Boolean = false,
    /**
     * Whether a step's label, when it names a zone, decides it before its pace does ([WorkoutClassifier.classifyCalendar]):
     * a calendar schedule's steps are zoned so, the pace against [bands] reading only an unlabelled one.
     */
    val labelsFirst: Boolean = false,
) {
    val weekCount: Int = (workouts.maxOfOrNull { it.weekIndex } ?: -1) + 1

    /**
     * 1 when [requestedStartDate] falls after the folder start within week 0, so week 0 is a partial lead-in before
     * full week 1, else 0: the plan generator's `PlanSpec.leadInWeeks` read back from the folder (SPEC AC 134).
     */
    val leadInWeeks: Int = folder.startDate?.let { leadInWeeks(it, requestedStartDate) } ?: 0

    // Built once so per-week lookups across the plan stay linear in workouts, not weeks × workouts.
    private val byWeek: Map<Int, List<ClassifiedWorkout>> = workouts.groupBy { it.weekIndex }

    fun week(i: Int): List<ClassifiedWorkout> = byWeek[i].orEmpty()

    /** Week [i]'s volume in the method's unit. */
    fun weekVolume(i: Int): Double = week(i).sumOf { it.volume }
}

/**
 * 1 when a plan applied from [folderStart] was asked to start on [requestedStart], a later day in that first week, so
 * the week is a partial lead-in before full week 1, else 0: `PlanSpec.leadInWeeks` read back (SPEC AC 134, 144).
 */
fun leadInWeeks(
    folderStart: LocalDate,
    requestedStart: LocalDate?,
): Int = if (requestedStart != null && ChronoUnit.DAYS.between(folderStart, requestedStart) in 1L until DAYS_PER_WEEK) 1 else 0

/**
 * Reads kinds and zones back from workout step labels, never from paces: the one zone source for verifier and rules
 * engine, built to agree with what the generator wrote.
 */
object WorkoutClassifier {
    // Matched as a label substring with [StepLabels.STRIDE], so `strides` and `Hill Sprints` match too.
    private const val HILL_MARKER = "hill"

    // Builder titles outside the app: a goal-pace long run stays LONG whatever its steps' zones, and a time trial is
    // race-effort work, never an easy run.
    private const val LONG_RUN_TITLE = "Long Run"
    private const val TIME_TRIAL_MARKER = "time trial"

    // A week needs this many runs before its largest easy run stands in for a missing long run.
    private const val FALLBACK_LONG_MIN_RUNS = 3

    private val QUALITY_ZONES = setOf(Zone.T, Zone.I, Zone.R, Zone.SUB_T)

    // Hardest first: the zone a workout is shown in is the first of these any of its steps is in.
    private val MAIN_ZONE_ORDER = listOf(Zone.I, Zone.R, Zone.T, Zone.SUB_T, Zone.M)

    // Step labels that name the step's pace zone, as the generator writes them.
    private val LABELLED_ZONES =
        mapOf(
            StepLabels.EASY to Zone.E,
            StepLabels.LONG to Zone.E,
            StepLabels.WARM_UP to Zone.E,
            StepLabels.COOL_DOWN to Zone.E,
            StepLabels.JOG to Zone.E,
            StepLabels.WALK to Zone.E,
            StepLabels.WALK_BACK to Zone.E,
            StepLabels.T to Zone.T,
            StepLabels.I to Zone.I,
            StepLabels.R to Zone.R,
            StepLabels.SUB_T to Zone.SUB_T,
        )

    /**
     * Starts the label of the step that marks a rule 8 long-run cut as applied; the report's start date follows in
     * words, since intervals.icu would read digits in a label as an amount. The marked step stays at the E band.
     */
    const val INJURY_CUT_LABEL = "injury cut"

    /**
     * [workouts] dated from [folder]'s start and classified under [method]; no workouts when the folder has no start.
     * RACE (on [raceDate], or `race` in the name or a leaf label, AC 9) wins over LONG for a name starting `Long Run`,
     * then QUALITY (any T, I, R or sub-T leaf, or `time trial` in the name or a leaf label), then LONG (`long` name or
     * leaf label), else EASY. A week of three or more runs with no LONG then
     * takes its strictly largest EASY run as LONG, so a label-less taper week still has a long run. The race week, the
     * week of [raceDate], of a plan RunningCoach generated does not: it is the race's own taper, whose easy runs and
     * shakeouts stand in for no long run (a race-week easy run judged as one would be held to the long-run taper window
     * when moved). An [external] plan's race week does, as its unlabelled long run may be a real one, which rules 2 and 8
     * judge. [paces] default to [workouts]' own; pass the whole plan's when classifying some of its workouts.
     * [requestedStartDate] is the plan's stored start date, which marks a partial lead-in week ([AnalysedPlan.leadInWeeks]).
     * [distanceUnit] is the unit the plan is written in ([AnalysedPlan.distanceUnit]), and [walksCounted] whether its
     * volume counts walks ([AnalysedPlan.walksCounted]).
     */
    fun classify(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        raceDate: LocalDate?,
        paces: Map<Zone, PaceBand> = labelledPaces(workouts),
        requestedStartDate: LocalDate? = null,
        external: Boolean = false,
        distanceUnit: DistanceUnit = DistanceUnit.MI,
        walksCounted: Boolean = false,
    ): AnalysedPlan =
        classifyWith(
            folder,
            workouts,
            method,
            raceDate,
            paces,
            null,
            requestedStartDate,
            external,
            walksCounted,
            zoneOf = ::leafZone,
        ).copy(distanceUnit = distanceUnit)

    /**
     * [workouts] classified as [classify] does, but with each paced step zoned by the [bands] band nearest its pace
     * ([leafZone] with bands) and unpaced steps converted at `bands.e`: the pace-based reading for callers that know
     * the anchor the plan was paced from. Edits to the plan are written at those bands.
     */
    fun classify(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        bands: MethodBands?,
        raceDate: LocalDate?,
        requestedStartDate: LocalDate? = null,
        external: Boolean = false,
        distanceUnit: DistanceUnit = DistanceUnit.MI,
        walksCounted: Boolean = false,
    ): AnalysedPlan =
        classifyWith(folder, workouts, method, raceDate, bandPaces(bands), bands, requestedStartDate, external, walksCounted) {
            leafZone(it, bands)
        }.copy(distanceUnit = distanceUnit)

    private fun classifyWith(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        raceDate: LocalDate?,
        paces: Map<Zone, PaceBand>,
        bands: MethodBands?,
        requestedStartDate: LocalDate?,
        external: Boolean,
        walksCounted: Boolean,
        raceDays: Set<LocalDate> = emptySet(),
        zoneOf: (LeafStep) -> Zone,
    ): AnalysedPlan {
        val start =
            folder.startDate
                ?: return AnalysedPlan(folder, method, paces, emptyList(), bands, requestedStartDate, external, walksCounted = walksCounted)
        val measure = Measure(method.volumeUnit, paces[Zone.E], walksCounted)
        val races = raceDays + listOfNotNull(raceDate)
        val classified = workouts.map { classifyWorkout(it, start, measure, races, zoneOf) }
        val raceWeek = raceDate?.takeUnless { external }?.let { weekIndexFrom(start, it) }
        val fallbackLongs =
            classified
                .groupBy { it.weekIndex }
                .filterKeys { it != raceWeek }
                .values
                .filter { week -> week.size >= FALLBACK_LONG_MIN_RUNS && week.none { it.kind == WorkoutKind.LONG } }
                .mapNotNull { week -> strictlyLargestEasy(week) }
                .toSet()
        val withLongs = classified.map { if (it in fallbackLongs) it.copy(kind = WorkoutKind.LONG) else it }
        return AnalysedPlan(folder, method, paces, withLongs, bands, requestedStartDate, external, walksCounted = walksCounted)
    }

    /**
     * [workouts], workouts of the athlete's calendar dated from [folder]'s start (`CalendarWorkouts`), classified as
     * [classify] does, but with each step that states no zone in its label or rest intensity zoned by the [bands] band
     * nearest its pace ([leafZone] with bands), as calendar workouts written outside any plan seldom carry the app's
     * labels; such a step is E without bands. Read as an external plan's are: its paces [bands]' (else its own labelled
     * ones), walks counted, in [distanceUnit]. A workout on one of the athlete's [raceDays] is that race.
     */
    fun classifyCalendar(
        folder: FolderSnapshot,
        workouts: List<PlanWorkout>,
        method: TrainingMethod,
        bands: MethodBands?,
        distanceUnit: DistanceUnit,
        raceDays: Set<LocalDate> = emptySet(),
    ): AnalysedPlan {
        val paces = bands?.let(::bandPaces) ?: labelledPaces(workouts)
        return classifyWith(folder, workouts, method, null, paces, bands, null, external = true, walksCounted = true, raceDays) { leaf ->
            statedZone(leaf) ?: bands?.let { leafZone(leaf, it) } ?: Zone.E
        }.copy(distanceUnit = distanceUnit, labelsFirst = true)
    }

    /**
     * [leaf]'s zone as [plan] was classified: by its label, then its pace against the plan's bands, on a calendar schedule
     * ([AnalysedPlan.labelsFirst]); by its pace against them when the plan was read against bands ([classify] with
     * them); else by its label, E without one.
     */
    fun zoneIn(
        plan: AnalysedPlan,
        leaf: LeafStep,
    ): Zone {
        val bands = plan.bands
        return when {
            plan.labelsFirst -> statedZone(leaf) ?: bands?.let { leafZone(leaf, it) } ?: Zone.E
            bands != null -> leafZone(leaf, bands)
            else -> leafZone(leaf)
        }
    }

    /** [leaf]'s zone as its rest intensity or label states it ([leafZone] without its E default); null when neither does. */
    fun statedZone(leaf: LeafStep): Zone? = fixedZone(leaf) ?: labelledZone(leaf)

    /** [bands] as a plan's paces by zone: each zone's band, sub-T at its three-minute band. */
    private fun bandPaces(bands: MethodBands?): Map<Zone, PaceBand> =
        bands
            ?.byZone()
            ?.distinctBy { it.first }
            ?.toMap()
            .orEmpty()

    /**
     * Whether every step of [doc] can be re-encoded as written: it has steps, each with a duration or a distance with
     * its unit (the encoder cannot write a unitless distance), and a pace unless it is a timed stride or hill sprint
     * ([mayOmitPace]).
     */
    fun isFullyEncodable(doc: WorkoutDoc?): Boolean {
        val leaves = doc?.leaves().orEmpty()
        return leaves.isNotEmpty() &&
            leaves.all {
                (it.durationSec != null || (it.distanceM != null && it.distanceUnit != null)) &&
                    (it.pace != null || (it.durationSec != null && mayOmitPace(it)))
            }
    }

    /**
     * Whether [leaf] is a stride or hill sprint, labelled as [leafZone] reads them (a `stride`/`hill` substring). Run
     * by feel, intervals.icu credits such a step zero distance, so it is written with a duration and no pace target.
     */
    fun mayOmitPace(leaf: LeafStep): Boolean = labelZone(leaf.label.orEmpty()) != null

    /** Whether [workout]'s name or a leaf label contains `race` (case-insensitive), whatever its date. */
    fun isLabelledRace(workout: PlanWorkout): Boolean = mentions(workout, StepLabels.RACE)

    /** Whether [leaf]'s label contains `race` (case-insensitive). */
    fun isRaceLeaf(leaf: LeafStep): Boolean = leaf.label.orEmpty().contains(StepLabels.RACE, ignoreCase = true)

    /**
     * Whether every workout of [workouts] has readable steps, each with an amount and a zone named by its label or
     * rest intensity, as the app writes them: only then are the plan's zones and volume known.
     */
    fun isFullyLabelled(workouts: List<PlanWorkout>): Boolean =
        workouts.all { w ->
            val leaves = w.doc?.leaves().orEmpty()
            leaves.isNotEmpty() && leaves.all { isLabelled(it) && (it.durationSec != null || it.distanceM != null) }
        }

    /**
     * Whether [leaf]'s zone, or that it is a race step, is read from its label or rest intensity, paced or not: an
     * unpaced step with no zone label could be quality work that would otherwise count as easy.
     */
    fun isLabelled(leaf: LeafStep): Boolean = isRaceLeaf(leaf) || (fixedZone(leaf) ?: labelledZone(leaf)) != null

    /**
     * The pace [workouts]' steps labelled with each zone carry most often, the first on a tie: the plan's own paces,
     * whatever anchor they came from.
     */
    fun labelledPaces(workouts: List<PlanWorkout>): Map<Zone, PaceBand> =
        workouts
            .flatMap { it.doc?.leaves().orEmpty() }
            .filter { fixedZone(it) == null }
            .mapNotNull { leaf -> leaf.pace?.let { pace -> labelledZone(leaf)?.let { it to pace } } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, paces) ->
                paces
                    .groupingBy { it }
                    .eachCount()
                    .maxBy { it.value }
                    .key
            }

    private fun labelledZone(leaf: LeafStep): Zone? =
        LABELLED_ZONES.entries.firstOrNull { leaf.hasLabel(it.key) }?.value
            ?: Zone.E.takeIf { isInjuryCutMarker(leaf) }

    private fun isInjuryCutMarker(leaf: LeafStep): Boolean {
        val label = leaf.label.orEmpty().trim()
        return label.startsWith(INJURY_CUT_LABEL, ignoreCase = true)
    }

    /**
     * Ascending indices of full weeks with volume in which some LONG run fails the method's long-run share
     * ([TrainingMethod.longRunPassesShare], as the generator judges it), each easy run [intent] holds to a cap
     * ([PlanIntent.capsRun]) counted as a run fewer; a partial lead-in week ([AnalysedPlan.leadInWeeks]) is not held to
     * the share, as the generator does not hold it (SPEC AC 134).
     */
    fun longRunShareViolations(
        plan: AnalysedPlan,
        intent: PlanIntent = PlanIntent.NONE,
    ): List<Int> =
        (plan.leadInWeeks until plan.weekCount).filter { i ->
            val week = plan.week(i)
            val volumes = week.map { it.volume }
            val unit = plan.method.volumeUnit
            val capped = week.count { it.kind == WorkoutKind.EASY && intent.capsRun(it.date, it.volume, plan.requestedStartDate, unit) }
            plan.weekVolume(i) > 0 &&
                week.any { it.kind == WorkoutKind.LONG && !plan.method.longRunPassesShare(it.volume, volumes, capped) }
        }

    /**
     * The [longRunShareViolations] left after the method's exceptions: up to [TrainingMethod.longRunExceptionAllowance]
     * violating weeks are exempt, taken earliest first and never next to an already exempt week. The [leftOut] weeks are
     * not judged at all, so they take no exception either (rule 2's recorded away weeks, SPEC AC 223). [intent] marks the
     * capped runs, as for [longRunShareViolations].
     */
    fun flaggedLongRunWeeks(
        plan: AnalysedPlan,
        leftOut: Set<Int> = emptySet(),
        intent: PlanIntent = PlanIntent.NONE,
    ): List<Int> {
        val violations = longRunShareViolations(plan, intent) - leftOut
        val exempt = mutableListOf<Int>()
        for (week in violations) {
            if (exempt.size < plan.method.longRunExceptionAllowance && exempt.none { abs(it - week) == 1 }) exempt += week
        }
        return violations - exempt.toSet()
    }

    /**
     * The [flaggedLongRunWeeks] of [plan] as rule 2 judges them, so every check of a plan's long runs agrees with it:
     * the weeks holding a day of an away stretch [intent] records, or of its return window, left out (SPEC AC 223).
     */
    fun judgedLongRunWeeks(
        plan: AnalysedPlan,
        intent: PlanIntent,
    ): List<Int> {
        val away =
            plan.folder.startDate
                ?.let { intent.awayWeekIndexes(it, plan.requestedStartDate) }
                .orEmpty()
        return flaggedLongRunWeeks(plan, away, intent)
    }

    /** How a plan's steps are measured: in [unit], an unpaced step at the plan's [easy] pace, walks [walksCounted] or not. */
    private data class Measure(
        val unit: VolumeUnit,
        val easy: PaceBand?,
        val walksCounted: Boolean,
    )

    private fun classifyWorkout(
        workout: PlanWorkout,
        start: LocalDate,
        measure: Measure,
        raceDays: Set<LocalDate>,
        zoneOf: (LeafStep) -> Zone,
    ): ClassifiedWorkout {
        val leaves = workout.doc?.leaves().orEmpty()
        val zoned = leaves.map { it to zoneOf(it) }
        val zones = zoned.map { it.second }.toSet()
        val date = start.plusDays(workout.day.toLong())
        val kind =
            when {
                date in raceDays || isLabelledRace(workout) -> WorkoutKind.RACE
                workout.name.trimStart().startsWith(LONG_RUN_TITLE, ignoreCase = true) -> WorkoutKind.LONG
                zones.any { it in QUALITY_ZONES } || mentions(workout, TIME_TRIAL_MARKER) -> WorkoutKind.QUALITY
                workout.name.contains(StepLabels.LONG, ignoreCase = true) || leaves.any { it.hasLabel(StepLabels.LONG) } -> WorkoutKind.LONG
                else -> WorkoutKind.EASY
            }
        return ClassifiedWorkout(
            workout = workout,
            date = date,
            weekIndex = Math.floorDiv(workout.day, DAYS_PER_WEEK),
            kind = kind,
            zoneDistanceM = zoneVolumes(zoned, measure.copy(unit = VolumeUnit.DISTANCE_M)),
            zoneTimeSec = zoneVolumes(zoned, measure.copy(unit = VolumeUnit.TIME_SEC)),
            volume = leaves.sumOf { leafVolume(it, measure) },
            hasHillSprints = Zone.HILL in zones,
            hasStrides = Zone.STRIDE in zones,
            fullyEncodable = isFullyEncodable(workout.doc),
        )
    }

    /** Whether [workout]'s name or a leaf label contains [marker] (case-insensitive). */
    private fun mentions(
        workout: PlanWorkout,
        marker: String,
    ): Boolean =
        workout.name.contains(marker, ignoreCase = true) ||
            workout.doc
                ?.leaves()
                .orEmpty()
                .any { it.label.orEmpty().contains(marker, ignoreCase = true) }

    private fun zoneVolumes(
        zoned: List<Pair<LeafStep, Zone>>,
        measure: Measure,
    ): Map<Zone, Double> = zoned.groupBy({ it.second }, { leafVolume(it.first, measure) }).mapValues { it.value.sum() }

    /** [leaf]'s volume as [measure] measures it, converting an unpaced non-rest step at the plan's easy pace rather than counting 0. */
    private fun leafVolume(
        leaf: LeafStep,
        measure: Measure,
    ): Double {
        val easy = measure.easy
        val paced = if (leaf.pace == null && easy != null && leaf.intensity != StepIntensity.REST) leaf.copy(pace = easy) else leaf
        return paced.volume(measure.unit, measure.walksCounted)
    }

    private fun strictlyLargestEasy(week: List<ClassifiedWorkout>): ClassifiedWorkout? {
        val easy = week.filter { it.kind == WorkoutKind.EASY }
        val largest = easy.maxOfOrNull { it.volume } ?: return null
        return easy.singleOrNull { it.volume == largest }
    }

    /**
     * [leaf]'s zone, from its label and intensity alone: REST by intensity; STRIDE or HILL by a `stride`/`hill` label
     * substring (AC 10), so strides at the R band never count as R work; else the zone its label names, E for a step
     * whose label names none (a race step, or one written outside the app).
     */
    fun leafZone(leaf: LeafStep): Zone = fixedZone(leaf) ?: labelledZone(leaf) ?: Zone.E

    /** The zone a workout of [steps] is shown in: its hardest labelled zone, else E; strides alone leave an easy run easy. */
    fun mainZone(steps: List<StepNode>): Zone = mainZoneOf(WorkoutDoc(steps).leaves().map(::leafZone).toSet())

    /** The hardest of [zones] a workout is shown in, I first, then R, T, sub-T and M; E when none of them is there. */
    fun mainZoneOf(zones: Set<Zone>): Zone = MAIN_ZONE_ORDER.firstOrNull { it in zones } ?: Zone.E

    /**
     * [leaf]'s zone read from its pace: REST, STRIDE or HILL as [leafZone] reads them, else the [bands] band whose
     * midpoint is nearest the leaf's pace, E without bands or pace.
     */
    fun leafZone(
        leaf: LeafStep,
        bands: MethodBands?,
    ): Zone {
        fixedZone(leaf)?.let { return it }
        val pace = leaf.pace
        if (bands == null || pace == null) return Zone.E
        return bands
            .byZone()
            .minBy { (_, band) -> abs(band.midSecPerMi - pace.midSecPerMi) }
            .first
    }

    private fun fixedZone(leaf: LeafStep): Zone? {
        val label = leaf.label.orEmpty()
        return when {
            leaf.intensity == StepIntensity.REST -> Zone.REST
            else -> labelZone(label)
        }
    }

    private fun labelZone(label: String): Zone? =
        when {
            label.contains(StepLabels.STRIDE, ignoreCase = true) -> Zone.STRIDE
            label.contains(HILL_MARKER, ignoreCase = true) -> Zone.HILL
            else -> null
        }
}
