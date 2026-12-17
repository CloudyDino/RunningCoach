//! Rebase a plan's weekly levels onto a new first week, preserving lead-in baselines —
//! RebaseLevels.kt.

use chrono::NaiveDate;

use crate::constants::DAYS_PER_WEEK;
use crate::date_stretch;
use crate::week_levels::WeekLevels;

/// Rebase a plan's weekly levels onto a new first week, preserving lead-in baselines.
pub fn rebase_levels(
    replaced: &WeekLevels,
    replaced_week1: NaiveDate,
    revised_week1: NaiveDate,
    revised_weeks: i32,
    lead_in: bool,
) -> WeekLevels {
    let offset =
        (date_stretch::days_between_long(replaced_week1, revised_week1) / DAYS_PER_WEEK) as i32;
    let last = replaced
        .weeks
        .last()
        .copied()
        .unwrap_or(replaced.before_week1);
    let level = |week: i32| -> f64 {
        if week < 0 {
            replaced.before_week1
        } else {
            *replaced.weeks.get(week as usize).unwrap_or(&last)
        }
    };
    WeekLevels {
        before_week1: level(offset - 1),
        weeks: (0..revised_weeks).map(|i| level(offset + i)).collect(),
        lead_in: if lead_in {
            Some(level(offset - 1))
        } else {
            None
        },
        before_lead_in: if lead_in {
            Some(level(offset - 2))
        } else {
            None
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `RebaseLevelsTest.kt`.
    #[test]
    fn levels_preserve_earlier_and_later_boundaries_including_lead_in() {
        let levels = WeekLevels::new(10.0, vec![20.0, 30.0]);
        let first = d(2027, 3, 8);
        assert_eq!(
            WeekLevels {
                before_week1: 20.0,
                weeks: vec![30.0, 30.0, 30.0],
                lead_in: Some(20.0),
                before_lead_in: Some(10.0),
            },
            rebase_levels(&levels, first, d(2027, 3, 15), 3, true)
        );
        assert_eq!(
            WeekLevels::new(10.0, vec![10.0, 20.0, 30.0]),
            rebase_levels(&levels, first, d(2027, 3, 1), 3, false)
        );
    }

    #[test]
    fn empty_prior_levels_use_the_prior_baseline() {
        let first = d(2027, 3, 8);
        assert_eq!(
            WeekLevels::new(10.0, vec![10.0, 10.0]),
            rebase_levels(&WeekLevels::new(10.0, vec![]), first, first, 2, false)
        );
    }
}
