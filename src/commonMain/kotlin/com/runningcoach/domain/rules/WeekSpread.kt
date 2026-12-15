package com.runningcoach.domain.rules

import com.runningcoach.domain.AnalysedPlan
import com.runningcoach.domain.AnalysisInput
import com.runningcoach.domain.ClassifiedWorkout
import com.runningcoach.domain.DistanceUnit
import com.runningcoach.domain.ProgressionRule
import com.runningcoach.domain.SECONDS_PER_MINUTE
import com.runningcoach.domain.StepNode
import com.runningcoach.domain.TrainingMethod
import com.runningcoach.domain.VolumeMath
import com.runningcoach.domain.VolumeMath.VOLUME_EPSILON
import com.runningcoach.domain.VolumeUnit
import com.runningcoach.domain.WorkoutKind
import kotlin.math.floor

/** One workout a week card changes: [run] to [steps], [cut] less volume in the plan's unit (negative adds volume). */
internal class WeekCut(
    val run: ClassifiedWorkout,
    val steps: List<StepNode>,
    val cut: Double,
)

/** Why a run was cut before the week's easy runs: to keep a long run within its [SHARE] of the week, or to its [PER_RUN] limit. */
internal enum class FirstCut { SHARE, PER_RUN }

/**
 * What else holds a week's spread ([WeekSpreads.spread]): how much a run must lose anyway, [mustCut] (a calendar run over
 * its per-run limit); the length the week's longest run must keep, [chainNeed], as a later week's run steps up from it;
 * the most of the week a long run may be afterwards, [shareCap] (none when rule 2 does not hold the week), judged with
 * [capped] runs counted as runs fewer, and whether rule 2 flags the week now, so its long run is cut to it first
 * ([shareFirst]).
 */
internal class SpreadLimits(
    val mustCut: (ClassifiedWorkout) -> Double = { 0.0 },
    val chainNeed: Double = 0.0,
    val shareCap: Double? = null,
    val capped: Int = 0,
    val shareFirst: Boolean = false,
)

/**
 * How rule 1 spreads an over-limit week's excess over its runs ([WeekSpreads.spread]): the [cuts] it makes, what is
 * [left] over the limit after them (0 when none), how many of the week's runs from today have no steps to edit
 * ([unreadable]), how many do ([editable]) and whether it has any run from today to cut at all ([anyRun]), the [easyFloor] no easy run is cut
 * below, why any run was cut before the easy runs ([first]), and whether a run kept length a later week's long run steps
 * up from ([chainHeld]). [shareCap] is the share of the week its long runs were held to; [shareAlongside] says a long run
 * was cut beside the easy runs to stay within it, and [overShare] names the long runs the cuts could not bring within it.
 */
internal class WeekSpread(
    val cuts: List<WeekCut>,
    val left: Double,
    val unreadable: Int,
    val easyFloor: Double,
    val first: Set<FirstCut>,
    val chainHeld: Boolean = false,
    val anyRun: Boolean = true,
    val editable: Int = cuts.size,
    val shareCap: Double? = null,
    val shareAlongside: Boolean = false,
    val overShare: Set<Long> = emptySet(),
)

/**
 * [volume] in [method]'s unit as a reason states it, to a tenth of the plan's [unit] or a whole minute, so the figures a
 * card shows add up as shown.
 */
internal fun shownVolume(
    method: TrainingMethod,
    unit: DistanceUnit,
    volume: Double,
): Double =
    when (method.volumeUnit) {
        VolumeUnit.DISTANCE_M -> floor(volume / unit.metres * TENTHS + 0.5) * unit.metres / TENTHS
        VolumeUnit.TIME_SEC -> floor(volume / SECONDS_PER_MINUTE + 0.5) * SECONDS_PER_MINUTE
    }

private const val TENTHS = 10.0

/** Rule 1's spread of an over-limit week's excess over its runs (DOMAIN "§6 rule 1"). */
internal object WeekSpreads {
    /** The shortest an easy run is cut to, in miles for a mile plan: app default (no book source). */
    const val EASY_FLOOR_MI = 2.0

    /** The shortest an easy run is cut to, in kilometres for a kilometre plan: app default (no book source). */
    const val EASY_FLOOR_KM = 3.0

    /**
     * The shortest an easy run is cut to in [method]'s unit, for a plan written in [unit]: [EASY_FLOOR_MI] or
     * [EASY_FLOOR_KM], never below the method's shortest easy run; a time plan's is that shortest run.
     */
    fun easyFloor(
        method: TrainingMethod,
        unit: DistanceUnit,
    ): Double =
        when (method.volumeUnit) {
            VolumeUnit.DISTANCE_M ->
                maxOf(method.easyRunMinimum, if (unit == DistanceUnit.KM) EASY_FLOOR_KM * unit.metres else EASY_FLOOR_MI * unit.metres)
            VolumeUnit.TIME_SEC -> method.easyRunMinimum
        }

    /**
     * Week [i] of [plan] brought down to [limit] by cutting its runs from today, never a race or a workout the rules do
     * not edit, one rounding unit of easy running at a time ([shortened]), so the week lands on the limit, never above it
     * and less than one unit under: first what a run must lose anyway ([SpreadLimits.mustCut]), and, when rule 2 flags
     * the week, its long run to the share of [limit]; then the easy runs, in proportion to their size and none below
     * [easyFloor]; then the long runs; then the sessions, each keeping its non-easy steps and the method's shortest run of
     * easy running. A run that would land under its floor stops above it and the next run or kind takes the rest. No cut
     * leaves the week's longest run under [SpreadLimits.chainNeed] or a long run over [SpreadLimits.shareCap] of the
     * week after the cuts: when the cuts so far break the share, the long run gives up more and the other runs are given
     * back what the week then no longer needs to lose.
     */
    fun spread(
        input: AnalysisInput,
        plan: AnalysedPlan,
        i: Int,
        limit: Double,
        limits: SpreadLimits,
    ): WeekSpread {
        val method = plan.method
        val week = plan.week(i)
        val runs = week.filter { it.kind != WorkoutKind.RACE && it.date >= input.today && it.workout.id !in input.fixedWorkoutIds }
        val easyFloor = easyFloor(method, plan.distanceUnit)
        val lanes = runs.filter { it.workout.doc != null }.map { Lane(plan, it, easyFloor) }
        val byRun = lanes.associateBy { it.run.workout.id }
        val volumeOf = { w: ClassifiedWorkout -> byRun[w.workout.id]?.volume ?: w.volume }
        val total = { week.sumOf(volumeOf) }
        val shown = { x: Double -> shownVolume(method, plan.distanceUnit, x) }
        // The week as the card will show it: scheduled less each row's cut, both rounded as shown (review RR2-1).
        val shownWeek = {
            shown(plan.weekVolume(i)) -
                lanes.filter { it.state != UNCHANGED }.sumOf { shown(it.run.volume) - shown(it.volume) }
        }
        val over = { total() > limit + VOLUME_EPSILON || shownWeek() > shown(limit) + VOLUME_EPSILON }
        val longest = { week.filter { it.kind != WorkoutKind.RACE }.maxOfOrNull(volumeOf) ?: 0.0 }
        val longs = lanes.filter { it.run.kind == WorkoutKind.LONG }
        val shareOk = {
            val cap = limits.shareCap
            cap == null ||
                longs.all { long ->
                    long.volume <= cap * total() + VOLUME_EPSILON ||
                        (cap <= method.longRunMaxShare && method.longRunPassesShare(long.volume, week.map(volumeOf), limits.capped))
                }
        }
        // How far the long runs are over their share: a give-back may not make it worse.
        val overShare = { limits.shareCap?.let { cap -> longs.maxOfOrNull { it.volume - cap * total() } } ?: 0.0 }
        val first = mutableSetOf<FirstCut>()
        var chainBlocked = false
        // A step down that keeps the week's longest run at the length a later week steps up from, or no shorter than now.
        val down = { lane: Lane ->
            lane.down()?.takeIf { next ->
                val before = longest()
                val after = week.filter { it.kind != WorkoutKind.RACE }.maxOf { if (it === lane.run) lane.volumeAt(next) else volumeOf(it) }
                (after >= minOf(limits.chainNeed, before) - VOLUME_EPSILON).also { if (!it) chainBlocked = true }
            }
        }
        lanes.forEach { lane ->
            val most = lane.run.volume - limits.mustCut(lane.run)
            while (lane.volume > most + VOLUME_EPSILON) {
                lane.state = lane.down() ?: break
                first += FirstCut.PER_RUN
            }
        }
        if (limits.shareFirst) {
            val cap = checkNotNull(limits.shareCap)
            lanes.filter { it.run.kind == WorkoutKind.LONG }.forEach { long ->
                while (long.volume > cap * limit + VOLUME_EPSILON) {
                    long.state = down(long) ?: break
                    first += FirstCut.SHARE
                }
            }
        }
        // Then a unit at a time from the run of the earliest kind that can give one, the least cut so far first.
        val order = listOf(WorkoutKind.EASY, WorkoutKind.LONG, WorkoutKind.QUALITY)
        val kinds = { lane: Lane -> order.indexOf(lane.run.kind).takeIf { it >= 0 } ?: order.size }
        while (over()) {
            val next =
                lanes
                    .sortedWith(compareBy<Lane> { kinds(it) }.thenByDescending { it.volume / it.run.volume }.thenByDescending { it.volume })
                    .firstNotNullOfOrNull { lane -> down(lane)?.let { lane to it } } ?: break
            next.first.state = next.second
        }
        var shareCut = false
        while (!shareOk()) {
            val long = longs.maxByOrNull { it.volume / total() }?.takeIf { down(it) != null } ?: break
            long.state = checkNotNull(down(long))
            shareCut = true
        }
        // Each unit the week no longer needs to lose goes back, sessions first, then the long run, then the most cut easy run.
        while (true) {
            val back =
                lanes
                    .filter { it.state != UNCHANGED }
                    .sortedWith(compareByDescending<Lane> { kinds(it) }.thenBy { it.volume / it.run.volume })
                    .firstNotNullOfOrNull { lane ->
                        val up = lane.up() ?: return@firstNotNullOfOrNull null
                        val was = lane.state
                        val ok = shareOk()
                        val over = overShare()
                        lane.state = up
                        val fits =
                            !over() &&
                                lane.volume <= lane.run.volume - limits.mustCut(lane.run) + VOLUME_EPSILON &&
                                (shareOk() || (!ok && overShare() <= over + VOLUME_EPSILON))
                        lane.state = was
                        (lane to up).takeIf { fits }
                    } ?: break
            back.first.state = back.second
        }
        val left = total() - limit
        return WeekSpread(
            cuts = lanes.mapNotNull { it.cut() },
            left = if (left > VOLUME_EPSILON) left else 0.0,
            unreadable = runs.size - lanes.size,
            easyFloor = easyFloor,
            first = first,
            chainHeld = chainBlocked && left > VOLUME_EPSILON,
            anyRun = runs.isNotEmpty(),
            editable = lanes.size,
            shareCap = limits.shareCap,
            shareAlongside = shareCut && longs.any { it.state != UNCHANGED },
            overShare =
                limits.shareCap
                    ?.takeIf { !shareOk() }
                    ?.let { cap -> longs.filter { it.volume > cap * total() + VOLUME_EPSILON }.map { it.run.workout.id }.toSet() }
                    .orEmpty(),
        )
    }

    /** A lane's state while its run is as planned. */
    private const val UNCHANGED = Int.MAX_VALUE

    /**
     * One run of a week the spread may cut, [run] of [plan], in states of whole rounding units of easy running kept
     * ([shortened]), or [UNCHANGED]; never below its floor: an easy or long run's [easyFloor], a session's work and the
     * method's shortest run of easy running, and for any run what is not easy running.
     */
    private class Lane(
        private val plan: AnalysedPlan,
        val run: ClassifiedWorkout,
        easyFloor: Double,
    ) {
        private val steps = checkNotNull(run.workout.doc).steps
        private val easy = easyVolume(plan, steps)
        private val unit = ProgressionRule.roundingUnit(plan.method.volumeUnit, plan.distanceUnit)
        private val top = VolumeMath.wholeUnits(easy - VOLUME_EPSILON, unit)
        private val floor =
            (run.volume - easy).let { kept ->
                when (run.kind) {
                    WorkoutKind.EASY, WorkoutKind.LONG -> maxOf(easyFloor, kept)
                    else -> kept + minOf(easy, plan.method.easyRunMinimum)
                }
            }
        private val memo = HashMap<Int, Pair<List<StepNode>, Double>?>()
        var state = UNCHANGED

        private fun at(k: Int): Pair<List<StepNode>, Double>? =
            memo.getOrPut(k) { shortened(plan, run, steps, easy - k * unit)?.let { it to workoutVolume(plan, run, it) } }

        fun volumeAt(k: Int): Double = if (k == UNCHANGED) run.volume else checkNotNull(at(k)).second

        val volume: Double get() = volumeAt(state)

        /** The next state down whose volume is less and still at its floor, or null. */
        fun down(): Int? {
            var k = minOf(state, top + 1) - 1
            while (k >= 0) {
                val next = at(k)?.second ?: return null
                if (next < volume - VOLUME_EPSILON) return k.takeIf { next >= floor - VOLUME_EPSILON }
                k--
            }
            return null
        }

        /** The next state up whose volume is more, [UNCHANGED] past the last; null while unchanged. */
        fun up(): Int? {
            if (state == UNCHANGED) return null
            var k = state + 1
            while (k <= top) {
                val next = at(k)?.second
                if (next != null && next > volume + VOLUME_EPSILON) return k
                k++
            }
            return UNCHANGED
        }

        fun cut(): WeekCut? {
            if (state == UNCHANGED) return null
            val (after, volume) = checkNotNull(at(state))
            return WeekCut(run, after, run.volume - volume).takeIf { it.cut > VOLUME_EPSILON }
        }
    }
}
