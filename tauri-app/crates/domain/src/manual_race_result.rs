//! A race result the user entered by hand — ManualRaceResult.kt.

use chrono::NaiveDate;

/// A race result the user entered by hand.
#[derive(Debug, Clone, PartialEq)]
pub struct ManualRaceResult {
    pub date: NaiveDate,
    pub distance_m: f64,
    pub time_sec: f64,
}
