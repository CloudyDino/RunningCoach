//! Tauri 2 shell for the RunningCoach migration (issue #22).
//!
//! The UI is deliberately minimal for now — the priority is feature and behavior parity of the domain, which lives
//! in `crates/domain`. These commands are a narrow, honest slice of it so the app does something real while the
//! frontend grows: VDOT from a race, the pace zones one VDOT implies, decimal/pace/duration presentation, the race
//! distance band, and plan-week counting. More commands land as the generator and rules engine are ported.

use runningcoach_domain::{
    calendar_math, decimal_format, distance_band, time_format, vdot, workout_model,
};
use serde::Serialize;
use std::fmt;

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

fn band(b: &workout_model::PaceBand) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: b.fast_sec_per_mi,
        slow_sec_per_mi: b.slow_sec_per_mi,
        fast_display: time_format::format_pace(b.fast_sec_per_mi),
        slow_display: time_format::format_pace(b.slow_sec_per_mi),
    }
}

/// VDOT implied by covering `distance_m` in `time_sec`.
#[tauri::command]
fn vdot_from_race(distance_m: f64, time_sec: f64) -> Result<f64, CommandError> {
    if !distance_m.is_finite() || distance_m <= 0.0 {
        return Err(CommandError::invalid_input(
            "Race distance must be a positive finite number.",
        ));
    }
    if !time_sec.is_finite() || time_sec <= 0.0 {
        return Err(CommandError::invalid_input(
            "Race time must be a positive finite number.",
        ));
    }
    let result = vdot::vdot(distance_m, time_sec);
    if !result.is_finite() {
        return Err(CommandError::invalid_input(
            "Those race values do not produce a finite VDOT.",
        ));
    }
    if !vdot::is_plausible(result) {
        return Err(CommandError::invalid_input(format!(
            "Those race values produce an implausible VDOT ({result:.2})."
        )));
    }
    Ok(result)
}

/// The pace bands one VDOT implies.
#[tauri::command]
fn pace_zones(vdot: f64) -> Result<PaceZonesDto, CommandError> {
    if !vdot::is_plausible(vdot) {
        return Err(CommandError::invalid_input(format!(
            "VDOT must be between {} and {}.",
            vdot::MIN_PLAUSIBLE_VDOT,
            vdot::MAX_PLAUSIBLE_VDOT
        )));
    }
    let z = vdot::zones(vdot);
    Ok(PaceZonesDto {
        vdot: z.vdot,
        e: band(&z.e),
        m: band(&z.m),
        t: band(&z.t),
        i: band(&z.i),
        r: band(&z.r),
        rest: band(&z.rest),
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
        let dto = band(&workout_model::PaceBand::new(359.5, 599.9));
        assert_eq!(dto.fast_display, "6:00");
        assert_eq!(dto.slow_display, "10:00");
    }
}
