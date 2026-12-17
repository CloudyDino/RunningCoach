//! The goal time a race plan prefills — GoalPrediction.kt.

use crate::vdot;

const WEEKS_PER_VDOT: i32 = 8;
const MAX_GAIN: i32 = 2;
const PERCENT: i64 = 100;

/// A predicted race `time_sec` in whole seconds, the `vdot` it was read at and the `gain` added to the anchor's.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Prediction {
    pub time_sec: i32,
    pub vdot: f64,
    pub gain: i32,
}

/// The VDOT gain over `full_weeks` full weeks, race week included and the lead-in left out; 0 without a race date.
fn gain(full_weeks: Option<i32>) -> i32 {
    full_weeks
        .map(|weeks| MAX_GAIN.min(weeks / WEEKS_PER_VDOT))
        .unwrap_or(0)
}

/// The race time over `distance_m` at `anchor_vdot` plus `gain`, rounded up; None when the VDOT tables cannot pace it.
pub fn predict(anchor_vdot: f64, distance_m: f64, full_weeks: Option<i32>) -> Option<Prediction> {
    let gain = gain(full_weeks);
    let vdot = anchor_vdot + gain as f64;
    let time_sec = vdot::plausible_race_time_sec_or_null(vdot, distance_m)?;
    Some(Prediction {
        time_sec: time_sec.ceil() as i32,
        vdot,
        gain,
    })
}

/// `predicted_sec` slowed 1% per week of `weeks_away`, as time away moves a goal (SPEC AC 217), rounded up.
pub fn with_away(predicted_sec: i32, weeks_away: i32) -> i32 {
    let total = predicted_sec as i64 * (PERCENT + weeks_away as i64);
    let quotient = total / PERCENT;
    (quotient + if total % PERCENT > 0 { 1 } else { 0 }) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gain_caps_at_two() {
        // 1 VDOT per 8 full weeks, capped at +2.
        assert_eq!(predict(30.0, 10000.0, Some(0)).unwrap().gain, 0);
        assert_eq!(predict(30.0, 10000.0, Some(7)).unwrap().gain, 0);
        assert_eq!(predict(30.0, 10000.0, Some(8)).unwrap().gain, 1);
        assert_eq!(predict(30.0, 10000.0, Some(16)).unwrap().gain, 2);
        assert_eq!(predict(30.0, 10000.0, Some(100)).unwrap().gain, 2);
        assert_eq!(predict(30.0, 10000.0, None).unwrap().gain, 0);
    }

    #[test]
    fn predict_rounds_up_and_adds_gain() {
        let p = predict(33.0, 10000.0, Some(8)).unwrap();
        assert_eq!(p.vdot, 34.0);
        let base = vdot::plausible_race_time_sec_or_null(33.0, 10000.0).unwrap();
        let predicted = vdot::plausible_race_time_sec_or_null(34.0, 10000.0).unwrap();
        assert_eq!(p.time_sec, predicted.ceil() as i32);
        assert!(p.time_sec < base.ceil() as i32); // fitter -> faster
                                                  // An implausible anchor VDOT gives None.
        assert!(predict(5.0, 10000.0, Some(8)).is_none());
    }

    #[test]
    fn with_away_slows_one_percent_per_week_rounded_up() {
        assert_eq!(with_away(1000, 0), 1000);
        assert_eq!(with_away(1000, 1), 1010);
        // 1001*101 = 101101; /100 = 1011 remainder 1 -> 1012.
        assert_eq!(with_away(1001, 1), 1012);
        assert_eq!(with_away(1527, 4), 1589); // 1527*104 = 158808; /100 = 1588 r 8 -> 1589
    }
}
