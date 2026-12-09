package com.runningcoach.testing

import com.runningcoach.domain.AnchorCandidate
import com.runningcoach.domain.AnchorSource
import com.runningcoach.domain.DanielsMethod
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.FIVE_K_M
import com.runningcoach.domain.GeneratedPlan
import com.runningcoach.domain.HALF_MARATHON_M
import com.runningcoach.domain.MARATHON_M
import com.runningcoach.domain.METERS_PER_MILE
import com.runningcoach.domain.PlanGenerator
import com.runningcoach.domain.PlanPhaseName
import com.runningcoach.domain.PlanRequest
import com.runningcoach.domain.PlanRequestValidator
import com.runningcoach.domain.PlanValidation
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.SinglesMethod
import com.runningcoach.domain.TEN_K_M
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.Vdot
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import com.runningcoach.domain.Zone
import kotlinx.datetime.toKotlinLocalDate
import java.security.MessageDigest

/**
 * A broad grid of plan requests for comparing generated plans with the ones main (b131b522) generated, and for running
 * every generated plan's own checks: both methods, the mile to the marathon, 3–7 runs a week, 8, 12 and 19 weeks,
 * 6–45 mi a week, blank, ×1.3 and 60 mi ceilings, VDOT 33.8 and 50, miles and kilometres, down weeks on and off, with
 * and without a past-year peak week.
 */
object PlanGrid {
    const val MILE_M = 1609.344

    enum class Ceiling { BLANK, TIMES_1_3, SIXTY }

    data class Case(
        val method: TrainingMethod,
        val distanceM: Double,
        val runs: Int,
        val weeks: Int,
        val miles: Double,
        val ceiling: Ceiling,
        val vdot: Double,
        val unit: DistanceUnit,
        val downWeeks: Boolean,
        val pastPeak: Boolean,
        val longestMiles: Double? = null,
    ) {
        val key: String
            get() =
                listOf(
                    method.id,
                    distanceM.toInt(),
                    "r$runs",
                    "w$weeks",
                    "v$miles",
                    ceiling,
                    "vdot$vdot",
                    unit,
                    if (downWeeks) "down" else "nodown",
                    if (pastPeak) "peak" else "nopeak",
                    longestMiles?.let { "long$it" } ?: "long30pct",
                ).joinToString("/")
    }

    private val DISTANCES = listOf(MILE_M, FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M)
    private val RUNS = 3..7
    private val WEEKS = listOf(8, 12, 19)
    private val MILES = listOf(6.0, 12.0, 20.0, 26.0, 33.0, 45.0)

    /** The grid, in a fixed order; the variant axes rotate with the case's index so every value meets every other. */
    val cases: List<Case> by lazy {
        val methods = listOf(DanielsMethod(), SinglesMethod())
        var index = 0
        buildList {
            for (method in methods) {
                for (distance in DISTANCES) {
                    for (runs in RUNS) {
                        for (weeks in WEEKS) {
                            for (miles in MILES) {
                                for (ceiling in Ceiling.entries) {
                                    val i = index++
                                    add(
                                        Case(
                                            method = method,
                                            distanceM = distance,
                                            runs = runs,
                                            weeks = weeks,
                                            miles = miles,
                                            ceiling = ceiling,
                                            vdot = if (i % 2 == 0) 33.8 else 50.0,
                                            unit = if ((i / 2) % 3 == 0) DistanceUnit.KM else DistanceUnit.MI,
                                            downWeeks = (i / 3) % 2 == 0,
                                            pastPeak = (i / 5) % 3 == 0,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** One step of [method]'s volume: a mile, or, for a time method, a mile at the anchor's easy pace. */
    fun mile(
        method: TrainingMethod,
        vdot: Double,
    ): Double = ProgressionRule.perSessionStep(method.volumeUnit, method.bands(vdot).e.fastSecPerMi)

    /** A hand-entered 5K at [vdot]. */
    fun anchor(vdot: Double): AnchorCandidate =
        AnchorCandidate(
            AnchorSource.MANUAL,
            PlanFixtures.TODAY.minusDays(10).toKotlinLocalDate(),
            FIVE_K_M,
            Vdot.raceTimeSec(vdot, FIVE_K_M),
            null,
        )

    /** [case]'s request, its ceiling still blank (null) for [Ceiling.BLANK]. */
    fun request(case: Case): PlanRequest {
        val mile = mile(case.method, case.vdot)
        val current = case.miles * mile
        val longest = (case.longestMiles ?: (case.miles * 0.3)) * mile
        val ceiling =
            when (case.ceiling) {
                Ceiling.BLANK -> null
                Ceiling.TIMES_1_3 -> 1.3 * current
                Ceiling.SIXTY -> 60 * mile
            }
        return PlanFixtures
            .request(
                case.method,
                weeks = case.weeks,
                runsPerWeek = case.runs,
                raceDistanceM = case.distanceM,
                ceiling = ceiling,
                anchor = anchor(case.vdot),
                currentVolume = current,
                recentLongestRun = longest,
                downWeekEvery = if (case.downWeeks) 4 else null,
            ).withBasis { copy(peakWeek = if (case.pastPeak) current * 1.1 else null) }
            .copy(distanceUnit = case.unit)
    }

    /** What [case] builds to, as the plan builder builds it: a blank ceiling at its default. */
    sealed interface Outcome {
        data class Plan(
            val plan: GeneratedPlan,
            val default: Double?,
        ) : Outcome

        data class NotOk(
            val validation: String,
        ) : Outcome
    }

    fun outcome(case: Case): Outcome {
        val request = request(case)
        val default = if (request.volumeCeiling == null) PlanRequestValidator.defaultCeiling(request) else null
        val validation = PlanRequestValidator.validate(request.copy(volumeCeiling = request.volumeCeiling ?: default))
        return when (validation) {
            is PlanValidation.Ok -> Outcome.Plan(PlanGenerator.generate(validation.spec), default)
            else -> Outcome.NotOk(validation.toString())
        }
    }

    // PlanIntent fields added after b131b522, left out of a fingerprint while they hold no value.
    private val ADDED_INTENT_FIELDS = listOf("upperBandMaxRun")

    /** A 64-bit hash of everything a generated plan writes and records. */
    fun fingerprint(outcome: Outcome): String {
        val text =
            when (outcome) {
                is Outcome.NotOk -> "invalid:${outcome.validation}"
                is Outcome.Plan -> {
                    val plan = outcome.plan
                    var intent = plan.intent.toString()
                    ADDED_INTENT_FIELDS.forEach { intent = intent.replace(", $it=null", "") }
                    listOf(
                        outcome.default.toString(),
                        plan.workouts.toString(),
                        plan.weeks.toString(),
                        intent,
                        plan.longestWeek1Run.toString(),
                        plan.laterRaceNote.toString(),
                    ).joinToString("\n")
                }
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    /** [plan]'s peak: its largest week before the taper, the lead-in left out. */
    fun peak(plan: GeneratedPlan): Double =
        plan.weeks
            .filter { it.phase == PlanPhaseName.BASE || it.phase == PlanPhaseName.BUILD || it.phase == PlanPhaseName.PEAK }
            .maxOfOrNull { it.volume } ?: 0.0

    /** [plan]'s longest long run, else its longest run of any kind but the race. */
    fun longest(plan: GeneratedPlan): Double =
        plan.workouts.filter { it.kind == WorkoutKind.LONG }.maxOfOrNull { it.volume }
            ?: plan.workouts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume }
            ?: 0.0

    /**
     * Whether a Daniels [plan] holds a T session of under 3 mi of T work in a week under 25 mi, a taper or race week
     * judged by the plan's peak: a week Daniels' Starter band may leave without it.
     */
    fun subMinimumStarterT(plan: GeneratedPlan): Boolean {
        if (plan.spec.method.volumeUnit != VolumeUnit.DISTANCE_M) return false
        val peak = peak(plan)
        return plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.any { workout ->
            val t = PlanFixtures.zoneVolume(workout, Zone.T, plan.bands, VolumeUnit.DISTANCE_M)
            val week = plan.weeks[workout.weekIndex]
            val bandVolume =
                if (week.phase == PlanPhaseName.TAPER || week.phase == null) peak else week.volume
            t > 0.0 &&
                t < 3 * METERS_PER_MILE &&
                bandVolume < 25 * METERS_PER_MILE + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)
        }
    }

    const val FINGERPRINTS = "src/test/resources/main-plan-fingerprints.txt"

    /** One pinned line: the case's key, its fingerprint, and main's peak and longest run (blank when not Ok). */
    data class Pinned(
        val key: String,
        val fingerprint: String,
        val peak: Double?,
        val longest: Double?,
        val subMinimumT: Boolean,
    )

    fun pinnedLine(
        case: Case,
        outcome: Outcome,
    ): String {
        val plan = (outcome as? Outcome.Plan)?.plan
        return listOf(
            case.key,
            fingerprint(outcome),
            plan?.let(::peak)?.toString().orEmpty(),
            plan?.let(::longest)?.toString().orEmpty(),
            plan?.let(::subMinimumStarterT)?.toString().orEmpty(),
        ).joinToString("|")
    }

    fun readPinned(): Map<String, Pinned> =
        RepoFiles
            .read(FINGERPRINTS)
            .lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val (key, fp, peak, longest, subT) = line.split("|")
                Pinned(key, fp, peak.toDoubleOrNull(), longest.toDoubleOrNull(), subT == "true")
            }.associateBy { it.key }
}
