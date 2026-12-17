//! How a race plan tapers into its race — TaperShape.kt.

use chrono::Weekday;
use std::ops::RangeInclusive;

/// The taper weeks before race week a plan that states none is read as, an external plan's or one with no
/// record, so its peak is 3 weeks out.
pub const UNSTATED_WEEKS: i32 = 2;

// The week only the race's taper windows cut: at the peak, which a taper week stays a unit under.
const WINDOWS_ONLY_SHARE: f64 = 1.0;

/// `week_shares` are the weeks between the peak week and race week, in order, each at most its share of the peak
/// week's volume; `race_week` is what race week runs before the race, and race week, its race counted, is at most
/// `race_week_share` of the peak. The peak is `weeks` + 1 weeks before race week.
#[derive(Debug, Clone, PartialEq)]
pub struct TaperShape {
    pub week_shares: Vec<f64>,
    pub race_week_share: f64,
    pub race_week: RaceWeekShape,
}

impl TaperShape {
    pub fn new(
        week_shares: Vec<f64>,
        race_week_share: f64,
        race_week: RaceWeekShape,
    ) -> TaperShape {
        TaperShape {
            week_shares,
            race_week_share,
            race_week,
        }
    }

    /// The taper weeks before race week.
    pub fn weeks(&self) -> usize {
        self.week_shares.len()
    }

    /// This shape for a race on `race_day` whose taper windows reach `window_days` days before it
    /// (`HardDays.longRunWindow`). A shape tapering in race week alone gains the week before race week when the
    /// windows reach back into it, as they do for a race early in its week: that week, held a unit under the peak,
    /// is the one they cut, so the peak stays whole.
    pub fn for_race_on(&self, race_day: Weekday, window_days: i64) -> TaperShape {
        if self.weeks() == 0 && ((race_day.num_days_from_monday() + 1) as i64) < window_days {
            TaperShape {
                week_shares: vec![WINDOWS_ONLY_SHARE],
                race_week_share: self.race_week_share,
                race_week: self.race_week.clone(),
            }
        } else {
            self.clone()
        }
    }
}

/// Race week's runs before the race, as a method plans them for a race distance. `sessions` of the week's own
/// quality sessions stay, each on a run day at least the method's quality window before the race and nearest it,
/// none the day after another; None keeps every session of the schedule's week but the one the race replaces. A
/// `sharpener` comes first, 2-3 days out, and counts among the week's sessions. `easy_cuts` None shares the rest
/// of race week's budget out as easy running; otherwise race week is a Copeland week: every easy run is as long as
/// the peak week's normal easy run, the last ones before the race shortened by these shares, nearest the race
/// first, none longer, within the normal week less those cuts, its race not counted, and shares that budget as for
/// None when it does not fit. `long_run_days_before` set keeps the normal week's long run, as built for it, on its
/// day when that is at least so many days before the race; None, or a day nearer the race or after it, drops it.
#[derive(Debug, Clone, PartialEq)]
pub struct RaceWeekShape {
    pub sessions: Option<i32>,
    pub sharpener: Option<Sharpener>,
    pub easy_cuts: Option<Vec<f64>>,
    pub long_run_days_before: Option<i32>,
}

impl RaceWeekShape {
    /// Easy runs only, sharing race week's budget.
    pub const EASY: RaceWeekShape = RaceWeekShape {
        sessions: Some(0),
        sharpener: None,
        easy_cuts: None,
        long_run_days_before: None,
    };
}

impl Default for RaceWeekShape {
    fn default() -> Self {
        Self::EASY
    }
}

/// A race-week sharpener (Copeland, The Norwegian Singles Method, Tables 3.3 and 3.5): `reps` reps of `rep_sec`
/// with `walk_sec` walks, at the method's band for the race pace of `rep_pace_distance_m`, the last `goal_pace_reps`
/// of them at the goal race's pace, on the run day `days_before` the race, the furthest first.
#[derive(Debug, Clone, PartialEq)]
pub struct Sharpener {
    pub reps: i32,
    pub rep_sec: i32,
    pub walk_sec: i32,
    pub rep_pace_distance_m: f64,
    pub goal_pace_reps: i32,
    pub days_before: RangeInclusive<i32>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Weekday;

    #[test]
    fn weeks_counts_shares() {
        let shape = TaperShape::new(vec![0.7], 0.5, RaceWeekShape::EASY);
        assert_eq!(shape.weeks(), 1);
        let easy = TaperShape::new(vec![], 0.5, RaceWeekShape::EASY);
        assert_eq!(easy.weeks(), 0);
    }

    #[test]
    fn for_race_on_gains_a_week_when_windows_reach_back() {
        // A shape tapering in race week alone (0 shares) for a race whose window (6 days) reaches back into the
        // week before race week (a race early in its week: Wednesday, iso 3 < 6) gains the week before.
        let shape = TaperShape::new(vec![], 0.5, RaceWeekShape::EASY);
        let gained = shape.for_race_on(Weekday::Wed, 6);
        assert_eq!(gained.weeks(), 1);
        assert_eq!(gained.week_shares, vec![1.0]);
        // A race late in its week (Saturday, iso 6, not < 6) keeps the empty shape.
        let kept = shape.for_race_on(Weekday::Sat, 6);
        assert_eq!(kept.weeks(), 0);
        // A shape with shares never changes.
        let with_shares = TaperShape::new(vec![0.7], 0.5, RaceWeekShape::EASY);
        assert_eq!(
            with_shares.for_race_on(Weekday::Wed, 6).week_shares,
            vec![0.7]
        );
    }

    #[test]
    fn easy_race_week_is_the_default() {
        assert_eq!(RaceWeekShape::default(), RaceWeekShape::EASY);
        assert_eq!(RaceWeekShape::EASY.sessions, Some(0));
        assert!(RaceWeekShape::EASY.sharpener.is_none());
        assert!(RaceWeekShape::EASY.easy_cuts.is_none());
        assert!(RaceWeekShape::EASY.long_run_days_before.is_none());
    }
}
