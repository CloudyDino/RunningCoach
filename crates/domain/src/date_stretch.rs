//! The days `first` through `last` inclusive — DateStretch.kt.

use chrono::{Duration, NaiveDate};

/// An away stretch, a layoff, or what a return window follows.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DateStretch {
    pub first: NaiveDate,
    pub last: NaiveDate,
}

/// Where the Kotlin `require` throws `IllegalArgumentException`.
#[derive(Debug, Clone, PartialEq)]
pub struct DateStretchError(pub String);

impl std::fmt::Display for DateStretchError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for DateStretchError {}

impl DateStretch {
    pub fn new(first: NaiveDate, last: NaiveDate) -> DateStretch {
        DateStretch { first, last }
    }

    pub fn days(&self) -> i32 {
        days_between(self.first, self.last) + 1
    }

    /// Every date of the stretch, `first` to `last`.
    pub fn dates(&self) -> Result<Vec<NaiveDate>, DateStretchError> {
        let end = self.last + Duration::days(1);
        if self.first > end {
            return Err(DateStretchError(
                "Start date must not be after the exclusive end date".to_string(),
            ));
        }
        let mut out = Vec::new();
        let mut current = self.first;
        while current < end {
            out.push(current);
            current += Duration::days(1);
        }
        Ok(out)
    }
}

/// The days `first` through `last` inclusive, narrowed to `i32` like the Kotlin `daysBetween`.
pub fn days_between(first: NaiveDate, last: NaiveDate) -> i32 {
    days_between_long(first, last) as i32
}

/// The exact day difference; kotlinx-datetime saturates large differences, the desktop narrowed to Int.
pub fn days_between_long(first: NaiveDate, last: NaiveDate) -> i64 {
    last.signed_duration_since(first).num_days()
}

/// `dates` grouped into maximal stretches of consecutive days, earliest first.
pub fn stretches_of(dates: &[NaiveDate]) -> Vec<DateStretch> {
    let mut distinct: Vec<NaiveDate> = dates.to_vec();
    distinct.sort();
    distinct.dedup();
    let mut stretches: Vec<DateStretch> = Vec::new();
    for date in distinct {
        if let Some(last) = stretches.last_mut() {
            if last.last + Duration::days(1) == date {
                last.last = date;
                continue;
            }
        }
        stretches.push(DateStretch::new(date, date));
    }
    stretches
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn days_between_matches_kotlin() {
        assert_eq!(days_between(d(2026, 11, 23), d(2026, 11, 23)), 0);
        assert_eq!(days_between(d(2026, 11, 23), d(2026, 11, 30)), 7);
        assert_eq!(days_between(d(2026, 11, 30), d(2026, 11, 23)), -7);
    }

    #[test]
    fn stretch_days_is_inclusive() {
        let s = DateStretch::new(d(2026, 11, 23), d(2026, 11, 25));
        assert_eq!(s.days(), 3);
        let single = DateStretch::new(d(2026, 11, 23), d(2026, 11, 23));
        assert_eq!(single.days(), 1);
    }

    #[test]
    fn dates_lists_every_day() {
        let s = DateStretch::new(d(2026, 11, 23), d(2026, 11, 25));
        let dates = s.dates().unwrap();
        assert_eq!(
            dates,
            vec![d(2026, 11, 23), d(2026, 11, 24), d(2026, 11, 25)]
        );
        // first == last + 1 gives the empty list, not an error.
        let empty = DateStretch::new(d(2026, 11, 24), d(2026, 11, 23));
        assert!(empty.dates().unwrap().is_empty());
        // first > last + 1 is the error case.
        let bad = DateStretch::new(d(2026, 11, 25), d(2026, 11, 23));
        assert!(bad.dates().is_err());
    }

    #[test]
    fn stretches_of_groups_consecutive_days() {
        let dates = vec![
            d(2026, 11, 23),
            d(2026, 11, 24),
            d(2026, 11, 26),
            d(2026, 11, 23), // duplicate
            d(2026, 11, 30),
        ];
        let stretches = stretches_of(&dates);
        assert_eq!(
            stretches,
            vec![
                DateStretch::new(d(2026, 11, 23), d(2026, 11, 24)),
                DateStretch::new(d(2026, 11, 26), d(2026, 11, 26)),
                DateStretch::new(d(2026, 11, 30), d(2026, 11, 30)),
            ]
        );
        assert!(stretches_of(&[]).is_empty());
    }
}
