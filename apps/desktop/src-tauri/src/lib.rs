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

#[derive(Serialize)]
pub struct PaceBandDto {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
}

#[derive(Serialize)]
pub struct PaceZonesDto {
    pub vdot: f64,
    pub e: PaceBandDto,
    pub m: PaceBandDto,
    pub t: PaceBandDto,
    pub i: PaceBandDto,
    pub r: PaceBandDto,
    pub rest: PaceBandDto,
}

fn band(b: &workout_model::PaceBand) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: b.fast_sec_per_mi,
        slow_sec_per_mi: b.slow_sec_per_mi,
    }
}

/// VDOT implied by covering `distance_m` in `time_sec`.
#[tauri::command]
fn vdot_from_race(distance_m: f64, time_sec: f64) -> f64 {
    vdot::vdot(distance_m, time_sec)
}

/// The pace bands one VDOT implies.
#[tauri::command]
fn pace_zones(vdot: f64) -> PaceZonesDto {
    let z = vdot::zones(vdot);
    PaceZonesDto {
        vdot: z.vdot,
        e: band(&z.e),
        m: band(&z.m),
        t: band(&z.t),
        i: band(&z.i),
        r: band(&z.r),
        rest: band(&z.rest),
    }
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
    let parse = |s: &str| chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").map_err(|e| e.to_string());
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