//! Plan-week calendar maths — CalendarMath.kt (kotlinx-datetime `LocalDate` → chrono `NaiveDate`).
//!
//! chrono's `NaiveDate` is proleptic Gregorian like kotlinx-datetime's, so day counts, weekday ordinals
//! (Mon=0..Sun=6) and arithmetic agree. Kotlin's `Long / Int` truncates toward zero; `plan_weeks_between`
//! keeps that truncating division (it is *not* floor division), while `week_index_from` floors.

use chrono::{Datelike, Duration, NaiveDate};

use crate::constants::DAYS_PER_WEEK;

/// Inclusive permitted plan duration, counting the initial partial week.
pub const PLAN_WEEKS_MIN: i32 = 6;
pub const PLAN_WEEKS_MAX: i32 = 30;

pub fn plan_weeks_allowed(weeks: i32) -> bool {
    (PLAN_WEEKS_MIN..=PLAN_WEEKS_MAX).contains(&weeks)
}

pub const DEFAULT_BASE_WEEKS: i32 = 10;
pub const MAINTENANCE_BLOCKS: i32 = 4;
pub const MAINTENANCE_BLOCK_WEEKS: i32 = 4;
pub const MAINTENANCE_WEEKS: i32 = MAINTENANCE_BLOCKS * MAINTENANCE_BLOCK_WEEKS;

/// The Monday on or before `date`.
pub fn monday_on_or_before(date: NaiveDate) -> NaiveDate {
    date - Duration::days(date.weekday().num_days_from_monday() as i64)
}

/// `date`'s week index counted from the Monday `folder_start`, negative before it.
pub fn week_index_from(folder_start: NaiveDate, date: NaiveDate) -> i32 {
    let days = crate::date_stretch::days_between_long(folder_start, date);
    days.div_euclid(DAYS_PER_WEEK) as i32
}

/// 1 when `requested_start` falls after `folder_start` in its first week, so week 0 is a partial lead-in; otherwise 0.
pub fn lead_in_weeks(folder_start: NaiveDate, requested_start: Option<NaiveDate>) -> i32 {
    match requested_start {
        Some(requested) => {
            let days = crate::date_stretch::days_between_long(folder_start, requested);
            if (1..DAYS_PER_WEEK).contains(&days) {
                1
            } else {
                0
            }
        }
        None => 0,
    }
}

/// The first Monday strictly after `today`.
pub fn default_plan_start(today: NaiveDate) -> NaiveDate {
    monday_on_or_before(today) + Duration::days(DAYS_PER_WEEK)
}

/// Weeks from the Monday on or before `start` through `race_date`'s week, inclusive.
pub fn plan_weeks_between(start: NaiveDate, race_date: NaiveDate) -> i64 {
    // Kotlin's Long / Long truncates toward zero; keep that, do not floor.
    crate::date_stretch::days_between_long(
        monday_on_or_before(start),
        monday_on_or_before(race_date),
    ) / DAYS_PER_WEEK
        + 1
}

/// The inclusive week count, bounded to `i32`'s range.
pub fn plan_weeks(start: NaiveDate, race_date: NaiveDate) -> i32 {
    plan_weeks_between(start, race_date).clamp(i32::MIN as i64, i32::MAX as i64) as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn monday_on_or_before_matches_kotlin() {
        // 2026-11-25 is a Wednesday.
        assert_eq!(monday_on_or_before(d(2026, 11, 25)), d(2026, 11, 23));
        // A Monday stays itself.
        assert_eq!(monday_on_or_before(d(2026, 11, 23)), d(2026, 11, 23));
        // A Sunday rolls back six days.
        assert_eq!(monday_on_or_before(d(2026, 11, 29)), d(2026, 11, 23));
    }

    #[test]
    fn week_index_from_floors() {
        let start = d(2026, 11, 23);
        assert_eq!(week_index_from(start, d(2026, 11, 23)), 0);
        assert_eq!(week_index_from(start, d(2026, 11, 29)), 0);
        assert_eq!(week_index_from(start, d(2026, 11, 30)), 1);
        assert_eq!(week_index_from(start, d(2026, 11, 16)), -1);
        assert_eq!(week_index_from(start, d(2026, 11, 17)), -1);
    }

    #[test]
    fn lead_in_weeks_matches_kotlin() {
        let start = d(2026, 11, 23);
        assert_eq!(lead_in_weeks(start, None), 0);
        assert_eq!(lead_in_weeks(start, Some(d(2026, 11, 23))), 0);
        assert_eq!(lead_in_weeks(start, Some(d(2026, 11, 24))), 1);
        assert_eq!(lead_in_weeks(start, Some(d(2026, 11, 29))), 1);
        assert_eq!(lead_in_weeks(start, Some(d(2026, 11, 30))), 0);
    }

    #[test]
    fn default_plan_start_is_next_monday() {
        assert_eq!(default_plan_start(d(2026, 11, 23)), d(2026, 11, 30));
        assert_eq!(default_plan_start(d(2026, 11, 25)), d(2026, 11, 30));
        assert_eq!(default_plan_start(d(2026, 11, 29)), d(2026, 11, 30));
    }

    #[test]
    fn plan_weeks_between_counts_inclusive_weeks() {
        // Monday to the Monday six weeks later: 7 weeks inclusive.
        assert_eq!(plan_weeks_between(d(2026, 11, 23), d(2027, 1, 4)), 7);
        assert_eq!(plan_weeks_between(d(2026, 11, 25), d(2027, 1, 4)), 7);
        // Same week: 1.
        assert_eq!(plan_weeks_between(d(2026, 11, 23), d(2026, 11, 29)), 1);
    }

    #[test]
    fn plan_weeks_allowed_bounds() {
        assert!(plan_weeks_allowed(6));
        assert!(plan_weeks_allowed(30));
        assert!(!plan_weeks_allowed(5));
        assert!(!plan_weeks_allowed(31));
    }
}
