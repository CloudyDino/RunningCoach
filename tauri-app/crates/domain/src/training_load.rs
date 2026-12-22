//! Intervals.icu pace-load model inputs, athlete calibration and CTL/ATL fitness projections — TrainingLoad.kt.

use crate::num::KotlinSum;
use std::collections::HashMap;

use chrono::{Duration, NaiveDate};

use crate::constants::{METERS_PER_MILE, SECONDS_PER_HOUR};
use crate::run_activity::RunActivity;
use crate::wellness::WellnessRecord;
use crate::workout_model::{LeafStep, StepAmount, StepNode};

/// The pace-load scale: every unit of intensity-squared-hours is multiplied by this, as intervals.icu does.
const PACE_LOAD_SCALE: f64 = 100.0;

/// Intervals.icu pace-load model inputs and a runner-specific calibration derived from completed activities.
#[derive(Debug, Clone, PartialEq)]
pub struct TrainingLoadCalibration {
    pub scale: f64,
}

impl TrainingLoadCalibration {
    /// Fewer valid runs than this deliberately stay uncalibrated.
    pub const MIN_CALIBRATION_RUNS: usize = 3;
}

/// One workout's unscaled pace-load estimate and the value after athlete calibration.
#[derive(Debug, Clone, PartialEq)]
pub struct WorkoutLoadEstimate {
    pub raw_load: f64,
    pub load: f64,
}

/// One day of estimated fitness, fatigue and planned pace-load.
#[derive(Debug, Clone, PartialEq)]
pub struct FitnessProjectionDay {
    pub date: NaiveDate,
    pub fitness: f64,
    pub fatigue: f64,
    pub load: f64,
}

impl FitnessProjectionDay {
    pub fn form(&self) -> f64 {
        self.fitness - self.fatigue
    }
}

/// Pace-based load, in the same TSS-style units as intervals.icu: hours × intensity factor squared × 100.
///
/// A step's intensity factor is its threshold pace divided by its target pace. Distance steps derive duration from
/// distance and target pace; time steps use their stated duration. Repeat steps are expanded in execution order.
///
/// Kotlin's `scale` parameter defaults to 1.0; Rust callers pass it explicitly.
pub fn estimate(
    steps: &[StepNode],
    threshold_pace_sec_per_mi: f64,
    scale: f64,
) -> WorkoutLoadEstimate {
    let raw = raw_load(steps, threshold_pace_sec_per_mi);
    let safe_scale = if scale.is_finite() && scale > 0.0 {
        scale
    } else {
        1.0
    };
    WorkoutLoadEstimate {
        raw_load: raw,
        load: raw * safe_scale,
    }
}

/// Robust athlete-specific scale; fewer than three valid runs deliberately stay uncalibrated.
pub fn calibrate(runs: &[RunActivity], threshold_pace_sec_per_mi: f64) -> TrainingLoadCalibration {
    if !threshold_pace_sec_per_mi.is_finite() || threshold_pace_sec_per_mi <= 0.0 {
        return TrainingLoadCalibration { scale: 1.0 };
    }
    let mut pairs: Vec<(f64, f64)> = Vec::new();
    for run in runs {
        let Some(actual) = run.icu_training_load.filter(|&v| v.is_finite() && v > 0.0) else {
            continue;
        };
        let Some(distance) = run.distance_m.filter(|&v| v.is_finite() && v > 0.0) else {
            continue;
        };
        let Some(duration) = run.moving_time_sec.filter(|&v| v > 0) else {
            continue;
        };
        let pace_sec_per_mi = duration as f64 / (distance / METERS_PER_MILE);
        let raw = pace_load(duration as f64, pace_sec_per_mi, threshold_pace_sec_per_mi);
        if raw <= 0.0 || !raw.is_finite() {
            continue;
        }
        pairs.push((raw, actual));
    }
    if pairs.len() < TrainingLoadCalibration::MIN_CALIBRATION_RUNS {
        return TrainingLoadCalibration { scale: 1.0 };
    }
    let scale = median(
        &pairs
            .iter()
            .map(|(raw, actual)| actual / raw)
            .collect::<Vec<f64>>(),
    );
    TrainingLoadCalibration { scale }
}

fn raw_load(steps: &[StepNode], threshold_pace_sec_per_mi: f64) -> f64 {
    if !threshold_pace_sec_per_mi.is_finite() || threshold_pace_sec_per_mi <= 0.0 {
        return 0.0;
    }
    steps
        .iter()
        .map(|node| match node {
            StepNode::Leaf(step) => leaf_load(step, threshold_pace_sec_per_mi),
            StepNode::Repeat(block) => {
                block
                    .steps
                    .iter()
                    .map(|leaf| leaf_load(leaf, threshold_pace_sec_per_mi))
                    .kotlin_sum()
                    * block.reps.max(0) as f64
            }
        })
        .kotlin_sum()
}

fn leaf_load(step: &LeafStep, threshold_pace_sec_per_mi: f64) -> f64 {
    let pace = step
        .stated_pace
        .or_else(|| step.pace.map(|band| band.mid_sec_per_mi()));
    let Some(duration_sec) = match step.stated_amount() {
        Some(StepAmount::Distance { meters, .. }) => pace
            .filter(|&p| p.is_finite() && p > 0.0)
            .map(|p| meters / METERS_PER_MILE * p)
            .or_else(|| step.duration_sec.map(|s| s as f64)),
        Some(StepAmount::Time { seconds }) => Some(seconds as f64),
        None => step.duration_sec.map(|s| s as f64),
    }
    .filter(|&d| d.is_finite() && d > 0.0) else {
        return 0.0;
    };
    let intensity = pace
        .filter(|&p| p.is_finite() && p > 0.0)
        .map(|p| threshold_pace_sec_per_mi / p)
        .unwrap_or(1.0);
    duration_sec / SECONDS_PER_HOUR as f64 * intensity.powi(2) * PACE_LOAD_SCALE
}

fn pace_load(duration_sec: f64, pace_sec_per_mi: f64, threshold_pace_sec_per_mi: f64) -> f64 {
    let intensity = threshold_pace_sec_per_mi / pace_sec_per_mi;
    duration_sec / SECONDS_PER_HOUR as f64 * intensity.powi(2) * PACE_LOAD_SCALE
}

fn median(values: &[f64]) -> f64 {
    let mut sorted = values.to_vec();
    sorted.sort_by(|a, b| a.total_cmp(b));
    let middle = sorted.len() / 2;
    if sorted.len() % 2 == 1 {
        sorted[middle]
    } else {
        (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}

/// Exponentially smoothed CTL/ATL estimates; initial values use intervals.icu or projected calendar-run loads.
pub const CTL_DAYS: f64 = 42.0;
pub const ATL_DAYS: f64 = 7.0;

/// Selects the projected value on the day before a future plan, or today's value when the plan starts today or
/// earlier. Missing values use [`project`] after the latest complete pair when supplied; otherwise they decay
/// without training. No history defaults to zero, with projected loads still applied when supplied.
///
/// Kotlin's `wellnessAvailable` defaults to true and `projectedLoads` to null; Rust callers pass both explicitly.
pub fn starting_values(
    records: &[WellnessRecord],
    today: NaiveDate,
    start_date: NaiveDate,
    wellness_available: bool,
    projected_loads: Option<&HashMap<NaiveDate, f64>>,
) -> FitnessStartValues {
    let projection_date = if start_date > today {
        start_date - Duration::days(1)
    } else {
        today
    };

    if let Some((date, pair)) = records
        .iter()
        .filter(|record| record.date == projection_date)
        .filter_map(|record| values(record).map(|pair| (record.date, pair)))
        .next_back()
    {
        let source = if date > today {
            FitnessStartSource::Projected
        } else {
            FitnessStartSource::Today
        };
        return FitnessStartValues {
            date,
            fitness: pair.0,
            fatigue: pair.1,
            source,
        };
    }

    // maxByOrNull keeps the first max on ties, so the fold replaces only on a strictly later date.
    let latest = records
        .iter()
        .filter(|record| record.date <= projection_date)
        .filter_map(|record| values(record).map(|pair| (record.date, pair)))
        .reduce(
            |best, current| {
                if current.0 > best.0 {
                    current
                } else {
                    best
                }
            },
        );
    if let Some(loads) = projected_loads {
        let anchor = latest.unwrap_or((today - Duration::days(1), (0.0, 0.0)));
        let projected = project(
            anchor.0 + Duration::days(1),
            projection_date,
            anchor.0,
            anchor.1 .0,
            anchor.1 .1,
            loads,
        )
        .pop()
        .expect("the projection window always holds at least the anchor day");
        let source = if latest.is_some() {
            FitnessStartSource::ProjectedRuns
        } else if wellness_available {
            FitnessStartSource::ProjectedRunsNoHistory
        } else {
            FitnessStartSource::ProjectedRunsUnavailable
        };
        return FitnessStartValues {
            date: projection_date,
            fitness: projected.fitness,
            fatigue: projected.fatigue,
            source,
        };
    }
    let Some(latest) = latest else {
        let source = if wellness_available {
            FitnessStartSource::NoHistory
        } else {
            FitnessStartSource::Unavailable
        };
        return FitnessStartValues {
            date: projection_date,
            fitness: 0.0,
            fatigue: 0.0,
            source,
        };
    };

    let days = (projection_date - latest.0).num_days().max(0);
    FitnessStartValues {
        date: projection_date,
        fitness: decay(latest.1 .0, days, CTL_DAYS),
        fatigue: decay(latest.1 .1, days, ATL_DAYS),
        source: FitnessStartSource::Decayed,
    }
}

/// Starts with an anchor pair, applies each day's total workout load, and returns every date through `end_date`.
pub fn project(
    start_date: NaiveDate,
    end_date: NaiveDate,
    anchor_date: NaiveDate,
    starting_fitness: f64,
    starting_fatigue: f64,
    daily_loads: &HashMap<NaiveDate, f64>,
) -> Vec<FitnessProjectionDay> {
    if end_date < anchor_date {
        return Vec::new();
    }
    let mut result = vec![FitnessProjectionDay {
        date: anchor_date,
        fitness: starting_fitness,
        fatigue: starting_fatigue,
        load: 0.0,
    }];
    let mut date = anchor_date;
    let mut fitness = starting_fitness;
    let mut fatigue = starting_fatigue;
    while date < end_date {
        date += Duration::days(1);
        let load = if date >= start_date {
            daily_loads
                .get(&date)
                .copied()
                .filter(|&l| l.is_finite() && l > 0.0)
                .unwrap_or(0.0)
        } else {
            0.0
        };
        fitness = update(fitness, load, CTL_DAYS);
        fatigue = update(fatigue, load, ATL_DAYS);
        result.push(FitnessProjectionDay {
            date,
            fitness,
            fatigue,
            load,
        });
    }
    result
}

/// The record's complete CTL/ATL pair, or None when either field is missing, not finite or negative.
fn values(record: &WellnessRecord) -> Option<(f64, f64)> {
    let fitness = record
        .values
        .get("ctl")
        .copied()
        .filter(|&v| v.is_finite() && v >= 0.0)?;
    let fatigue = record
        .values
        .get("atl")
        .copied()
        .filter(|&v| v.is_finite() && v >= 0.0)?;
    Some((fitness, fatigue))
}

fn update(value: f64, load: f64, days: f64) -> f64 {
    value + (load - value) * (1.0 - (-1.0 / days).exp())
}

fn decay(value: f64, days: i64, time_constant: f64) -> f64 {
    value * (-(days as f64) / time_constant).exp()
}

/// Where a projection's starting values came from.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FitnessStartSource {
    Projected,
    ProjectedRuns,
    ProjectedRunsNoHistory,
    ProjectedRunsUnavailable,
    Today,
    Decayed,
    NoHistory,
    Unavailable,
}

/// The starting date, values and their source.
#[derive(Debug, Clone, PartialEq)]
pub struct FitnessStartValues {
    pub date: NaiveDate,
    pub fitness: f64,
    pub fatigue: f64,
    pub source: FitnessStartSource,
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::constants::METERS_PER_MILE;
    use crate::workout_model::{DistanceUnit, PaceBand, RepeatBlock, StepIntensity};

    /// Mirrors `TrainingLoadTest.kt`.
    fn run(id: &str, actual_load: f64) -> RunActivity {
        RunActivity {
            id: id.to_string(),
            start_date_local: NaiveDate::from_ymd_opt(2026, 12, 1)
                .expect("a real date")
                .and_hms_opt(7, 0, 0)
                .expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(METERS_PER_MILE),
            moving_time_sec: Some(600),
            elapsed_time_sec: Some(600),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: Some(actual_load),
        }
    }

    #[test]
    fn pace_load_uses_time_or_distance_duration_and_squared_pace_intensity() {
        let threshold = 540.0;
        let time_step = LeafStep::new(
            Some("tempo"),
            Some(3600),
            None,
            None,
            Some(PaceBand::new(675.0, 675.0)),
            StepIntensity::Active,
        );
        let distance_step = LeafStep::new(
            Some("T"),
            None,
            Some(METERS_PER_MILE),
            Some(DistanceUnit::MI),
            Some(PaceBand::new(540.0, 540.0)),
            StepIntensity::Interval,
        );
        let estimate = estimate(
            &[StepNode::Leaf(time_step), StepNode::Leaf(distance_step)],
            threshold,
            1.0,
        );

        assert!((79.0 - estimate.raw_load).abs() < 0.001);
        assert!((79.0 - estimate.load).abs() < 0.001);
    }

    #[test]
    fn repeat_blocks_multiply_each_step_load_and_athlete_calibration_scales_it() {
        let threshold_step = LeafStep::new(
            Some("T"),
            Some(600),
            None,
            None,
            Some(PaceBand::new(600.0, 600.0)),
            StepIntensity::Interval,
        );
        let block = StepNode::Repeat(RepeatBlock {
            reps: 3,
            steps: vec![threshold_step.clone()],
        });
        let raw = estimate(std::slice::from_ref(&block), 600.0, 1.0).raw_load;
        let calibration = calibrate(&[run("a", 25.0), run("b", 30.0), run("c", 45.0)], 600.0);
        let calibrated = estimate(&[block], 600.0, calibration.scale);

        assert!((50.0 - raw).abs() < 0.001);
        assert!((1.8 - calibration.scale).abs() < 0.001);
        assert!((90.0 - calibrated.load).abs() < 0.001);
    }

    #[test]
    fn fewer_than_three_valid_runs_keep_the_unscaled_pace_load() {
        let calibration = calibrate(&[run("a", 25.0), run("b", 25.0)], 600.0);
        let workout = LeafStep::new(
            Some("T"),
            Some(600),
            None,
            None,
            Some(PaceBand::new(600.0, 600.0)),
            StepIntensity::Interval,
        );
        let estimate = estimate(&[StepNode::Leaf(workout)], 600.0, calibration.scale);

        assert_eq!(1.0, calibration.scale);
        assert!((estimate.raw_load - estimate.load).abs() < 0.001);
    }

    /// Mirrors `FitnessProjectionTest.kt`.
    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn record(date: NaiveDate, ctl: f64, atl: f64) -> WellnessRecord {
        WellnessRecord {
            date,
            values: HashMap::from([("ctl".to_string(), ctl), ("atl".to_string(), atl)]),
        }
    }

    #[test]
    fn starting_values_prefer_projected_day_before_future_start_and_todays_values_for_past_starts()
    {
        let today = d(2026, 12, 10);
        let projected_date = d(2026, 12, 14);
        let records = vec![
            record(today, 40.0, 45.0),
            record(projected_date, 44.0, 53.0),
        ];

        let future = starting_values(&records, today, d(2026, 12, 15), true, None);
        let past = starting_values(&records, today, d(2026, 12, 9), true, None);

        assert_eq!(projected_date, future.date);
        assert_eq!(44.0, future.fitness);
        assert_eq!(53.0, future.fatigue);
        assert_eq!(FitnessStartSource::Projected, future.source);
        assert_eq!(today, past.date);
        assert_eq!(40.0, past.fitness);
        assert_eq!(45.0, past.fatigue);
        assert_eq!(FitnessStartSource::Today, past.source);
    }

    #[test]
    fn missing_projection_decays_latest_complete_pair_with_distinct_ctl_and_atl_constants() {
        let today = d(2026, 12, 10);
        let latest = d(2026, 12, 12);
        let plan_start = d(2026, 12, 15);
        let projection_date = plan_start - Duration::days(1);
        let result = starting_values(
            &[record(today, 40.0, 50.0), record(latest, 42.0, 56.0)],
            today,
            plan_start,
            true,
            None,
        );

        assert_eq!(projection_date, result.date);
        assert!((42.0 * (-2.0_f64 / 42.0).exp() - result.fitness).abs() < 0.0001);
        assert!((56.0 * (-2.0_f64 / 7.0).exp() - result.fatigue).abs() < 0.0001);
        assert_eq!(FitnessStartSource::Decayed, result.source);
    }

    #[test]
    fn missing_start_day_wellness_carries_latest_values_with_estimated_loads_from_projected_runs() {
        let today = d(2026, 12, 10);
        let latest = d(2026, 12, 11);
        let start = d(2026, 12, 15);
        let target = start - Duration::days(1);
        let loads = HashMap::from([
            (d(2026, 12, 12), 30.0),
            (d(2026, 12, 13), 10.0),
            (d(2026, 12, 14), 40.0),
        ]);
        let expected = project(
            latest + Duration::days(1),
            target,
            latest,
            42.0,
            56.0,
            &loads,
        )
        .pop()
        .expect("the projection window always holds at least the anchor day");

        let result = starting_values(
            &[record(today, 40.0, 50.0), record(latest, 42.0, 56.0)],
            today,
            start,
            true,
            Some(&loads),
        );

        assert_eq!(target, result.date);
        assert!((expected.fitness - result.fitness).abs() < 0.0001);
        assert!((expected.fatigue - result.fatigue).abs() < 0.0001);
        assert_eq!(FitnessStartSource::ProjectedRuns, result.source);
    }

    #[test]
    fn projected_loads_start_from_zero_when_there_is_no_wellness_history() {
        let today = d(2026, 12, 10);
        let start = d(2026, 12, 15);
        let target = start - Duration::days(1);
        let loads = HashMap::from([(d(2026, 12, 12), 30.0), (d(2026, 12, 14), 40.0)]);
        let expected = project(today, target, today - Duration::days(1), 0.0, 0.0, &loads)
            .pop()
            .expect("the projection window always holds at least the anchor day");

        let result = starting_values(&[], today, start, true, Some(&loads));

        assert!((expected.fitness - result.fitness).abs() < 0.0001);
        assert!((expected.fatigue - result.fatigue).abs() < 0.0001);
        assert_eq!(FitnessStartSource::ProjectedRunsNoHistory, result.source);

        let unavailable = starting_values(&[], today, start, false, Some(&loads));
        assert_eq!(
            FitnessStartSource::ProjectedRunsUnavailable,
            unavailable.source
        );
        assert!((expected.fitness - unavailable.fitness).abs() < 0.0001);
        assert!((expected.fatigue - unavailable.fatigue).abs() < 0.0001);
    }

    #[test]
    fn no_wellness_history_defaults_both_starts_to_zero_and_identifies_that_source() {
        let today = d(2026, 12, 10);
        let result = starting_values(&[], today, d(2026, 12, 15), true, None);

        assert_eq!(0.0, result.fitness);
        assert_eq!(0.0, result.fatigue);
        assert_eq!(FitnessStartSource::NoHistory, result.source);
    }

    #[test]
    fn unavailable_wellness_also_defaults_to_zero_but_does_not_claim_that_history_is_empty() {
        let today = d(2026, 12, 10);
        let result = starting_values(&[], today, d(2026, 12, 15), false, None);

        assert_eq!(0.0, result.fitness);
        assert_eq!(0.0, result.fatigue);
        assert_eq!(FitnessStartSource::Unavailable, result.source);
    }

    #[test]
    fn projection_applies_each_days_load_with_exponential_ctl_and_atl_smoothing() {
        let start = d(2026, 12, 11);
        let anchor = d(2026, 12, 10);
        let result = project(
            start,
            d(2026, 12, 12),
            anchor,
            40.0,
            50.0,
            &HashMap::from([(start, 42.0), (start + Duration::days(1), 0.0)]),
        );

        assert_eq!(3, result.len());
        assert_eq!(0.0, result[0].load);
        assert_eq!(42.0, result[1].load);
        assert!(
            (40.0 + (42.0 - 40.0) * (1.0 - (-1.0_f64 / 42.0).exp()) - result[1].fitness).abs()
                < 0.0001
        );
        assert!(
            (50.0 + (42.0 - 50.0) * (1.0 - (-1.0_f64 / 7.0).exp()) - result[1].fatigue).abs()
                < 0.0001
        );
        assert!((result[2].fitness - result[2].fatigue - result[2].form()).abs() < 0.0001);
        assert_eq!(0.0, result[2].load);
    }

    #[test]
    fn loads_scheduled_before_the_selected_plan_start_are_not_applied() {
        let anchor = d(2026, 12, 10);
        let start = d(2026, 12, 12);
        let result = project(
            start,
            d(2026, 12, 12),
            anchor,
            40.0,
            50.0,
            &HashMap::from([(d(2026, 12, 11), 100.0), (start, 42.0)]),
        );

        assert_eq!(0.0, result[1].load);
        assert_eq!(42.0, result[2].load);
    }
}
