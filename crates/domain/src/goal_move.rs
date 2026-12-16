//! How time away moves a race goal — GoalMove.kt, with `GoalBeforeLayoff` and `GoalUpdate` (GoalBeforeLayoff.kt).
//!
//! Daniels' Running Formula ch. 9: 1% per full week missed, from the goal before the time away; past four weeks,
//! choose a new race instead (SPEC D6). Tested alongside `graded_return` in the Kotlin `GradedReturnTest`.

use chrono::NaiveDate;

use crate::constants::DAYS_PER_WEEK;
use crate::date_stretch::DateStretch;
use crate::graded_return::LAYOFF_MIN_DAYS;
use crate::time_format::format_duration;

/// A goal line for time away: `text` as cards show it, and `moved_sec` the moved goal, None unless the goal moves.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GoalLine {
    pub text: String,
    pub moved_sec: Option<i32>,
}

/// The plan's goal, `goal_sec`, from before the layoff of `layoff_start` through `layoff_last` moved it. Rule 0 moves
/// the goal from this one for any layoff overlapping those days, so neither accepting its card again nor a layoff
/// whose first or last day shifts ever moves the goal twice for the same days.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GoalBeforeLayoff {
    pub layoff_start: NaiveDate,
    pub goal_sec: i32,
    pub layoff_last: NaiveDate,
}

impl GoalBeforeLayoff {
    /// Kotlin's constructor default `layoffLast = layoffStart`; pass `None` for it.
    pub fn new(layoff_start: NaiveDate, goal_sec: i32, layoff_last: Option<NaiveDate>) -> GoalBeforeLayoff {
        GoalBeforeLayoff {
            layoff_start,
            goal_sec,
            layoff_last: layoff_last.unwrap_or(layoff_start),
        }
    }

    /// Whether the layoff this goal was moved for shares a day with `first` through `last`.
    pub fn overlaps(&self, first: NaiveDate, last: NaiveDate) -> bool {
        self.layoff_start <= last && self.layoff_last >= first
    }
}

/// What accepting a rule 0 goal card stores in the plan's record: the goal `goal_sec`, moved from `from`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct GoalUpdate {
    pub goal_sec: i32,
    pub from: GoalBeforeLayoff,
}

/// A stretch longer than this calls for a new race rather than a moved goal.
pub const NEW_RACE_AFTER_DAYS: i32 = 28;

const PERCENT: i64 = 100;

/// Full weeks of a `stretch_days`-long stretch (Kotlin `weeksAway`, Int division).
pub fn weeks_away(stretch_days: i32) -> i32 {
    stretch_days / DAYS_PER_WEEK as i32
}

/// `before_sec` slowed 1% per week of `weeks`, rounded up to the slower whole second.
pub fn moved_sec(before_sec: i32, weeks: i32) -> i32 {
    // In i64, so no stored goal, however large, overflows the multiplication.
    let total = before_sec as i64 * (PERCENT + weeks as i64);
    let quotient = total / PERCENT;
    (quotient + if total % PERCENT > 0 { 1 } else { 0 }) as i32
}

/// The line for `goal_sec`, moved from `before_sec` by the full weeks of each stretch of `stretch_days` that is a
/// layoff (6–28 days); any stretch past `NEW_RACE_AFTER_DAYS` asks for a new race instead.
pub fn line(goal_sec: i32, before_sec: i32, stretch_days: &[i32]) -> GoalLine {
    let goal = format!("Goal {}", format_duration(goal_sec as i64));
    if stretch_days.iter().any(|&d| d > NEW_RACE_AFTER_DAYS) {
        return GoalLine {
            text: format!("{goal}: choose a new race"),
            moved_sec: None,
        };
    }
    let weeks: i32 = stretch_days
        .iter()
        .filter(|&&d| d >= LAYOFF_MIN_DAYS)
        .map(|&d| weeks_away(d))
        .sum();
    let moved = moved_sec(before_sec, weeks);
    if moved == goal_sec {
        GoalLine {
            text: format!("{goal} stays"),
            moved_sec: None,
        }
    } else {
        GoalLine {
            text: format!("{goal} → {}", format_duration(moved as i64)),
            moved_sec: Some(moved),
        }
    }
}

/// The line for `goal_sec` after the stretch `stretch` (SPEC AC 214, 84), and the update it stores when it moves the
/// goal: moved from the goal before the layoff `stored` names when that layoff shares a day with `stretch`, so the
/// same days never move the goal twice however the stretch's first or last day has shifted, else from `goal_sec`.
pub fn for_stretch(
    goal_sec: i32,
    stored: Option<GoalBeforeLayoff>,
    stretch: DateStretch,
) -> (GoalLine, Option<GoalUpdate>) {
    for_stretches(goal_sec, stored, &[stretch])
}

/// `for_stretch` over every one of `stretches` at once, as a realigned plan returns from them all (SPEC AC 148):
/// moved from the goal before the layoff `stored` names when it shares a day with any of them, and stored as moved
/// for the days from the first to the last of them. When `stored` names more days than these, all of theirs among
/// them, the goal was moved for them already, with others, and stays.
pub fn for_stretches(
    goal_sec: i32,
    stored: Option<GoalBeforeLayoff>,
    stretches: &[DateStretch],
) -> (GoalLine, Option<GoalUpdate>) {
    let first = stretches.iter().map(|s| s.first).min().expect("non-empty stretches");
    let last = stretches.iter().map(|s| s.last).max().expect("non-empty stretches");
    // A goal moved at once for these days and more, as a realigned plan moves it for its layoff and the stretches it
    // adds, already allows for them: moving it again for these alone would undo the others' share (SPEC AC 148).
    if let Some(s) = stored {
        if s.layoff_start <= first && s.layoff_last >= last && (s.layoff_start < first || s.layoff_last > last) {
            return (line(goal_sec, goal_sec, &[]), None);
        }
    }
    let before = stored
        .filter(|s| stretches.iter().any(|st| s.overlaps(st.first, st.last)))
        .map(|s| s.goal_sec)
        .unwrap_or(goal_sec);
    let days: Vec<i32> = stretches.iter().map(|s| s.days()).collect();
    let line = line(goal_sec, before, &days);
    let update = line.moved_sec.map(|moved| GoalUpdate {
        goal_sec: moved,
        from: GoalBeforeLayoff {
            layoff_start: first,
            goal_sec: before,
            layoff_last: last,
        },
    });
    (line, update)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn weeks_away_is_full_weeks() {
        assert_eq!(weeks_away(20), 2);
        assert_eq!(weeks_away(6), 0);
        assert_eq!(weeks_away(14), 2);
    }

    #[test]
    fn moved_sec_slows_one_percent_per_week_rounded_up() {
        // 52:30 (3150) x 1.01 = 3181.5, half-up to 3182.
        assert_eq!(moved_sec(3150, 1), 3182);
        // No weeks: unchanged.
        assert_eq!(moved_sec(3000, 0), 3000);
    }

    #[test]
    fn line_moves_goal_per_week_of_layoff() {
        // 14-day stretch = 2 full weeks: 50:00 -> 51:00.
        assert_eq!(
            line(3000, 3000, &[14]),
            GoalLine {
                text: "Goal 50:00 → 51:00".to_string(),
                moved_sec: Some(3060)
            }
        );
        // 6-day stretch = 0 full weeks: stays.
        assert_eq!(
            line(3000, 3000, &[6]),
            GoalLine {
                text: "Goal 50:00 stays".to_string(),
                moved_sec: None
            }
        );
        // Past 28 days: choose a new race.
        assert_eq!(
            line(3000, 3000, &[35]),
            GoalLine {
                text: "Goal 50:00: choose a new race".to_string(),
                moved_sec: None
            }
        );
    }

    #[test]
    fn line_sums_weeks_over_stretches_and_honors_a_moved_goal() {
        // Weeks add up; a 5-day stretch adds none, and a goal already moved from 50:00 stays.
        assert_eq!(
            line(3000, 3000, &[14, 7, 5]),
            GoalLine {
                text: "Goal 50:00 → 51:30".to_string(),
                moved_sec: Some(3090)
            }
        );
        assert_eq!(
            line(3060, 3000, &[14]),
            GoalLine {
                text: "Goal 51:00 stays".to_string(),
                moved_sec: None
            }
        );
    }

    #[test]
    fn goal_before_layoff_defaults_and_overlaps() {
        let gbl = GoalBeforeLayoff::new(d(2026, 11, 1), 3000, None);
        assert_eq!(gbl.layoff_last, d(2026, 11, 1));
        assert!(gbl.overlaps(d(2026, 11, 1), d(2026, 11, 2)));
        assert!(!gbl.overlaps(d(2026, 11, 2), d(2026, 11, 3)));
    }

    #[test]
    fn for_stretch_moves_and_stores() {
        let stretch = DateStretch::new(d(2026, 11, 1), d(2026, 11, 14)); // 14 days
        let (line, update) = for_stretch(3000, None, stretch);
        assert_eq!(line.moved_sec, Some(3060));
        let update = update.expect("update when moved");
        assert_eq!(update.goal_sec, 3060);
        assert_eq!(update.from.layoff_start, d(2026, 11, 1));
        assert_eq!(update.from.goal_sec, 3000);
    }

    #[test]
    fn for_stretch_stays_when_stored_covers_these_days_and_more() {
        // Stored names these days AND more: the goal was already moved for them, so it stays.
        let stored = GoalBeforeLayoff::new(d(2026, 10, 30), 3000, Some(d(2026, 11, 15)));
        let stretch = DateStretch::new(d(2026, 11, 1), d(2026, 11, 14));
        let (line, update) = for_stretch(3000, Some(stored), stretch);
        assert_eq!(line.moved_sec, None);
        assert_eq!(line.text, "Goal 50:00 stays");
        assert!(update.is_none());
    }
}