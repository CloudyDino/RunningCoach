//! Everything one analysis reads — AnalysisInput.kt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::accepted_deviation::AcceptedDeviation;
use crate::analysed_plan::AnalysedPlan;
use crate::anchor::AnchorCandidate;
use crate::calendar_span::CalendarSpan;
use crate::changeable_day;
use crate::goal_before_layoff::GoalBeforeLayoff;
use crate::injury_report::{CompletedWorkout, InjuryReport};
use crate::plan_intent::PlanIntent;
use crate::progression_rule::ProgressionBasis;
use crate::realign_input::RealignInput;
use crate::revisable::Revisable;
use crate::run_activity::RunActivity;
use crate::wellness::WellnessRecord;

/// Everything one analysis reads. `plan` is None when no plan folder is analysed; `method_known` is
/// false when the plan's method was neither recorded nor chosen; `volume_ceiling` is the effective
/// ceiling (`Analytics.effectiveCeiling`) in the plan method's unit, as are `athlete_basis` and
/// `plan_basis`; `activities` cover `activities_from` through `today`; `threshold_pace_setting` is the
/// athlete's Run threshold pace in sec/mi.
#[derive(Debug, Clone, PartialEq)]
pub struct AnalysisInput {
    pub today: NaiveDate,
    pub plan: Option<AnalysedPlan>,
    pub method_known: bool,
    pub runs_per_week: i32,
    pub volume_ceiling: Option<f64>,
    pub activities: Vec<RunActivity>,
    pub activities_from: NaiveDate,
    pub wellness: Vec<WellnessRecord>,
    pub injury_reports: Vec<InjuryReport>,
    pub anchor_vdot: Option<f64>,
    pub threshold_pace_setting: Option<f64>,
    pub race_date: Option<NaiveDate>,
    pub completed_workouts: Vec<CompletedWorkout>,
    pub rejected_fingerprints: BTreeSet<String>,
    /// False for a plan built outside the app (`WorkoutClassifier.isFullyLabelled`); every edit to it
    /// is then advisory.
    pub fully_labelled: bool,
    /// SICK, INJURED and HOLIDAY spans overlapping `activities_from` onwards, and the athlete's away
    /// periods.
    pub calendar_spans: Vec<CalendarSpan>,
    /// The athlete's progression basis as of `today` (`Analytics.volumeBasis`).
    pub athlete_basis: ProgressionBasis,
    /// The basis a generated `plan` was built from, as its record stores it; None for an external plan
    /// or a record written before bases were stored, which rule 1 judges by `athlete_basis` instead.
    pub plan_basis: Option<ProgressionBasis>,
    /// The analysed plan's goal time in seconds, as its record stores it; None when none is set.
    pub goal_time_sec: Option<i32>,
    /// The goal before the layoff that last moved `goal_time_sec`; None when no layoff card was
    /// accepted since it was set.
    pub goal_before_layoff: Option<GoalBeforeLayoff>,
    /// The current fitness anchor `anchor_vdot` comes from, and its activity's name; None without one.
    pub anchor: Option<AnchorCandidate>,
    /// Whether `anchor` is projected; used by direct realignment inputs that do not supply
    /// `realign_anchor`.
    pub anchor_projected: bool,
    pub anchor_name: Option<String>,
    /// The fitness anchor to carry into Realign; threshold advice always uses `anchor` and
    /// `anchor_vdot`.
    pub realign_anchor: Option<AnchorCandidate>,
    pub realign_anchor_projected: bool,
    /// The id of the athlete's first sport-settings record covering `Run`, the one the threshold card
    /// writes.
    pub threshold_settings_id: Option<i64>,
    /// The plan folder whose shared anchor a threshold action must still match, when one supplied the
    /// paces.
    pub threshold_anchor_folder_id: Option<i64>,
    /// What `plan` meant its weeks to be (SPEC AC 178–184); `PlanIntent::NONE` when unknown (an
    /// external plan, a legacy record), a Race plan with nothing judged as intended.
    pub plan_intent: PlanIntent,
    /// Whether a revision of `plan` can be written, and if not why (SPEC AC 61, 75).
    pub revisable: Revisable,
    /// What `plan`'s record says it was built from, set only when it can be realigned (SPEC AC 133);
    /// else None.
    pub realign_input: Option<RealignInput>,
    /// The deviations `plan`'s record stores as accepted for its moved workouts (move SPEC AC 110).
    pub accepted_deviations: Vec<AcceptedDeviation>,
    /// Whether rule 1 leaves out each down week of `plan_intent` and the week after it, as it does for
    /// the generator's own shape; false when it judges a user's move, which a down week does not
    /// excuse (QA-4).
    pub down_weeks_exempt: bool,
    pub fixed_workout_ids: BTreeSet<i64>,
    pub judged_weeks: Option<BTreeSet<i32>>,
    pub plan_week_limits: BTreeMap<NaiveDate, f64>,
    pub chains_per_run: bool,
    pub race_days: BTreeMap<NaiveDate, String>,
}

impl AnalysisInput {
    /// Whether week `i` is judged for volume and share.
    pub fn judges_week(&self, i: i32) -> bool {
        self.judged_weeks
            .as_ref()
            .is_none_or(|weeks| weeks.contains(&i))
    }

    /// The first day an Away or Realign card's plan changes: today, or tomorrow once `activities` hold
    /// today's run (`PlanRevision.firstChangeableDay`, REQUEST 14).
    pub fn first_changeable_day(&self) -> NaiveDate {
        changeable_day::first_changeable_day(self.today, &self.activities)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn input(today: NaiveDate, activities: Vec<RunActivity>) -> AnalysisInput {
        AnalysisInput {
            today,
            plan: None,
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: None,
            activities,
            activities_from: today,
            wellness: vec![],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans: vec![],
            athlete_basis: Default::default(),
            plan_basis: None,
            goal_time_sec: None,
            goal_before_layoff: None,
            anchor: None,
            anchor_projected: false,
            anchor_name: None,
            realign_anchor: None,
            realign_anchor_projected: false,
            threshold_settings_id: None,
            threshold_anchor_folder_id: None,
            plan_intent: PlanIntent::NONE,
            revisable: Revisable::NotBuiltHere,
            realign_input: None,
            accepted_deviations: vec![],
            down_weeks_exempt: true,
            fixed_workout_ids: BTreeSet::new(),
            judged_weeks: None,
            plan_week_limits: BTreeMap::new(),
            chains_per_run: false,
            race_days: BTreeMap::new(),
        }
    }

    fn run_on(date: NaiveDate) -> RunActivity {
        RunActivity {
            id: "a".to_string(),
            start_date_local: date.and_hms_opt(7, 0, 0).expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(5000.0),
            moving_time_sec: Some(1800),
            elapsed_time_sec: Some(1800),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    #[test]
    fn judges_week_defaults_to_true_and_reads_the_set_when_one_is_supplied() {
        let input = input(d(2027, 3, 8), vec![]);
        assert!(input.judges_week(0));
        let with_weeks = AnalysisInput {
            judged_weeks: Some(BTreeSet::from([1, 3])),
            ..input
        };
        assert!(with_weeks.judges_week(1));
        assert!(!with_weeks.judges_week(0));
        assert!(!with_weeks.judges_week(3 - 1));
    }

    #[test]
    fn first_changeable_day_moves_with_a_run_today() {
        let today = d(2027, 3, 8);
        assert_eq!(today, input(today, vec![]).first_changeable_day());
        assert_eq!(
            d(2027, 3, 9),
            input(today, vec![run_on(today)]).first_changeable_day()
        );
    }
}
