//! Browser/WebAssembly entry points into the pure RunningCoach domain core.

use serde::{Deserialize, Serialize};
use wasm_bindgen::prelude::*;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PaceBandDto {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
    pub fast_display: String,
    pub slow_display: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct RaceEvaluationDto {
    pub vdot: f64,
    pub e: PaceBandDto,
    pub m: PaceBandDto,
    pub t: PaceBandDto,
    pub i: PaceBandDto,
    pub r: PaceBandDto,
    pub rest: PaceBandDto,
}

fn error(message: &str) -> JsValue {
    JsValue::from_str(message)
}

fn band(value: &runningcoach_domain::workout_model::PaceBand) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: value.fast_sec_per_mi,
        slow_sec_per_mi: value.slow_sec_per_mi,
        fast_display: runningcoach_domain::time_format::format_pace(value.fast_sec_per_mi),
        slow_display: runningcoach_domain::time_format::format_pace(value.slow_sec_per_mi),
    }
}

#[wasm_bindgen]
pub fn evaluate_race(distance_m: f64, time_sec: f64) -> Result<JsValue, JsValue> {
    if !distance_m.is_finite() || distance_m <= 0.0 {
        return Err(error("Race distance must be a positive finite number."));
    }
    if !time_sec.is_finite() || time_sec <= 0.0 {
        return Err(error("Race time must be a positive finite number."));
    }
    let vdot = runningcoach_domain::vdot::vdot(distance_m, time_sec);
    if !runningcoach_domain::vdot::is_plausible(vdot) {
        return Err(error(&format!(
            "Those race values produce an implausible VDOT ({vdot:.2})."
        )));
    }
    let zones = runningcoach_domain::vdot::zones(vdot);
    serde_wasm_bindgen::to_value(&RaceEvaluationDto {
        vdot,
        e: band(&zones.e),
        m: band(&zones.m),
        t: band(&zones.t),
        i: band(&zones.i),
        r: band(&zones.r),
        rest: band(&zones.rest),
    })
    .map_err(|e| error(&format!("Could not encode the race evaluation: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dto_formats_boundary_rollover() {
        let dto = band(&runningcoach_domain::workout_model::PaceBand::new(
            359.5, 599.9,
        ));
        assert_eq!(dto.fast_display, "6:00");
        assert_eq!(dto.slow_display, "10:00");
    }
}

#[cfg(all(test, target_arch = "wasm32"))]
mod wasm_tests {
    use super::*;
    use wasm_bindgen_test::*;

    #[wasm_bindgen_test]
    fn wasm_export_evaluates_a_race() {
        let result = evaluate_race(10_000.0, 3_300.0).expect("valid race");
        let evaluation: RaceEvaluationDto = serde_wasm_bindgen::from_value(result).expect("DTO");
        assert!(runningcoach_domain::vdot::is_plausible(evaluation.vdot));
        assert!(!evaluation.e.fast_display.is_empty());
    }

    #[wasm_bindgen_test]
    fn wasm_export_rejects_invalid_races() {
        assert!(evaluate_race(0.0, 3_300.0).is_err());
        assert!(evaluate_race(10_000.0, 0.0).is_err());
        assert!(evaluate_race(1.0, 1.0).is_err());
    }
}
