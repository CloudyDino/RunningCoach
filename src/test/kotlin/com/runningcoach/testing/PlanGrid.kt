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
import com.runningcoach.domain.RunVolume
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
 * and without a past-year peak week. A ×1.3 request that cannot fit a method-minimum run is expected to be blocked.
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
            ).withBasis {
                copy(
                    peakWeek = if (case.pastPeak) current * 1.1 else null,
                    recentRuns = listOf(RunVolume(PlanFixtures.TODAY.toKotlinLocalDate(), longest)),
                )
            }.copy(distanceUnit = case.unit)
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

    // PlanIntent fields added after b131b522, left out of every fingerprint: new records of a plan, not changes to it.
    private val ADDED_INTENT_FIELDS = listOf("danielsMaxRun", "recoveryDistanceM")

    private fun intentText(plan: GeneratedPlan): String =
        ADDED_INTENT_FIELDS.fold(plan.intent.toString()) { text, field -> text.replace(Regex(", $field=[^,)]*"), "") }

    private fun hash(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }

    /** A 64-bit hash of everything a generated plan writes and records. */
    fun fingerprint(outcome: Outcome): String =
        hash(
            when (outcome) {
                is Outcome.NotOk -> "invalid:${outcome.validation}"
                is Outcome.Plan -> {
                    val plan = outcome.plan
                    listOf(
                        outcome.default.toString(),
                        plan.workouts.toString(),
                        plan.weeks.toString(),
                        intentText(plan),
                        plan.longestWeek1Run.toString(),
                        plan.laterRaceNote.toString(),
                    ).joinToString("\n")
                }
            },
        )

    /** The days, from the folder start, of [plan]'s sessions holding T work. */
    fun tDays(plan: GeneratedPlan): Set<Int> =
        plan.workouts
            .filter { it.kind == WorkoutKind.QUALITY && PlanFixtures.zoneVolume(it, Zone.T, plan.bands, VolumeUnit.DISTANCE_M) > 0.0 }
            .map { it.day }
            .toSet()

    /** A hash of [plan]'s shape: every workout's day and volume, its weeks, intent and notes, nothing of its steps. */
    fun shapeHash(outcome: Outcome.Plan): String {
        val plan = outcome.plan
        return hash(
            listOf(
                outcome.default.toString(),
                plan.workouts.joinToString { "${it.day}:${String.format(java.util.Locale.ROOT, "%.6f", it.volume)}" },
                plan.weeks.toString(),
                intentText(plan),
                plan.longestWeek1Run.toString(),
                plan.laterRaceNote.toString(),
            ).joinToString("\n"),
        )
    }

    /** A hash of [plan]'s workouts on [days], or on every other day with [others]. */
    fun workoutsHash(
        plan: GeneratedPlan,
        days: Set<Int>,
        others: Boolean,
    ): String = hash(plan.workouts.filter { (it.day in days) != others }.toString())

    /** [plan]'s longest run of any kind but the race. */
    fun maxRun(plan: GeneratedPlan): Double = plan.workouts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume } ?: 0.0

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
    fun subMinimumStarterT(plan: GeneratedPlan): Boolean = tSessions(plan).any { starterT(it) }

    /** A session of [t] T work on [day], in a week whose band is read from [band]. */
    data class TSession(
        val day: Int,
        val t: Double,
        val band: Double,
    )

    /** Whether [session] is under Daniels' 3 mi of T work in a week of the Starter band (under 25 mi). */
    fun starterT(session: TSession): Boolean =
        session.t < 3 * METERS_PER_MILE &&
            session.band < 25 * METERS_PER_MILE + ProgressionRule.roundingTolerance(VolumeUnit.DISTANCE_M)

    /** [plan]'s T sessions, each with its week's band volume: a taper, race or lead-in week judged by the plan's peak. */
    fun tSessions(plan: GeneratedPlan): List<TSession> {
        if (plan.spec.method.volumeUnit != VolumeUnit.DISTANCE_M) return emptyList()
        val peak = peak(plan)
        return plan.workouts.filter { it.kind == WorkoutKind.QUALITY }.mapNotNull { workout ->
            val t = PlanFixtures.zoneVolume(workout, Zone.T, plan.bands, VolumeUnit.DISTANCE_M)
            val week = plan.weeks[workout.weekIndex]
            val band = if (week.phase == PlanPhaseName.TAPER || week.phase == null) peak else week.volume
            TSession(workout.day, t, band).takeIf { t > 0.0 }
        }
    }

    /** One week of a plan: its volume and longest run, a hash of its shape and one of its workouts off [tDays]. */
    data class WeekPin(
        val index: Int,
        val volume: Double,
        val maxRun: Double,
        val shape: String,
        val rest: String,
    )

    /** [plan]'s weeks as [WeekPin]s, the rest hashed off [tDays] (main's T days). */
    fun weekPins(
        plan: GeneratedPlan,
        tDays: Set<Int>,
    ): List<WeekPin> =
        plan.weeks.map { week ->
            val workouts = plan.workouts.filter { it.weekIndex == week.index }
            WeekPin(
                week.index,
                week.volume,
                workouts.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull { it.volume } ?: 0.0,
                hash("$week\n" + workouts.joinToString { "${it.day}:${String.format(java.util.Locale.ROOT, "%.6f", it.volume)}" }),
                hash(workouts.filter { it.day !in tDays }.toString()),
            )
        }

    const val FINGERPRINTS = "src/test/resources/main-plan-fingerprints.txt"

    /**
     * One pinned line: the case's key, its fingerprint, and, for a plan, main's peak, longest run and longest run of any
     * kind, whether it held a sub-minimum Starter T session, the days of its T sessions, its shape hash, the hash of its
     * workouts off those days and each T day's workout's (blank when not Ok). Written on main's code (b131b522), never
     * regenerated on this branch's.
     */
    data class Pinned(
        val key: String,
        val fingerprint: String,
        val peak: Double?,
        val longest: Double?,
        val subMinimumT: Boolean,
        val maxRun: Double?,
        val tDays: Set<Int>,
        val shape: String,
        val rest: String,
        val tWorkouts: Map<Int, String>,
        val weeks: List<WeekPin>,
        val tSessions: List<TSession>,
    )

    fun pinnedLine(
        case: Case,
        outcome: Outcome,
    ): String {
        val plan = (outcome as? Outcome.Plan)?.plan
        val days = plan?.let(::tDays).orEmpty()
        return listOf(
            case.key,
            fingerprint(outcome),
            plan?.let(::peak)?.toString().orEmpty(),
            plan?.let(::longest)?.toString().orEmpty(),
            plan?.let(::subMinimumStarterT)?.toString().orEmpty(),
            plan?.let(::maxRun)?.toString().orEmpty(),
            days.sorted().joinToString(","),
            (outcome as? Outcome.Plan)?.let(::shapeHash).orEmpty(),
            plan?.let { workoutsHash(it, days, others = true) }.orEmpty(),
            plan?.let { p -> days.sorted().joinToString(";") { "$it:${workoutsHash(p, setOf(it), others = false)}" } }.orEmpty(),
            plan
                ?.let { p ->
                    weekPins(p, days).joinToString(";") { "${it.index},${it.volume},${it.maxRun},${it.shape},${it.rest}" }
                }.orEmpty(),
            plan?.let { p -> tSessions(p).joinToString(";") { "${it.day},${it.t},${it.band}" } }.orEmpty(),
        ).joinToString("|")
    }

    fun readPinned(): Map<String, Pinned> =
        RepoFiles
            .read(FINGERPRINTS)
            .lines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val f = line.split("|")
                Pinned(
                    key = f[0],
                    fingerprint = f[1],
                    peak = f[2].toDoubleOrNull(),
                    longest = f[3].toDoubleOrNull(),
                    subMinimumT = f[4] == "true",
                    maxRun = f[5].toDoubleOrNull(),
                    tDays =
                        f[6]
                            .split(",")
                            .filter { it.isNotEmpty() }
                            .map { it.toInt() }
                            .toSet(),
                    shape = f[7],
                    rest = f[8],
                    tWorkouts =
                        f[9].split(";").filter { it.isNotEmpty() }.associate { entry ->
                            entry.substringBefore(":").toInt() to entry.substringAfter(":")
                        },
                    weeks =
                        f[10].split(";").filter { it.isNotEmpty() }.map { entry ->
                            val w = entry.split(",")
                            WeekPin(w[0].toInt(), w[1].toDouble(), w[2].toDouble(), w[3], w[4])
                        },
                    tSessions =
                        f[11].split(";").filter { it.isNotEmpty() }.map { entry ->
                            val t = entry.split(",")
                            TSession(t[0].toInt(), t[1].toDouble(), t[2].toDouble())
                        },
                )
            }.associateBy { it.key }
}
