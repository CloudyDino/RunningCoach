//! The earliest later race — LaterRaceDate.kt.

use chrono::{Datelike, Duration, NaiveDate};

use crate::constants::DAYS_PER_WEEK;
use crate::date_stretch::days_between_long;
use crate::graded_return::ReturnWindow;

/// The earliest race on the same weekday whose peak begins after an overlapping return window.
pub fn later_race_date(
    race_date: NaiveDate,
    peak_monday: NaiveDate,
    windows: &[ReturnWindow],
) -> Option<NaiveDate> {
    let race_monday = crate::calendar_math::monday_on_or_before(race_date);
    let last_day = windows
        .iter()
        .filter(|w| w.last() >= peak_monday && w.first() < race_monday + Duration::weeks(1))
        .map(|w| w.last())
        .max()?;
    let weeks_from_peak = days_between_long(peak_monday, race_monday) / DAYS_PER_WEEK;
    let mut weeks = 1 + weeks_from_peak;
    let mut monday = crate::calendar_math::monday_on_or_before(last_day);
    while weeks != 0 {
        let step = weeks.clamp(i32::MIN as i64, i32::MAX as i64) as i32;
        monday += Duration::weeks(step as i64);
        weeks -= step as i64;
    }
    Some(monday + Duration::days(race_date.weekday().num_days_from_monday() as i64))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::date_stretch::DateStretch;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    fn window(first: NaiveDate, last: NaiveDate) -> ReturnWindow {
        ReturnWindow {
            stretch: DateStretch::new(first, last),
        }
    }

    #[test]
    fn uses_latest_overlapping_return_and_preserves_the_race_weekday() {
        let windows = [
            window(d(2027, 3, 10), d(2027, 3, 16)),
            window(d(2027, 3, 24), d(2027, 3, 30)),
        ];
        assert_eq!(
            later_race_date(d(2027, 4, 11), d(2027, 3, 22), &windows),
            Some(d(2027, 5, 2))
        );
    }

    #[test]
    fn ignores_returns_outside_peak_through_race_week() {
        let windows = [
            window(d(2027, 3, 1), d(2027, 3, 3)),
            window(d(2027, 4, 12), d(2027, 4, 14)),
        ];
        assert_eq!(
            later_race_date(d(2027, 4, 11), d(2027, 3, 22), &windows),
            None
        );
    }
}
