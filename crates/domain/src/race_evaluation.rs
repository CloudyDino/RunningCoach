//! Shared, platform-neutral evaluation of a race result.

use crate::time_format;
use crate::vdot;
use crate::workout_model::PaceBand;

#[derive(Debug, Clone, PartialEq)]
pub struct RaceEvaluation {
    pub vdot: f64,
    pub e: PaceBandEvaluation,
    pub m: PaceBandEvaluation,
    pub t: PaceBandEvaluation,
    pub i: PaceBandEvaluation,
    pub r: PaceBandEvaluation,
    pub rest: PaceBandEvaluation,
}

#[derive(Debug, Clone, PartialEq)]
pub struct PaceBandEvaluation {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
    pub fast_display: String,
    pub slow_display: String,
}

#[derive(Debug, Clone, PartialEq)]
pub struct RaceEvaluationError(pub &'static str);

impl std::fmt::Display for RaceEvaluationError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for RaceEvaluationError {}

pub fn evaluate(distance_m: f64, time_sec: f64) -> Result<RaceEvaluation, RaceEvaluationError> {
    if !distance_m.is_finite() || distance_m <= 0.0 {
        return Err(RaceEvaluationError(
            "Race distance must be a positive finite number.",
        ));
    }
    if !time_sec.is_finite() || time_sec <= 0.0 {
        return Err(RaceEvaluationError(
            "Race time must be a positive finite number.",
        ));
    }
    let value = vdot::vdot(distance_m, time_sec);
    if !vdot::is_plausible(value) {
        return Err(RaceEvaluationError(
            "Those race values produce an implausible VDOT.",
        ));
    }
    let zones = vdot::zones(value);
    Ok(RaceEvaluation {
        vdot: value,
        e: band(&zones.e),
        m: band(&zones.m),
        t: band(&zones.t),
        i: band(&zones.i),
        r: band(&zones.r),
        rest: band(&zones.rest),
    })
}

pub fn zones(value: f64) -> Result<RaceEvaluation, RaceEvaluationError> {
    if !vdot::is_plausible(value) {
        return Err(RaceEvaluationError(
            "VDOT must be within the supported running range.",
        ));
    }
    let zones = vdot::zones(value);
    Ok(RaceEvaluation {
        vdot: value,
        e: band(&zones.e),
        m: band(&zones.m),
        t: band(&zones.t),
        i: band(&zones.i),
        r: band(&zones.r),
        rest: band(&zones.rest),
    })
}

fn band(value: &PaceBand) -> PaceBandEvaluation {
    PaceBandEvaluation {
        fast_sec_per_mi: value.fast_sec_per_mi,
        slow_sec_per_mi: value.slow_sec_per_mi,
        fast_display: time_format::format_pace(value.fast_sec_per_mi),
        slow_display: time_format::format_pace(value.slow_sec_per_mi),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluation_uses_domain_rollover_formatting() {
        let zones = zones(40.0).expect("plausible VDOT");
        for band in [
            &zones.e,
            &zones.m,
            &zones.t,
            &zones.i,
            &zones.r,
            &zones.rest,
        ] {
            assert!(!band.fast_display.ends_with(":60"));
            assert!(!band.slow_display.ends_with(":60"));
        }
    }

    #[test]
    fn evaluation_rejects_invalid_races() {
        assert!(evaluate(0.0, 3_300.0).is_err());
        assert!(evaluate(10_000.0, 0.0).is_err());
        assert!(evaluate(1.0, 1.0).is_err());
    }
}
