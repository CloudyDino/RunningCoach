//! What a plan meant its weeks to be, so the rules and checks judge it by that rather than by its bare volumes
//! (SPEC AC 178–185), ported from `PlanIntent.kt`.

use chrono::{Datelike, Duration, NaiveDate};
use std::collections::{BTreeMap, BTreeSet};

use crate::calendar_math;
use crate::daniels_bands;
use crate::date_stretch::DateStretch;
use crate::graded_return::{self, ReturnWindow};
use crate::plan_type::PlanType;
use crate::progression_rule;
use crate::taper_shape::{self, RaceWeekShape};
use crate::training_method::{MethodId, TrainingMethod};
use crate::week_levels::WeekLevels;
use crate::workout_model::VolumeUnit;

/// Kotlin's `data class`, so `PartialEq` (its `equals`), `Clone` (its `copy` is done with struct-update syntax)
/// and `Debug`. `f64` fields keep it out of `Eq`/`Hash`.
#[derive(Debug, Clone, PartialEq)]
pub struct PlanIntent {
    pub plan_type: PlanType,
    pub taper_weeks: Option<i32>,
    pub race_week: Option<RaceWeekShape>,
    pub down_week_indexes: BTreeSet<i32>,
    pub replaced_longest_runs: BTreeMap<i32, f64>,
    pub replaced_volumes: BTreeMap<i32, f64>,
    pub away_stretches: Vec<DateStretch>,
    pub limited_stretches: Vec<DateStretch>,
    pub capped_stretches: Vec<DateStretch>,
    /// Limited weekdays by ISO number (Mon=0..Sun=6, `Weekday::num_days_from_monday`) with their caps in seconds
    /// (None: none). Kotlin keys this by `DayOfWeek`; chrono's `Weekday` is not `Ord`, so a `BTreeMap` needs the
    /// number key — the membership behaviour is identical.
    pub limited_weekdays: BTreeMap<u32, Option<i32>>,
    pub run_caps: Option<BTreeMap<NaiveDate, f64>>,
    pub levels: Option<WeekLevels>,
    pub realigned_layoff: Option<DateStretch>,
    pub built_on: Option<NaiveDate>,
    pub recovery_from: Option<NaiveDate>,
    /// The distance of a Post-race plan's completed race, so its first recovery run sees that 30-day reference.
    pub recovery_distance_m: Option<f64>,
    pub daniels_max_run: Option<f64>,
    pub guard_held_weeks: BTreeSet<i32>,
}

impl PlanIntent {
    /// Kotlin's `PlanIntent.NONE` — an empty intent of type `RACE`.
    pub const NONE: PlanIntent = PlanIntent {
        plan_type: PlanType::Race,
        taper_weeks: None,
        race_week: None,
        down_week_indexes: BTreeSet::new(),
        replaced_longest_runs: BTreeMap::new(),
        replaced_volumes: BTreeMap::new(),
        away_stretches: Vec::new(),
        limited_stretches: Vec::new(),
        capped_stretches: Vec::new(),
        limited_weekdays: BTreeMap::new(),
        run_caps: None,
        levels: None,
        realigned_layoff: None,
        built_on: None,
        recovery_from: None,
        recovery_distance_m: None,
        daniels_max_run: None,
        guard_held_weeks: BTreeSet::new(),
    };

    /// Whether a long run of `run` keeps its week's long-run share as this plan was built to keep it: `method`'s
    /// share and, for a Daniels plan that stores it, its cap of `daniels_max_run` in every week, with the Upper
    /// band's share in a week of 40 mi or more. `week_runs` is every workout's volume in the week, `capped_runs`
    /// of them held to a day's cap.
    pub fn long_run_passes_share(
        &self,
        method: &TrainingMethod,
        run: f64,
        week_runs: &[f64],
        capped_runs: i32,
    ) -> bool {
        method.long_run_passes_share(run, week_runs, capped_runs)
            && daniels_bands::long_run_keeps_cap(
                run,
                week_runs,
                capped_runs,
                self.daniels_max_run.filter(|_| method.id() == MethodId::Daniels),
                true,
            )
    }

    /// How many weeks before race week a race plan's volume peaks: its taper weeks, then race week.
    pub fn peak_weeks_before_race(&self) -> i32 {
        self.taper_weeks.unwrap_or(taper_shape::UNSTATED_WEEKS) + 1
    }

    /// The return window after each away stretch (SPEC AC 31–34). A stretch lying wholly in the lead-in that
    /// begins on `start_date` has one only when it is 6 days long, the whole lead-in (AC 213).
    pub fn return_windows(&self, start_date: Option<NaiveDate>) -> Vec<ReturnWindow> {
        self.away_stretches
            .iter()
            .filter(|s| {
                let in_lead = match start_date {
                    Some(sd) => in_lead_in(**s, sd),
                    None => false,
                };
                !(in_lead && s.days() < graded_return::LAYOFF_MIN_DAYS)
            })
            .filter_map(|s| graded_return::window(*s))
            .collect()
    }

    /// Whether an easy run of `volume` on `date` is held to a cap, as the generator holds it (SPEC AC 33, 34, 51,
    /// 58): its day has a cap in `run_caps` and the run is still within it, give or take the rounding tolerance
    /// in `unit`. Its week's long-run share counts it as a run fewer.
    pub fn caps_run(
        &self,
        date: NaiveDate,
        volume: f64,
        start_date: Option<NaiveDate>,
        unit: VolumeUnit,
    ) -> bool {
        let caps = match &self.run_caps {
            Some(c) => c,
            None => return self.capped_on(date, start_date),
        };
        caps.get(&date)
            .is_some_and(|cap| volume <= cap + progression_rule::rounding_tolerance(unit))
    }

    /// Whether `date` is held to a cap, for a record that stored no cap amounts: a limited weekday with a cap, a
    /// capped dated limited day, or a day of a halves or thirds return window after an away stretch.
    fn capped_on(&self, date: NaiveDate, start_date: Option<NaiveDate>) -> bool {
        self.limited_weekdays
            .get(&date.weekday().num_days_from_monday())
            .is_some_and(|v| v.is_some())
            || self
                .capped_stretches
                .iter()
                .any(|s| date >= s.first && date <= s.last)
            || self
                .return_windows(start_date)
                .iter()
                .any(|w| graded_return::share(w, date).is_some())
    }

    /// The week indexes, from `folder_start`, holding a day of an away stretch or its return window, which rule 2
    /// leaves out (SPEC AC 223).
    pub fn away_week_indexes(
        &self,
        folder_start: NaiveDate,
        start_date: Option<NaiveDate>,
    ) -> BTreeSet<i32> {
        let mut stretches = self.away_stretches.clone();
        stretches.extend(
            self.return_windows(start_date)
                .iter()
                .map(|w| DateStretch::new(w.first(), w.last())),
        );
        week_indexes(folder_start, &stretches)
    }

    /// The week indexes, from `folder_start`, holding a day of an away stretch, a limited stretch or a return
    /// window: the weeks built around time away, which the generator's own checks, down-week placement (AC 96)
    /// and the rules all leave out. A weekday-limited date is none of these (AC 233).
    pub fn held_week_indexes(
        &self,
        folder_start: NaiveDate,
        start_date: Option<NaiveDate>,
    ) -> BTreeSet<i32> {
        let mut held = self.away_week_indexes(folder_start, start_date);
        held.extend(week_indexes(folder_start, &self.limited_stretches));
        held
    }

    /// The week indexes, from `folder_start`, the rules leave out of their week-to-week comparisons (SPEC
    /// AC 180–182): each down week and the week after it, and every `held_week_indexes` week.
    pub fn exempt_week_indexes(
        &self,
        folder_start: NaiveDate,
        start_date: Option<NaiveDate>,
    ) -> BTreeSet<i32> {
        let mut exempt = self.down_week_indexes.clone();
        exempt.extend(self.down_week_indexes.iter().map(|&i| i + 1));
        exempt.extend(self.held_week_indexes(folder_start, start_date));
        exempt
    }

    /// Whether this plan was realigned around `layoff` (SPEC AC 235): the layoff its record stores, from the
    /// same first day, runs through `layoff`'s last.
    pub fn realigned_around(&self, layoff: DateStretch) -> bool {
        self.realigned_layoff
            .is_some_and(|rl| rl.first == layoff.first && layoff.last <= rl.last)
    }

    /// Whether this plan was built after `layoff` ended (user feedback 2026-12-05): its last day is before
    /// yesterday, so a day before `today` followed it unmissed, and before `built_on`.
    pub fn built_after(&self, layoff: DateStretch, today: NaiveDate) -> bool {
        layoff.last < today - Duration::days(1)
            && self.built_on.is_some_and(|bo| layoff.last < bo)
    }
}

impl Default for PlanIntent {
    fn default() -> Self {
        PlanIntent::NONE
    }
}

/// The week indexes, from `folder_start`, holding a day of any of `stretches`; none before it.
fn week_indexes(folder_start: NaiveDate, stretches: &[DateStretch]) -> BTreeSet<i32> {
    let mut set = BTreeSet::new();
    for s in stretches {
        let first = calendar_math::week_index_from(folder_start, s.first);
        let last = calendar_math::week_index_from(folder_start, s.last);
        for i in first..=last {
            if i >= 0 {
                set.insert(i);
            }
        }
    }
    set
}

/// Whether `stretch` lies wholly in the partial week from a non-Monday `start_date` to its Sunday.
fn in_lead_in(stretch: DateStretch, start_date: NaiveDate) -> bool {
    let full_week1 = calendar_math::monday_on_or_before(start_date) + Duration::weeks(1);
    start_date != calendar_math::monday_on_or_before(start_date)
        && stretch.first >= start_date
        && stretch.last < full_week1
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::graded_return::ReturnWindow;
    use crate::workout_model::VolumeUnit;

    // A folder Monday, and a Tuesday start with its six-day lead-in.
    fn monday() -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, 8).unwrap()
    }
    fn tuesday() -> NaiveDate {
        monday() + Duration::days(1)
    }
    fn set(xs: &[i32]) -> BTreeSet<i32> {
        xs.iter().copied().collect()
    }

    #[test]
    fn a_stretch_wholly_in_the_lead_in_has_a_return_window_only_when_it_is_the_six_day_lead_in() {
        let monday = monday();
        let tuesday = tuesday();
        let six_days = DateStretch::new(tuesday, tuesday + Duration::days(5));
        let five_days = DateStretch::new(tuesday + Duration::days(1), tuesday + Duration::days(5));

        assert_eq!(
            vec![ReturnWindow { stretch: six_days }],
            PlanIntent {
                away_stretches: vec![six_days],
                ..Default::default()
            }
            .return_windows(Some(tuesday))
        );
        assert_eq!(
            Vec::<ReturnWindow>::new(),
            PlanIntent {
                away_stretches: vec![five_days],
                ..Default::default()
            }
            .return_windows(Some(tuesday))
        );
        // From a Monday start there is no lead-in, and without a start date none is known.
        assert_eq!(
            vec![ReturnWindow { stretch: five_days }],
            PlanIntent {
                away_stretches: vec![five_days],
                ..Default::default()
            }
            .return_windows(Some(monday))
        );
        assert_eq!(
            vec![ReturnWindow { stretch: five_days }],
            PlanIntent {
                away_stretches: vec![five_days],
                ..Default::default()
            }
            .return_windows(None)
        );
    }

    #[test]
    fn a_stretch_running_into_full_week_1_keeps_its_whole_length_and_short_stretches_add_none() {
        let monday = monday();
        let tuesday = tuesday();
        let into_week1 =
            DateStretch::new(monday + Duration::days(5), monday + Duration::days(8));
        let two_days =
            DateStretch::new(monday + Duration::days(20), monday + Duration::days(21));

        let windows = PlanIntent {
            away_stretches: vec![into_week1, two_days],
            ..Default::default()
        }
        .return_windows(Some(tuesday));

        assert_eq!(vec![ReturnWindow { stretch: into_week1 }], windows);
        assert_eq!(windows.len(), 1);
        assert_eq!(windows[0].stretch.days(), 4);
    }

    #[test]
    fn down_weeks_and_the_weeks_after_them_and_weeks_holding_away_or_return_days_are_exempt() {
        let monday = monday();
        let tuesday = tuesday();
        let intent = PlanIntent {
            down_week_indexes: set(&[7]),
            away_stretches: vec![
                // 24-30 Mar in weeks 2 and 3; its return window, 31 Mar to 6 Apr, in weeks 3 and 4.
                DateStretch::new(
                    NaiveDate::from_ymd_opt(2027, 3, 24).unwrap(),
                    NaiveDate::from_ymd_opt(2027, 3, 30).unwrap(),
                ),
                // 19 Apr in week 6, with no return window.
                DateStretch::new(
                    NaiveDate::from_ymd_opt(2027, 4, 19).unwrap(),
                    NaiveDate::from_ymd_opt(2027, 4, 19).unwrap(),
                ),
                // Before the folder: only its return window's days from the folder Monday count, in weeks 0 and 1.
                DateStretch::new(
                    NaiveDate::from_ymd_opt(2027, 2, 20).unwrap(),
                    NaiveDate::from_ymd_opt(2027, 3, 3).unwrap(),
                ),
            ],
            ..Default::default()
        };

        assert_eq!(set(&[0, 1, 2, 3, 4, 6]), intent.held_week_indexes(monday, Some(monday)));
        assert_eq!(
            set(&[0, 1, 2, 3, 4, 6, 7, 8]),
            intent.exempt_week_indexes(monday, Some(monday))
        );
        assert_eq!(
            BTreeSet::new(),
            PlanIntent::NONE.exempt_week_indexes(monday, Some(tuesday))
        );
    }

    #[test]
    fn recorded_run_caps_and_build_dates_use_the_shared_calendar() {
        let monday = monday();
        let tuesday = tuesday();
        let layoff = DateStretch::new(monday, monday + Duration::days(2));
        let intent = PlanIntent {
            run_caps: Some([(tuesday, 5.0)].into_iter().collect()),
            built_on: Some(monday + Duration::days(4)),
            ..Default::default()
        };
        assert!(intent.caps_run(
            tuesday,
            5.0,
            Some(monday),
            VolumeUnit::DistanceM
        ));
        assert!(!intent.caps_run(
            tuesday,
            10000.0,
            Some(monday),
            VolumeUnit::DistanceM
        ));
        assert!(intent.built_after(layoff, monday + Duration::days(5)));
        assert!(!intent.built_after(layoff, monday + Duration::days(3)));
    }
}