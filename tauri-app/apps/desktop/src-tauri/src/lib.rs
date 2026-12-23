//! Tauri 2 shell for the RunningCoach migration (issue #22).
//!
//! The UI is deliberately minimal for now — the priority is feature and behavior parity of the domain, which lives
//! in `crates/domain`. These commands are a narrow, honest slice of it so the app does something real while the
//! frontend grows: VDOT from a race, the pace zones one VDOT implies, decimal/pace/duration presentation, the race
//! distance band, and plan-week counting. More commands land as the generator and rules engine are ported.

use runningcoach_data::desktop_preferences_access::{
    DesktopCredentialPorts, DesktopPreferencesAccess,
};
use runningcoach_data::secret_store::KeyringSecretStore;
use runningcoach_domain::{
    calendar_math, decimal_format, distance_band, race_evaluation, time_format, workout_model,
};
use serde::Serialize;
use std::fmt;
use tauri::Manager;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PaceBandDto {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
    pub fast_display: String,
    pub slow_display: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PaceZonesDto {
    pub vdot: f64,
    pub e: PaceBandDto,
    pub m: PaceBandDto,
    pub t: PaceBandDto,
    pub i: PaceBandDto,
    pub r: PaceBandDto,
    pub rest: PaceBandDto,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct CommandError {
    pub code: &'static str,
    pub message: String,
}

impl CommandError {
    fn invalid_input(message: impl Into<String>) -> Self {
        Self {
            code: "INVALID_INPUT",
            message: message.into(),
        }
    }
}

impl fmt::Display for CommandError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for CommandError {}

fn evaluated_band(b: race_evaluation::PaceBandEvaluation) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: b.fast_sec_per_mi,
        slow_sec_per_mi: b.slow_sec_per_mi,
        fast_display: b.fast_display,
        slow_display: b.slow_display,
    }
}

/// VDOT implied by covering `distance_m` in `time_sec`.
#[tauri::command]
fn vdot_from_race(distance_m: f64, time_sec: f64) -> Result<f64, CommandError> {
    race_evaluation::evaluate(distance_m, time_sec)
        .map(|evaluation| evaluation.vdot)
        .map_err(|error| CommandError::invalid_input(error.to_string()))
}

/// The pace bands one VDOT implies.
#[tauri::command]
fn pace_zones(vdot: f64) -> Result<PaceZonesDto, CommandError> {
    let z = race_evaluation::zones(vdot)
        .map_err(|error| CommandError::invalid_input(error.to_string()))?;
    Ok(PaceZonesDto {
        vdot,
        e: evaluated_band(z.e),
        m: evaluated_band(z.m),
        t: evaluated_band(z.t),
        i: evaluated_band(z.i),
        r: evaluated_band(z.r),
        rest: evaluated_band(z.rest),
    })
}

/// `value` rounded half-up to at most two decimal places, without trailing zeros.
#[tauri::command]
fn format_decimal(value: f64) -> Result<String, String> {
    decimal_format::format_decimal(value).map_err(|e| e.to_string())
}

/// `metres` in `unit` ("mi" or "km") as a title states a run's distance.
#[tauri::command]
fn distance_figure(metres: f64, unit: String) -> Result<String, String> {
    let unit = match unit.as_str() {
        "mi" => workout_model::DistanceUnit::MI,
        "km" => workout_model::DistanceUnit::KM,
        other => return Err(format!("unknown unit '{other}'")),
    };
    decimal_format::distance_figure(metres, unit).map_err(|e| e.to_string())
}

/// The standard race distance band a race of `distance_m` metres is read as.
#[tauri::command]
fn race_distance_band(distance_m: f64) -> String {
    format!("{:?}", distance_band::DistanceBand::of(distance_m))
}

/// Weeks from the Monday on or before `start` through `race`'s week, inclusive; dates as `YYYY-MM-DD`.
#[tauri::command]
fn plan_weeks(start: String, race: String) -> Result<i32, String> {
    let parse =
        |s: &str| chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").map_err(|e| e.to_string());
    let start = parse(&start)?;
    let race = parse(&race)?;
    Ok(calendar_math::plan_weeks(start, race))
}

/// `m:ss` for a pace in seconds per mile, rounded half-up to whole seconds.
#[tauri::command]
fn format_pace(sec_per_mi: f64) -> String {
    time_format::format_pace(sec_per_mi)
}

/// A whole number of seconds as a duration: `h:mm:ss` from an hour up, else `m:ss`.
#[tauri::command]
fn format_duration(total_sec: i64) -> String {
    time_format::format_duration(total_sec)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            // Tauri resolves this from the desktop bundle identifier
            // (`com.cloudydino.runningcoach`) in Rust; no frontend path is accepted.
            let config_dir = app.path().app_config_dir()?;
            app.manage(DesktopCredentialPorts::new(
                DesktopPreferencesAccess::from_app_config_dir(config_dir),
                KeyringSecretStore::new(),
            ));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            vdot_from_race,
            pace_zones,
            format_decimal,
            distance_figure,
            race_distance_band,
            plan_weeks,
            format_pace,
            format_duration
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn vdot_command_rejects_non_positive_or_non_finite_inputs() {
        for (distance, time) in [
            (0.0, 1.0),
            (-1.0, 1.0),
            (1.0, 0.0),
            (1.0, f64::NAN),
            (1.0, 1.0),
        ] {
            let error = vdot_from_race(distance, time).expect_err("invalid input");
            assert_eq!(error.code, "INVALID_INPUT");
        }
    }

    #[test]
    fn pace_command_rejects_implausible_vdot() {
        for input in [f64::NEG_INFINITY, 9.99, 100.01, f64::INFINITY, f64::NAN] {
            let error = pace_zones(input).expect_err("implausible VDOT");
            assert_eq!(error.code, "INVALID_INPUT");
        }
    }

    #[test]
    fn pace_dto_uses_domain_rollover_formatting() {
        let dto = race_evaluation::zones(40.0).expect("valid VDOT");
        assert!(!dto.e.fast_display.ends_with(":60"));
        assert!(!dto.e.slow_display.ends_with(":60"));
    }
}
