package com.runningcoach.domain

import kotlin.math.exp

/**
 * Fraction of VO2max each training pace is run at. Fitted to Daniels' pace table rows at VDOT 33 and 34
 * (Daniels ch. 5), as in `R/scripts/vdot.py`; E_FAST and E_SLOW are the quick and slow edges of easy.
 */
enum class ZonePoint(
    val fraction: Double,
) {
    E_FAST(0.732),
    E_SLOW(0.639),
    M(0.8465),
    T(0.8805),
    I(0.990),
    R(1.075),
}

/** The pace bands one VDOT implies; [rest] is the deliberately wide recovery band. */
data class PaceZones(
    val vdot: Double,
    val e: PaceBand,
    val m: PaceBand,
    val t: PaceBand,
    val i: PaceBand,
    val r: PaceBand,
    val rest: PaceBand,
)

/** Daniels/Gilbert VDOT maths, ported from `R/scripts/vdot.py`. Velocities are m/min, times seconds, paces sec/mi. */
object Vdot {
    private const val BISECT_ITERATIONS = 200
    private const val RACE_TIME_MIN_SEC = 200.0

    /** The fastest fitness a plan or a goal prediction is built from: past it, a VDOT is no runner's (the record is ~85). */
    const val MAX_PLAUSIBLE_VDOT = 100.0

    /** The slowest fitness a plan or a goal prediction is built from: under it, a VDOT is no runner's either. */
    const val MIN_PLAUSIBLE_VDOT = 10.0

    // Wider than the Python port's 20000 s so a slow marathon (a 6:00 marathon is VDOT 22.7) is solved, not clamped.
    private const val RACE_TIME_MAX_SEC = 100000.0
    private const val VELOCITY_MIN_M_PER_MIN = 50.0
    private const val VELOCITY_MAX_M_PER_MIN = 500.0

    // A range, not a single pace, so the session is runnable; spreads in sec/mi either side of the zone pace.
    private const val M_FAST_SPREAD = 5.0
    private const val M_SLOW_SPREAD = 24.0
    private const val T_SPREAD = 3.0
    private const val I_SPREAD = 5.0
    private const val R_SPREAD = 3.0

    // Starts past the slow end of easy and ends slower than any walk, so intervals.icu credits recovery
    // steps with distance (it credits none to an untargeted step) and no recovery can fall outside it.
    private const val REST_FAST_OFFSET = 15.0
    private const val REST_SLOW_OFFSET = 90.0

    /** Aerobic demand (ml/kg/min) of running at [vMPerMin]. */
    fun vo2At(vMPerMin: Double): Double = -4.60 + 0.182258 * vMPerMin + 0.000104 * vMPerMin * vMPerMin

    /** Fraction of VO2max a runner can hold for a race lasting [tMin] minutes. */
    fun pctSustainable(tMin: Double): Double = 0.8 + 0.1894393 * exp(-0.012778 * tMin) + 0.2989558 * exp(-0.1932605 * tMin)

    /** VDOT implied by covering [distanceM] in [timeSec]. */
    fun vdot(
        distanceM: Double,
        timeSec: Double,
    ): Double {
        val minutes = timeSec / SECONDS_PER_MINUTE
        return vo2At(distanceM / minutes) / pctSustainable(minutes)
    }

    /** Race time a runner of [vdot] is predicted to cover [distanceM] in; throws when it falls outside the solver's range. */
    fun raceTimeSec(
        vdot: Double,
        distanceM: Double,
    ): Double =
        requireNotNull(raceTimeSecOrNull(vdot, distanceM)) {
            "No race time between $RACE_TIME_MIN_SEC s and $RACE_TIME_MAX_SEC s for VDOT $vdot over $distanceM m"
        }

    /** [raceTimeSec], or null when the predicted time falls outside the solver's range, so validation need not throw. */
    fun raceTimeSecOrNull(
        vdot: Double,
        distanceM: Double,
    ): Double? {
        val f = { s: Double -> vdot - vdot(distanceM, s) }
        // Bisection returns a bracket edge when the root lies outside it; refuse instead of reporting that edge.
        return if (f(RACE_TIME_MIN_SEC) <= 0 && f(RACE_TIME_MAX_SEC) >= 0) bisect(RACE_TIME_MIN_SEC, RACE_TIME_MAX_SEC, f) else null
    }

    /**
     * Whether [vdot] is a fitness a runner can have: [MIN_PLAUSIBLE_VDOT] to [MAX_PLAUSIBLE_VDOT] (user decision
     * 2026-12-14). Only plan validation and goal prediction refuse others: the paces of any VDOT the solver reaches are
     * still solved ([raceTimeSecOrNull]), so a slow runner below Daniels' table is paced.
     */
    fun isPlausible(vdot: Double): Boolean = vdot.isFinite() && vdot in MIN_PLAUSIBLE_VDOT..MAX_PLAUSIBLE_VDOT

    /** [raceTimeSecOrNull], or null too when [vdot] is not [isPlausible]: for a prediction that must not extrapolate. */
    fun plausibleRaceTimeSecOrNull(
        vdot: Double,
        distanceM: Double,
    ): Double? = if (isPlausible(vdot)) raceTimeSecOrNull(vdot, distanceM) else null

    /** The velocity whose aerobic demand is [vo2]; inverse of [vo2At]. */
    fun velocityForVo2(vo2: Double): Double = bisect(VELOCITY_MIN_M_PER_MIN, VELOCITY_MAX_M_PER_MIN) { v -> vo2At(v) - vo2 }

    fun paceSecPerMi(
        vdot: Double,
        point: ZonePoint,
    ): Double = METERS_PER_MILE / velocityForVo2(point.fraction * vdot) * SECONDS_PER_MINUTE

    /** The VDOT whose [point] pace is [secPerMi]; the inverse of [paceSecPerMi]. */
    fun fromPace(
        secPerMi: Double,
        point: ZonePoint,
    ): Double = vo2At(METERS_PER_MILE / secPerMi * SECONDS_PER_MINUTE) / point.fraction

    /** Average pace of the race over [distanceM] that [vdot] predicts. */
    fun racePaceSecPerMi(
        vdot: Double,
        distanceM: Double,
    ): Double = raceTimeSec(vdot, distanceM) / (distanceM / METERS_PER_MILE)

    fun zones(vdot: Double): PaceZones {
        val eSlow = paceSecPerMi(vdot, ZonePoint.E_SLOW)
        val m = paceSecPerMi(vdot, ZonePoint.M)
        val t = paceSecPerMi(vdot, ZonePoint.T)
        val i = paceSecPerMi(vdot, ZonePoint.I)
        val r = paceSecPerMi(vdot, ZonePoint.R)
        return PaceZones(
            vdot = vdot,
            e = PaceBand(paceSecPerMi(vdot, ZonePoint.E_FAST), eSlow),
            m = PaceBand(m - M_FAST_SPREAD, m + M_SLOW_SPREAD),
            t = PaceBand(t - T_SPREAD, t + T_SPREAD),
            i = PaceBand(i - I_SPREAD, i + I_SPREAD),
            r = PaceBand(r - R_SPREAD, r + R_SPREAD),
            rest = PaceBand(eSlow + REST_FAST_OFFSET, eSlow + REST_SLOW_OFFSET),
        )
    }

    /** Root of [f], which must rise across [lo]..[hi]; 200 iterations, as in the Python port, converge to the double root. */
    private fun bisect(
        lo: Double,
        hi: Double,
        f: (Double) -> Double,
    ): Double {
        var low = lo
        var high = hi
        repeat(BISECT_ITERATIONS) {
            val mid = (low + high) / 2
            if (f(mid) < 0) low = mid else high = mid
        }
        return (low + high) / 2
    }
}
