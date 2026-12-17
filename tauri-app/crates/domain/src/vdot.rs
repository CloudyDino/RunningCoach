//! Daniels/Gilbert VDOT maths — Vdot.kt, ported from `R/scripts/vdot.py`.
//! Velocities are m/min, times seconds, paces sec/mi.

use crate::constants::{METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::workout_model::PaceBand;

/// Fraction of VO2max each training pace is run at. Fitted to Daniels' pace table rows at VDOT 33 and 34
/// (Daniels ch. 5), as in `R/scripts/vdot.py`; E_FAST and E_SLOW are the quick and slow edges of easy.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum ZonePoint {
    EFast,
    ESlow,
    M,
    T,
    I,
    R,
}

impl ZonePoint {
    pub fn fraction(self) -> f64 {
        match self {
            ZonePoint::EFast => 0.732,
            ZonePoint::ESlow => 0.639,
            ZonePoint::M => 0.8465,
            ZonePoint::T => 0.8805,
            ZonePoint::I => 0.990,
            ZonePoint::R => 1.075,
        }
    }
}

/// The pace bands one VDOT implies; `rest` is the deliberately wide recovery band.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PaceZones {
    pub vdot: f64,
    pub e: PaceBand,
    pub m: PaceBand,
    pub t: PaceBand,
    pub i: PaceBand,
    pub r: PaceBand,
    pub rest: PaceBand,
}

const BISECT_ITERATIONS: u32 = 200;
const RACE_TIME_MIN_SEC: f64 = 200.0;

/// The fastest fitness a plan or a goal prediction is built from: past it, a VDOT is no runner's (the record is ~85).
pub const MAX_PLAUSIBLE_VDOT: f64 = 100.0;

/// The slowest fitness a plan or a goal prediction is built from: under it, a VDOT is no runner's either.
pub const MIN_PLAUSIBLE_VDOT: f64 = 10.0;

// Wider than the Python port's 20000 s so a slow marathon (a 6:00 marathon is VDOT 22.7) is solved, not clamped.
const RACE_TIME_MAX_SEC: f64 = 100000.0;
const VELOCITY_MIN_M_PER_MIN: f64 = 50.0;
const VELOCITY_MAX_M_PER_MIN: f64 = 500.0;

// A range, not a single pace, so the session is runnable; spreads in sec/mi either side of the zone pace.
const M_FAST_SPREAD: f64 = 5.0;
const M_SLOW_SPREAD: f64 = 24.0;
const T_SPREAD: f64 = 3.0;
const I_SPREAD: f64 = 5.0;
const R_SPREAD: f64 = 3.0;

// Starts past the slow end of easy and ends slower than any walk, so intervals.icu credits recovery
// steps with distance (it credits none to an untargeted step) and no recovery can fall outside it.
const REST_FAST_OFFSET: f64 = 15.0;
const REST_SLOW_OFFSET: f64 = 90.0;

/// Where the Kotlin `requireNotNull` throws `IllegalArgumentException`.
#[derive(Debug, Clone, PartialEq)]
pub struct VdotError(pub String);

impl std::fmt::Display for VdotError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for VdotError {}

/// Aerobic demand (ml/kg/min) of running at `v_m_per_min`.
pub fn vo2_at(v_m_per_min: f64) -> f64 {
    -4.60 + 0.182258 * v_m_per_min + 0.000104 * v_m_per_min * v_m_per_min
}

/// Fraction of VO2max a runner can hold for a race lasting `t_min` minutes.
pub fn pct_sustainable(t_min: f64) -> f64 {
    0.8 + 0.1894393 * (-0.012778 * t_min).exp() + 0.2989558 * (-0.1932605 * t_min).exp()
}

/// VDOT implied by covering `distance_m` in `time_sec`.
pub fn vdot(distance_m: f64, time_sec: f64) -> f64 {
    let minutes = time_sec / SECONDS_PER_MINUTE as f64;
    vo2_at(distance_m / minutes) / pct_sustainable(minutes)
}

/// Race time a runner of `vdot` is predicted to cover `distance_m` in; errs when it falls outside the solver's range.
pub fn race_time_sec(vdot: f64, distance_m: f64) -> Result<f64, VdotError> {
    race_time_sec_or_null(vdot, distance_m).ok_or_else(|| {
        VdotError(format!(
            "No race time between {RACE_TIME_MIN_SEC} s and {RACE_TIME_MAX_SEC} s for VDOT {vdot} over {distance_m} m"
        ))
    })
}

/// `race_time_sec`, or None when the predicted time falls outside the solver's range, so validation need not throw.
pub fn race_time_sec_or_null(vdot: f64, distance_m: f64) -> Option<f64> {
    let f = |s: f64| vdot - crate::vdot::vdot(distance_m, s);
    // Bisection returns a bracket edge when the root lies outside it; refuse instead of reporting that edge.
    if f(RACE_TIME_MIN_SEC) <= 0.0 && f(RACE_TIME_MAX_SEC) >= 0.0 {
        Some(bisect(RACE_TIME_MIN_SEC, RACE_TIME_MAX_SEC, &f))
    } else {
        None
    }
}

/// Whether `vdot` is a fitness a runner can have: MIN to MAX plausible (user decision 2026-12-14). Only plan
/// validation and goal prediction refuse others: the paces of any VDOT the solver reaches are still solved.
pub fn is_plausible(vdot: f64) -> bool {
    vdot.is_finite() && (MIN_PLAUSIBLE_VDOT..=MAX_PLAUSIBLE_VDOT).contains(&vdot)
}

/// `race_time_sec_or_null`, or None too when `vdot` is not `is_plausible`: for a prediction that must not extrapolate.
pub fn plausible_race_time_sec_or_null(vdot: f64, distance_m: f64) -> Option<f64> {
    if is_plausible(vdot) {
        race_time_sec_or_null(vdot, distance_m)
    } else {
        None
    }
}

/// The velocity whose aerobic demand is `vo2`; inverse of `vo2_at`.
pub fn velocity_for_vo2(vo2: f64) -> f64 {
    bisect(VELOCITY_MIN_M_PER_MIN, VELOCITY_MAX_M_PER_MIN, &|v| {
        vo2_at(v) - vo2
    })
}

pub fn pace_sec_per_mi(vdot: f64, point: ZonePoint) -> f64 {
    METERS_PER_MILE / velocity_for_vo2(point.fraction() * vdot) * SECONDS_PER_MINUTE as f64
}

/// The VDOT whose `point` pace is `sec_per_mi`; the inverse of `pace_sec_per_mi`.
pub fn from_pace(sec_per_mi: f64, point: ZonePoint) -> f64 {
    vo2_at(METERS_PER_MILE / sec_per_mi * SECONDS_PER_MINUTE as f64) / point.fraction()
}

/// Average pace of the race over `distance_m` that `vdot` predicts.
pub fn race_pace_sec_per_mi(vdot: f64, distance_m: f64) -> Result<f64, VdotError> {
    Ok(race_time_sec(vdot, distance_m)? / (distance_m / METERS_PER_MILE))
}

pub fn zones(vdot: f64) -> PaceZones {
    let e_slow = pace_sec_per_mi(vdot, ZonePoint::ESlow);
    let m = pace_sec_per_mi(vdot, ZonePoint::M);
    let t = pace_sec_per_mi(vdot, ZonePoint::T);
    let i = pace_sec_per_mi(vdot, ZonePoint::I);
    let r = pace_sec_per_mi(vdot, ZonePoint::R);
    PaceZones {
        vdot,
        e: PaceBand::new(pace_sec_per_mi(vdot, ZonePoint::EFast), e_slow),
        m: PaceBand::new(m - M_FAST_SPREAD, m + M_SLOW_SPREAD),
        t: PaceBand::new(t - T_SPREAD, t + T_SPREAD),
        i: PaceBand::new(i - I_SPREAD, i + I_SPREAD),
        r: PaceBand::new(r - R_SPREAD, r + R_SPREAD),
        rest: PaceBand::new(e_slow + REST_FAST_OFFSET, e_slow + REST_SLOW_OFFSET),
    }
}

/// Root of `f`, which must rise across `lo..=hi`; 200 iterations, as in the Python port, converge to the double root.
fn bisect(lo: f64, hi: f64, f: &dyn Fn(f64) -> f64) -> f64 {
    let mut low = lo;
    let mut high = hi;
    for _ in 0..BISECT_ITERATIONS {
        let mid = (low + high) / 2.0;
        if f(mid) < 0.0 {
            low = mid;
        } else {
            high = mid;
        }
    }
    (low + high) / 2.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vo2_and_pct_round_trip() {
        // A 5K in 25:27 is VDOT 37.5 per Daniels' table (scripts/vdot.py self-test agrees to 1.4 s/mi).
        let v = vdot(5000.0, 25.0 * 60.0 + 27.0);
        assert!((v - 37.5).abs() < 0.1, "vdot={v}");
        // pct at 60 min is ~0.8 + small terms; sanity: it decreases with time.
        assert!(pct_sustainable(30.0) > pct_sustainable(60.0));
    }

    #[test]
    fn race_time_round_trips() {
        let t = race_time_sec(33.0, 10000.0).unwrap();
        let back = vdot(10000.0, t);
        assert!((back - 33.0).abs() < 0.01, "back={back}");
    }

    #[test]
    fn implausible_vdot_gives_none() {
        // raceTimeSecOrNull refuses only when the root falls outside the solver's bracket: a VDOT above the
        // 3:20-5K fitness (~441) has no root in [200, 100000] s.
        assert!(race_time_sec_or_null(500.0, 5000.0).is_none());
        assert!(race_time_sec_or_null(33.0, 5000.0).is_some());
        // 5.0 is solvable (a root exists), just not plausible.
        assert!(race_time_sec_or_null(5.0, 5000.0).is_some());
        // plausibleRaceTimeSecOrNull additionally refuses non-plausible VDOTs.
        assert!(plausible_race_time_sec_or_null(5.0, 5000.0).is_none());
        assert!(plausible_race_time_sec_or_null(33.0, 5000.0).is_some());
    }

    #[test]
    fn plausible_bounds() {
        assert!(is_plausible(10.0));
        assert!(is_plausible(100.0));
        assert!(!is_plausible(9.99));
        assert!(!is_plausible(100.01));
        assert!(!is_plausible(f64::NAN));
        assert!(!is_plausible(f64::INFINITY));
    }

    #[test]
    fn zones_have_expected_spreads() {
        let z = zones(33.0);
        // M band: fast = pace - 5, slow = pace + 24 -> slow - fast = 29.
        assert!((z.m.slow_sec_per_mi - z.m.fast_sec_per_mi - 29.0).abs() < 1e-9);
        assert!((z.t.slow_sec_per_mi - z.t.fast_sec_per_mi - 6.0).abs() < 1e-9);
        assert!((z.i.slow_sec_per_mi - z.i.fast_sec_per_mi - 10.0).abs() < 1e-9);
        assert!((z.r.slow_sec_per_mi - z.r.fast_sec_per_mi - 6.0).abs() < 1e-9);
        // Rest starts past the slow end of easy.
        assert!(z.rest.fast_sec_per_mi > z.e.slow_sec_per_mi);
        assert!((z.rest.slow_sec_per_mi - z.rest.fast_sec_per_mi - 75.0).abs() < 1e-9);
    }

    #[test]
    fn pace_and_vdot_inverse() {
        let p = pace_sec_per_mi(33.0, ZonePoint::T);
        let back = from_pace(p, ZonePoint::T);
        assert!((back - 33.0).abs() < 0.01, "back={back}");
    }
}
