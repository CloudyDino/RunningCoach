//! The plan's goal from before the layoff that moved it — GoalBeforeLayoff.kt.

use chrono::NaiveDate;

/// The plan's goal, `goal_sec`, from before the layoff of `layoff_start` through `layoff_last` moved
/// it. Rule 0 moves the goal from this one for any layoff overlapping those days, so neither accepting
/// its card again nor a layoff whose first or last day shifts (a run arriving late, a span added) ever
/// moves the goal twice for the same days.
#[derive(Debug, Clone, PartialEq)]
pub struct GoalBeforeLayoff {
    pub layoff_start: NaiveDate,
    pub goal_sec: i32,
    /// Defaults to `layoff_start`.
    pub layoff_last: NaiveDate,
}

impl GoalBeforeLayoff {
    /// A new saved goal; `layoff_last` defaults to `layoff_start`.
    pub fn new(layoff_start: NaiveDate, goal_sec: i32) -> GoalBeforeLayoff {
        GoalBeforeLayoff {
            layoff_start,
            goal_sec,
            layoff_last: layoff_start,
        }
    }

    /// Whether the layoff this goal was moved for shares a day with `first` through `last`.
    pub fn overlaps(&self, first: NaiveDate, last: NaiveDate) -> bool {
        self.layoff_start <= last && self.layoff_last >= first
    }
}

/// What accepting a rule 0 goal card stores in the plan's record: the goal `goal_sec`, moved from
/// `from`.
#[derive(Debug, Clone, PartialEq)]
pub struct GoalUpdate {
    pub goal_sec: i32,
    pub from: GoalBeforeLayoff,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `GoalBeforeLayoffTest.kt`.
    #[test]
    fn overlap_includes_shared_boundary_days_but_not_adjacent_days() {
        let saved = GoalBeforeLayoff {
            layoff_last: d(2027, 1, 2),
            ..GoalBeforeLayoff::new(d(2026, 12, 30), 3000)
        };
        assert!(saved.overlaps(d(2026, 12, 29), d(2026, 12, 30)));
        assert!(saved.overlaps(d(2027, 1, 2), d(2027, 1, 5)));
        assert!(!saved.overlaps(d(2026, 12, 1), d(2026, 12, 29)));
        assert!(!saved.overlaps(d(2027, 1, 3), d(2027, 1, 5)));
    }
}
