//! Where a long run or session may sit — WorkoutKind.kt and HardDays.kt.

use chrono::NaiveDate;

use crate::date_stretch::days_between_long;
use crate::taper_shape::RaceWeekShape;
use crate::training_method::TrainingMethod;

/// The kind of a planned or classified workout.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum WorkoutKind {
    Easy,
    Long,
    Quality,
    Race,
}

/// Whether `kind` is a long run or session.
pub fn is_hard(kind: WorkoutKind) -> bool {
    matches!(kind, WorkoutKind::Long | WorkoutKind::Quality)
}

/// The days before the race inside which `method` places no long run: `race_week`'s own window when race week keeps
/// its long run (a Singles 5K's, `RaceWeekShape.longRunDaysBefore`), else the method's; the plan generator holds its
/// long runs to it too.
pub fn long_run_window(method: &TrainingMethod, race_week: Option<&RaceWeekShape>) -> i64 {
    race_week
        .and_then(|rw| rw.long_run_days_before)
        .map(|d| d as i64)
        .unwrap_or_else(|| method.long_run_min_days_before_race())
}

/// The days before the race inside which `method` places no workout of `kind`, race week planned as `race_week`;
/// None for an easy run or the race.
pub fn race_window(
    method: &TrainingMethod,
    kind: WorkoutKind,
    race_week: Option<&RaceWeekShape>,
) -> Option<i64> {
    match kind {
        WorkoutKind::Long => Some(long_run_window(method, race_week)),
        WorkoutKind::Quality => Some(method.quality_min_days_before_race()),
        WorkoutKind::Easy | WorkoutKind::Race => None,
    }
}

/// Whether a workout of `kind` on `date` is inside `method`'s window before the race on `race` (`race_window`).
pub fn in_race_window(
    method: &TrainingMethod,
    kind: WorkoutKind,
    date: NaiveDate,
    race: NaiveDate,
    race_week: Option<&RaceWeekShape>,
) -> bool {
    race_window(method, kind, race_week)
        .map(|window| {
            let days = days_between_long(date, race);
            (0..window).contains(&days)
        })
        .unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::training_method::{method_for, MethodId};
    use chrono::Duration;

    #[test]
    fn is_hard_matches_kotlin() {
        assert!(is_hard(WorkoutKind::Long));
        assert!(is_hard(WorkoutKind::Quality));
        assert!(!is_hard(WorkoutKind::Easy));
        assert!(!is_hard(WorkoutKind::Race));
    }

    #[test]
    fn windows_match_kotlin() {
        let daniels = method_for(MethodId::Daniels);
        let singles = method_for(MethodId::Singles);
        assert_eq!(long_run_window(&daniels, None), 6);
        assert_eq!(long_run_window(&singles, None), 6);
        // A race week that keeps its long run 2 days out (a Singles 5K's).
        let five_k_week = singles.race_week(5000.0);
        assert_eq!(five_k_week.long_run_days_before, Some(2));
        assert_eq!(long_run_window(&singles, Some(&five_k_week)), 2);
        assert_eq!(race_window(&daniels, WorkoutKind::Quality, None), Some(4));
        assert_eq!(race_window(&singles, WorkoutKind::Quality, None), Some(2));
        assert_eq!(race_window(&daniels, WorkoutKind::Easy, None), None);
        assert_eq!(race_window(&daniels, WorkoutKind::Race, None), None);
    }

    #[test]
    fn in_race_window_matches_kotlin() {
        let daniels = method_for(MethodId::Daniels);
        let race = NaiveDate::from_ymd_opt(2027, 2, 20).unwrap(); // a Saturday
                                                                  // 5 days before the race: inside the 6-day long-run window.
        let five_before = race - Duration::days(5);
        assert!(in_race_window(
            &daniels,
            WorkoutKind::Long,
            five_before,
            race,
            None
        ));
        // 6 days before: outside (0 until 6 excludes 6).
        let six_before = race - Duration::days(6);
        assert!(!in_race_window(
            &daniels,
            WorkoutKind::Long,
            six_before,
            race,
            None
        ));
        // On race day: days_between = 0, inside.
        assert!(in_race_window(
            &daniels,
            WorkoutKind::Long,
            race,
            race,
            None
        ));
        // Easy runs and the race itself have no window.
        assert!(!in_race_window(
            &daniels,
            WorkoutKind::Easy,
            five_before,
            race,
            None
        ));
        assert!(!in_race_window(
            &daniels,
            WorkoutKind::Race,
            five_before,
            race,
            None
        ));
    }
}
