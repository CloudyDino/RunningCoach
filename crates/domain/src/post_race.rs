//! Recovery after a race — PostRace.kt.
//!
//! Counted in recovery days from day 1, the day after race day (SPEC AC 122–125): 7 days after a mile, 5K or 10K
//! (Pfitzinger, Faster Road Racing ch. 9–10), 14 after a 15K (ch. 11), 35 after a half marathon, the first 5
//! without running (Hansons Half-Marathon Method ch. 11), and 35 after a marathon, the first 2 without running
//! (Advanced Marathoning ch. 9–12). The half marathon's last 16 days run at 100% of V_race (Hansons Half-Marathon
//! Method ch. 11's build back), and Daniels' strides in the last week (Pfitzinger, Faster Road Racing ch. 9). App
//! defaults (no book source): the 50% then 75% shares of V_race, mapping Daniels' planned-break return (Daniels'
//! Running Formula ch. 9, the graded return shares) onto the recovery; the marathon's 3, 3, 4, 4 and 5 runs a week
//! interpolating Advanced Marathoning's 3 to 5; and no long run.

use chrono::{Duration, NaiveDate};

use crate::distance_band::DistanceBand;

// Hansons Half-Marathon Method ch. 11: back to the full pre-race week.
const FULL_SHARE: f64 = 1.00;

// ReturnShares (internal object in Kotlin): the graded-return shares mapped onto the recovery.
const HALF: f64 = 0.50;
const THREE_QUARTERS: f64 = 0.75;

/// How a race distance recovers: `rest_days` without running, then each band's share through its last day.
struct Recovery {
    rest_days: i32,
    /// (last recovery day of the band, share of V_race), in order.
    shares: Vec<(i32, f64)>,
    runs_by_week: Option<Vec<i32>>,
}

impl Recovery {
    fn days(&self) -> i32 {
        self.shares.last().expect("non-empty").0
    }
}

fn recovery(distance_m: f64) -> Recovery {
    match DistanceBand::of(distance_m) {
        DistanceBand::UpTo5K | DistanceBand::TenK => Recovery {
            rest_days: 0,
            shares: vec![(4, HALF), (7, THREE_QUARTERS)],
            runs_by_week: None,
        },
        DistanceBand::FifteenK => Recovery {
            rest_days: 0,
            shares: vec![(7, HALF), (14, THREE_QUARTERS)],
            runs_by_week: None,
        },
        DistanceBand::HalfMarathon => Recovery {
            rest_days: 5,
            shares: vec![(12, HALF), (19, THREE_QUARTERS), (35, FULL_SHARE)],
            runs_by_week: None,
        },
        DistanceBand::Marathon => Recovery {
            rest_days: 2,
            shares: vec![(18, HALF), (35, THREE_QUARTERS)],
            runs_by_week: Some(vec![3, 3, 4, 4, 5]),
        },
    }
}

/// The recovery's length in days (SPEC AC 122).
pub fn recovery_days(distance_m: f64) -> i32 {
    recovery(distance_m).days()
}

/// Recovery day `day`'s share of V_race (SPEC AC 124); None on a rest day or past the recovery's end.
pub fn share(distance_m: f64, day: i32) -> Option<f64> {
    let recovery = recovery(distance_m);
    if day <= recovery.rest_days {
        return None;
    }
    recovery
        .shares
        .iter()
        .find(|(last, _)| day <= *last)
        .map(|(_, share)| *share)
}

/// The most runs recovery week `recovery_week` (days 7r − 6 to 7r) may hold (SPEC AC 125); None for no limit.
pub fn max_runs(distance_m: f64, recovery_week: i32) -> Option<i32> {
    recovery(distance_m)
        .runs_by_week
        .and_then(|weeks| weeks.get((recovery_week - 1) as usize).copied())
}

/// The last recovery day after a race on `race_date` (SPEC AC 122).
pub fn last_recovery_day(race_date: NaiveDate, distance_m: f64) -> NaiveDate {
    race_date + Duration::days(recovery_days(distance_m) as i64)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn recovery_days_match_kotlin() {
        assert_eq!(recovery_days(1609.344), 7); // mile
        assert_eq!(recovery_days(5000.0), 7);
        assert_eq!(recovery_days(10000.0), 7);
        assert_eq!(recovery_days(15000.0), 14);
        assert_eq!(recovery_days(21097.5), 35);
        assert_eq!(recovery_days(42195.0), 35);
    }

    #[test]
    fn share_matches_kotlin() {
        // Short: days 1-4 at 50%, days 5-7 at 75%, none past 7 or on rest days (none here).
        assert_eq!(share(5000.0, 1), Some(0.5));
        assert_eq!(share(5000.0, 4), Some(0.5));
        assert_eq!(share(5000.0, 5), Some(0.75));
        assert_eq!(share(5000.0, 7), Some(0.75));
        assert_eq!(share(5000.0, 8), None);
        // Half: first 5 days rest, then 50% to day 12, 75% to 19, 100% to 35.
        assert_eq!(share(21097.5, 5), None);
        assert_eq!(share(21097.5, 6), Some(0.5));
        assert_eq!(share(21097.5, 12), Some(0.5));
        assert_eq!(share(21097.5, 13), Some(0.75));
        assert_eq!(share(21097.5, 19), Some(0.75));
        assert_eq!(share(21097.5, 20), Some(1.0));
        assert_eq!(share(21097.5, 35), Some(1.0));
        assert_eq!(share(21097.5, 36), None);
        // Marathon: first 2 days rest, then 50% to 18, 75% to 35.
        assert_eq!(share(42195.0, 2), None);
        assert_eq!(share(42195.0, 3), Some(0.5));
        assert_eq!(share(42195.0, 18), Some(0.5));
        assert_eq!(share(42195.0, 19), Some(0.75));
        assert_eq!(share(42195.0, 35), Some(0.75));
        assert_eq!(share(42195.0, 36), None);
    }

    #[test]
    fn max_runs_only_marathon() {
        assert_eq!(max_runs(42195.0, 1), Some(3));
        assert_eq!(max_runs(42195.0, 2), Some(3));
        assert_eq!(max_runs(42195.0, 3), Some(4));
        assert_eq!(max_runs(42195.0, 4), Some(4));
        assert_eq!(max_runs(42195.0, 5), Some(5));
        assert_eq!(max_runs(42195.0, 6), None);
        assert_eq!(max_runs(5000.0, 1), None);
    }

    #[test]
    fn last_recovery_day_adds_the_days() {
        let race = d(2027, 2, 20);
        assert_eq!(last_recovery_day(race, 5000.0), d(2027, 2, 27));
        assert_eq!(last_recovery_day(race, 21097.5), d(2027, 3, 27));
        assert_eq!(last_recovery_day(race, 42195.0), d(2027, 3, 27));
    }
}
