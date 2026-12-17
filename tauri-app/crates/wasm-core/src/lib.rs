//! Browser/WebAssembly entry points into the pure RunningCoach domain core.

use runningcoach_domain::race_evaluation;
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

fn evaluated_band(value: race_evaluation::PaceBandEvaluation) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: value.fast_sec_per_mi,
        slow_sec_per_mi: value.slow_sec_per_mi,
        fast_display: value.fast_display,
        slow_display: value.slow_display,
    }
}

#[wasm_bindgen]
pub fn evaluate_race(distance_m: f64, time_sec: f64) -> Result<JsValue, JsValue> {
    let evaluation = race_evaluation::evaluate(distance_m, time_sec)
        .map_err(|cause| error(&cause.to_string()))?;
    serde_wasm_bindgen::to_value(&RaceEvaluationDto {
        vdot: evaluation.vdot,
        e: evaluated_band(evaluation.e),
        m: evaluated_band(evaluation.m),
        t: evaluated_band(evaluation.t),
        i: evaluated_band(evaluation.i),
        r: evaluated_band(evaluation.r),
        rest: evaluated_band(evaluation.rest),
    })
    .map_err(|e| error(&format!("Could not encode the race evaluation: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dto_formats_boundary_rollover() {
        let dto = race_evaluation::zones(40.0).expect("valid VDOT");
        assert!(!dto.e.fast_display.ends_with(":60"));
        assert!(!dto.e.slow_display.ends_with(":60"));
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
