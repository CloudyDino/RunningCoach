//! Small plans and inputs shared by the rules-engine tests: a synthetic folder starting on Monday
//! [`start`].
//!
//! Mirrors the `RuleFixtures` object in `RulesEngineTest.kt` (test-only, as in the Kotlin: the object
//! lives in the test source set). Its `val` members become functions — a `NaiveDate` cannot be a
//! `const`, and the bands are cheap to recompute — and its named-default parameters become explicit
//! arguments, in the Kotlin file's own order; a test sets the few it needs and passes the rest as the
//! defaults documented per function.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availability::Availability;
use crate::calendar_span::CalendarSpan;
use crate::constants::{LOOKBACK_WEEKS, METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::folder_snapshot::FolderSnapshot;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::{per_session_step, ProgressionBasis};
use crate::revisable::Revisable;
use crate::run_spike_guard::RunVolume;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::workout_classifier;
use crate::workout_encoder;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, RepeatBlock, StepIntensity, StepNode, WorkoutDoc, Zone,
};

/// The synthetic folder's id, as the Kotlin `FOLDER_ID`.
pub const FOLDER_ID: i64 = 900;
/// The VDOT the fixtures' bands are derived from, as the Kotlin `VDOT`.
pub const VDOT: f64 = 40.0;

/// The synthetic folder's Monday start, 2027-03-01, as the Kotlin `START`.
pub fn start() -> NaiveDate {
    NaiveDate::from_ymd_opt(2027, 3, 1).expect("a real date")
}

/// The Daniels method, as the Kotlin `DANIELS`.
pub fn danjels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

/// The Singles method, as the Kotlin `SINGLES`.
pub fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

/// The Daniels bands at [`VDOT`], as the Kotlin `D_BANDS`.
pub fn d_bands() -> crate::training_method::MethodBands {
    danjels()
        .bands(VDOT)
        .expect("VDOT 40.0 derives Daniels bands")
}

/// The Singles bands at [`VDOT`], as the Kotlin `S_BANDS`.
pub fn s_bands() -> crate::training_method::MethodBands {
    singles()
        .bands(VDOT)
        .expect("VDOT 40.0 derives Singles bands")
}

/// `miles` in metres, as the Kotlin `mi`.
pub fn mi(miles: f64) -> f64 {
    miles * METERS_PER_MILE
}

/// An easy run of `miles` at the Daniels E band, labelled `label`, as the Kotlin `easyMi`.
///
/// The Kotlin default label is [`step_labels::EASY`].
pub fn easy_mi(miles: f64, label: &str) -> LeafStep {
    LeafStep::new(
        Some(label),
        None,
        Some(mi(miles)),
        Some(DistanceUnit::MI),
        Some(d_bands().e),
        StepIntensity::Active,
    )
}

/// A long run of `miles`, as the Kotlin `longMi`.
pub fn long_mi(miles: f64) -> LeafStep {
    easy_mi(miles, step_labels::LONG)
}

/// An easy run of `minutes` at the Singles E band, labelled `label`, as the Kotlin `easyMin`.
///
/// The Kotlin default label is [`step_labels::EASY`].
pub fn easy_min(minutes: i32, label: &str) -> LeafStep {
    LeafStep::new(
        Some(label),
        Some(minutes * SECONDS_PER_MINUTE),
        None,
        None,
        Some(s_bands().e),
        StepIntensity::Active,
    )
}

/// A T rep of `miles` at the Daniels T band, as the Kotlin `tRep`. The Kotlin default is 1.0.
pub fn t_rep(miles: f64) -> LeafStep {
    LeafStep::new(
        Some(step_labels::T),
        None,
        Some(mi(miles)),
        Some(DistanceUnit::MI),
        d_bands().t,
        StepIntensity::Interval,
    )
}

/// An I rep of `km` at the Daniels I band, as the Kotlin `iRep`. The Kotlin default is 1.0.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn i_rep(km: f64) -> LeafStep {
    LeafStep::new(
        Some(step_labels::I),
        None,
        Some(km * 1000.0),
        Some(DistanceUnit::KM),
        d_bands().i,
        StepIntensity::Interval,
    )
}

/// An R rep of `km` at the Daniels R band, as the Kotlin `rRep`. The Kotlin default is 0.4.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn r_rep(km: f64) -> LeafStep {
    LeafStep::new(
        Some(step_labels::R),
        None,
        Some(km * 1000.0),
        Some(DistanceUnit::KM),
        d_bands().r,
        StepIntensity::Interval,
    )
}

/// A sub-T rep of `minutes` at the Singles sub-T10 band, as the Kotlin `subTRep`.
pub fn sub_t_rep(minutes: i32) -> LeafStep {
    LeafStep::new(
        Some(step_labels::SUB_T),
        Some(minutes * SECONDS_PER_MINUTE),
        None,
        None,
        s_bands().sub_t10,
        StepIntensity::Interval,
    )
}

/// A Daniels session: 1 mi warm-up, `reps` × `rep` with a 60 s jog, 1 mi cool-down, as the Kotlin
/// `session`.
pub fn session(reps: i32, rep: LeafStep) -> Vec<StepNode> {
    vec![
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::WARM_UP),
            None,
            Some(mi(1.0)),
            Some(DistanceUnit::MI),
            Some(d_bands().e),
            StepIntensity::Warmup,
        )),
        StepNode::Repeat(RepeatBlock {
            reps,
            steps: vec![
                rep,
                LeafStep::new(
                    Some(step_labels::JOG),
                    Some(60),
                    None,
                    None,
                    Some(d_bands().rest),
                    StepIntensity::Rest,
                ),
            ],
        }),
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::COOL_DOWN),
            None,
            Some(mi(1.0)),
            Some(DistanceUnit::MI),
            Some(d_bands().e),
            StepIntensity::Cooldown,
        )),
    ]
}

/// A Singles session: 10 min warm-up, `reps` × `minutes` sub-T with a 60 s jog, 10 min cool-down, as
/// the Kotlin `singlesSession`.
pub fn singles_session(reps: i32, minutes: i32) -> Vec<StepNode> {
    let mut warm_up = easy_min(10, step_labels::WARM_UP);
    warm_up.intensity = StepIntensity::Warmup;
    let mut cool_down = easy_min(10, step_labels::COOL_DOWN);
    cool_down.intensity = StepIntensity::Cooldown;
    vec![
        StepNode::Leaf(warm_up),
        StepNode::Repeat(RepeatBlock {
            reps,
            steps: vec![
                sub_t_rep(minutes),
                LeafStep::new(
                    Some(step_labels::JOG),
                    Some(60),
                    None,
                    None,
                    Some(s_bands().rest),
                    StepIntensity::Rest,
                ),
            ],
        }),
        StepNode::Leaf(cool_down),
    ]
}

/// A workout as the app writes it: its description is its encoded steps when they encode, as the
/// Kotlin `workout`.
///
/// The Kotlin default name is `"Run $id"`; the Kotlin `WorkoutEncoder.encode` pace unit defaults to
/// [`DistanceUnit::MI`].
pub fn workout(id: i64, day: i32, steps: Vec<StepNode>, name: &str) -> PlanWorkout {
    let doc = WorkoutDoc {
        steps: steps.clone(),
    };
    let description = if workout_classifier::is_fully_encodable(Some(&doc)) {
        Some(
            workout_encoder::encode(&steps, DistanceUnit::MI)
                .expect("a fully encodable doc encodes"),
        )
    } else {
        None
    };
    PlanWorkout {
        id,
        folder_id: FOLDER_ID,
        day,
        name: name.to_string(),
        description,
        doc: Some(doc),
    }
}

/// `workouts` classified under `method` in the synthetic "Spring" folder, as the Kotlin `plan`.
///
/// The Kotlin defaults are `method = DANIELS` and `raceDate = null`; `WorkoutClassifier.classify`'s
/// own defaults are passed explicitly here (its `paces` default to the workouts' labelled ones).
pub fn plan(
    workouts: &[PlanWorkout],
    method: TrainingMethod,
    race_date: Option<NaiveDate>,
) -> AnalysedPlan {
    let folder = FolderSnapshot {
        id: FOLDER_ID,
        name: "Spring".to_string(),
        start_date: Some(start()),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    };
    workout_classifier::classify(
        &folder,
        workouts,
        &method,
        race_date,
        &workout_classifier::labelled_paces(workouts),
        None,
        false,
        DistanceUnit::MI,
        false,
    )
}

/// Input with `plan` and a non-binding spike baseline, so other rule tests stay isolated from the
/// 30-day rule, as the Kotlin `input`.
///
/// The Kotlin default `today` is [`start`]. Every [`AnalysisInput`] field is set: the ones the Kotlin
/// helper leaves to its data class's defaults take those defaults here.
pub fn input(plan: Option<AnalysedPlan>, today: NaiveDate) -> AnalysisInput {
    let athlete_basis = plan
        .as_ref()
        .map(|plan| {
            let unit = per_session_step(
                plan.method.volume_unit(),
                plan.paces.get(&Zone::E).map(|band| band.fast_sec_per_mi),
            );
            ProgressionBasis {
                recent_runs: vec![RunVolume {
                    date: today - Duration::days(1),
                    volume: 100.0 * unit,
                }],
                ..Default::default()
            }
        })
        .unwrap_or_default();
    AnalysisInput {
        today,
        plan,
        method_known: true,
        runs_per_week: 5,
        volume_ceiling: None,
        activities: vec![],
        activities_from: today - Duration::weeks(LOOKBACK_WEEKS as i64),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: None,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis,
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

/// The proposed workout's steps in execution order, as the Kotlin `afterLeaves`.
pub fn after_leaves(s: &Suggestion) -> Vec<LeafStep> {
    let after = s.after.as_ref().expect("a suggestion states its proposal");
    let steps = after.steps.as_ref().expect("a proposal states its steps");
    WorkoutDoc {
        steps: steps.clone(),
    }
    .leaves()
}

/// Days `first` to `last` from [`start`] limited to `miles` of easy running at the slow edge of the E
/// band: each easy run over it gets one targeted Limited trim (SPEC AC 80), an ordinary
/// single-workout edit, as the Kotlin `limitedDays`.
///
/// The Kotlin defaults are `last = first` and `miles = 3.0`.
// Consumed by the sub-batch B/C mirrors (batches 41/42); remove this allow then.
#[allow(dead_code)]
pub fn limited_days(first: i32, last: i32, miles: f64) -> CalendarSpan {
    let mut span = CalendarSpan::new(
        -1,
        SpanKind::Away,
        start() + Duration::days(first as i64),
        start() + Duration::days(last as i64),
        "",
        None,
        Availability::Limited,
    );
    span.cap_sec = Some((miles * d_bands().e.slow_sec_per_mi).ceil() as i32 + 1);
    span
}
