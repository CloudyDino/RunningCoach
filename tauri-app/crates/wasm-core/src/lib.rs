//! Browser/WebAssembly entry points into the pure RunningCoach domain core.

#[cfg(target_arch = "wasm32")]
pub mod browser_availability;
#[cfg(target_arch = "wasm32")]
pub mod browser_plan;
#[cfg(target_arch = "wasm32")]
pub mod browser_sign_in;
#[cfg(target_arch = "wasm32")]
pub mod browser_store;
#[cfg(target_arch = "wasm32")]
pub mod browser_transport;
#[cfg(target_arch = "wasm32")]
pub mod session;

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

/// The one conflict oracle over typed write reservations (slice 11 K4), exported for the IDB
/// transaction (slice 00 F6b): `true` when the two write targets overlap. Each argument is a
/// [`Resource`](runningcoach_data::reservation::Resource) in its serde (persisted) form. An
/// argument that cannot be decoded — an unknown variant, say — is an `Err`, and the caller must
/// treat that as a conflict (fail closed), never as "no conflict".
#[wasm_bindgen]
pub fn reservations_conflict(first: JsValue, second: JsValue) -> Result<bool, JsValue> {
    use runningcoach_data::reservation::Resource;
    let first: Resource = serde_wasm_bindgen::from_value(first).map_err(|cause| {
        error(&format!(
            "Could not read the first write reservation: {cause}"
        ))
    })?;
    let second: Resource = serde_wasm_bindgen::from_value(second).map_err(|cause| {
        error(&format!(
            "Could not read the second write reservation: {cause}"
        ))
    })?;
    Ok(runningcoach_app::write_reservations::conflicts(
        &first, &second,
    ))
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

    #[wasm_bindgen_test]
    fn wasm_export_conflicts_typed_reservations() {
        use runningcoach_data::reservation::Resource;
        let folder = |id| {
            serde_wasm_bindgen::to_value(&Resource::Folder {
                owner: "owner".to_string(),
                folder: id,
            })
            .expect("encode the folder")
        };
        let workout = serde_wasm_bindgen::to_value(&Resource::Workout {
            owner: "owner".to_string(),
            folder: 7,
            workout: 42,
        })
        .expect("encode the workout");
        // The same folder scope: the workout overlaps the folder, in both directions.
        assert!(reservations_conflict(folder(7), workout.clone()).expect("the check"));
        assert!(reservations_conflict(workout, folder(7)).expect("the check"));
        // A different folder scope: separate.
        assert!(!reservations_conflict(folder(7), folder(8)).expect("the check"));
    }

    #[wasm_bindgen_test]
    fn wasm_export_fails_closed_on_an_unreadable_reservation() {
        use runningcoach_data::reservation::Resource;
        let folder = serde_wasm_bindgen::to_value(&Resource::Folder {
            owner: "owner".to_string(),
            folder: 7,
        })
        .expect("encode the folder");
        // An argument that is not a readable reservation is an Err, which the caller fails closed on.
        let unreadable = JsValue::from(42);
        assert!(reservations_conflict(unreadable.clone(), folder.clone()).is_err());
        assert!(reservations_conflict(folder, unreadable).is_err());
    }

    #[wasm_bindgen_test]
    fn athlete_clock_uses_compiled_i_ana_data_for_daylight_saving() {
        use chrono::{DateTime, Utc};

        let instant = |text: &str| {
            DateTime::parse_from_rfc3339(text)
                .unwrap()
                .with_timezone(&Utc)
        };
        assert_eq!(
            runningcoach_app::athlete_clock::athlete_date_at(
                Some("America/New_York"),
                instant("2026-03-08T04:30:00Z"),
            )
            .unwrap()
            .to_string(),
            "2026-03-07"
        );
        assert_eq!(
            runningcoach_app::athlete_clock::athlete_date_at(
                Some("America/New_York"),
                instant("2026-03-08T07:30:00Z"),
            )
            .unwrap()
            .to_string(),
            "2026-03-08"
        );
    }

    #[wasm_bindgen_test]
    fn athlete_clock_rejects_unknown_zones_without_a_network_fallback() {
        use chrono::{DateTime, Utc};

        let instant = DateTime::parse_from_rfc3339("2026-03-08T04:30:00Z")
            .unwrap()
            .with_timezone(&Utc);
        assert_eq!(
            None,
            runningcoach_app::athlete_clock::athlete_date_at(Some("Not/AZone"), instant)
        );
    }

    #[wasm_bindgen_test(async)]
    async fn availability_exports_stay_unavailable_after_capability_wiring() {
        use chrono::NaiveDate;
        use runningcoach_app::availability_service::{SpanEditorTarget, SpanFields};
        use runningcoach_data::dtos::AvailabilityCategory;
        use runningcoach_domain::availability::Availability;

        let target = SpanEditorTarget::New {
            category: AvailabilityCategory::Holiday,
            first: NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
            last: NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
        };
        let operation = runningcoach_app::availability_service::SpanSaveOperation::Create {
            intent_ref: serde_json::from_str(r#""intent-ref""#).unwrap(),
            fields: SpanFields::new(
                AvailabilityCategory::Holiday,
                NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
                NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
                Availability::Unavailable,
                None,
                "Holiday",
                Option::<String>::None,
            )
            .unwrap(),
        };
        for _ in 0..100 {
            let error = crate::session::availability_open_span_editor(
                serde_wasm_bindgen::to_value(&target).unwrap(),
            )
            .await
            .expect_err("production availability is still disabled");
            assert_eq!(
                "UNAVAILABLE",
                serde_wasm_bindgen::from_value::<crate::session::CommandErrorV1>(error)
                    .unwrap()
                    .code
            );

            let error = crate::session::availability_save_span(
                serde_wasm_bindgen::to_value(&operation).unwrap(),
            )
            .await
            .expect_err("production availability save is still disabled");
            assert_eq!(
                "UNAVAILABLE",
                serde_wasm_bindgen::from_value::<crate::session::CommandErrorV1>(error)
                    .unwrap()
                    .code
            );
        }
    }
}
