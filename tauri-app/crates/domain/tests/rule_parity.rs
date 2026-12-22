//! Differential scenarios for the recently ported high-risk rules modules.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;
use runningcoach_domain::accepted_deviation::AcceptedDeviation;
use runningcoach_domain::analysed_plan::AnalysedPlan;
use runningcoach_domain::analysis_input::AnalysisInput;
use runningcoach_domain::availability::Availability;
use runningcoach_domain::away_rule::AwayRule;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::constants::METERS_PER_MILE;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::layoff_rule::LayoffRule;
use runningcoach_domain::num::KotlinSum;
use runningcoach_domain::plan_intent::PlanIntent;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::quality_rules::QualityRules;
use runningcoach_domain::realign_input::RealignInput;
use runningcoach_domain::revisable::Revisable;
use runningcoach_domain::rule_draft::{workout_volume, RuleDraft};
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::span_kind::SpanKind;
use runningcoach_domain::training_method::{DanielsMethod, TrainingMethod};
use runningcoach_domain::volume_rules::VolumeRules;
use runningcoach_domain::week_spread::{SpreadLimits, WeekSpreads};
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::{
    step_labels, DistanceUnit, LeafStep, RepeatBlock, StepIntensity, StepNode, WorkoutDoc,
};

const RULE_CORPUS: &str = include_str!("fixtures/parity/rule-corpus.tsv");

#[test]
fn kotlin_rule_scenarios_match_week_spread_layoff_and_quality_rules() {
    let rows: BTreeMap<_, _> = RULE_CORPUS
        .lines()
        .filter(|line| !line.is_empty() && !line.starts_with('#'))
        .map(|line| {
            let cols: Vec<_> = line.split('\t').collect();
            assert_eq!(cols.len(), 3);
            ((cols[0], cols[1]), cols[2])
        })
        .collect();

    week_spread(rows[&("user-example", "WeekSpread")]);
    quality(rows[&("four-t-reps", "QualityRules")]);
    three_zones(rows[&("three-zones", "QualityRules")]);
    layoff(rows[&("ten-day-gap", "LayoffRule")]);
    away(rows[&("away-stretch", "AwayRule")]);
    volume(rows[&("volume-ceiling", "VolumeRules")]);
}

fn week_spread(expected: &str) {
    let (method, bands) = daniels();
    let plan = classify(
        vec![
            workout(
                1,
                1,
                vec![StepNode::Leaf(easy(&bands, 2.25, step_labels::EASY))],
            ),
            workout(
                2,
                3,
                vec![
                    StepNode::Leaf(warm_cool(
                        &bands,
                        0.5,
                        step_labels::WARM_UP,
                        StepIntensity::Warmup,
                    )),
                    StepNode::Leaf(t_rep(&bands, 1.25)),
                    StepNode::Leaf(warm_cool(
                        &bands,
                        0.5,
                        step_labels::COOL_DOWN,
                        StepIntensity::Cooldown,
                    )),
                ],
            ),
            workout(
                3,
                6,
                vec![StepNode::Leaf(easy(&bands, 4.0, step_labels::LONG))],
            ),
        ],
        &method,
        &bands,
    );
    let input = input(plan.clone(), date(2027, 3, 1));
    let spread = WeekSpreads::spread(
        &input,
        &plan,
        0,
        7.0 * METERS_PER_MILE,
        &SpreadLimits::new(&|_| 0.0, 0.0),
    );
    let edits = spread
        .cuts
        .iter()
        .map(|cut| {
            format!(
                "{}:{}:{}:{}",
                cut.run.workout.id,
                bits(cut.cut),
                bits(workout_volume(&plan, &cut.run, &cut.steps)),
                sha256(canonical_steps(&cut.steps).as_bytes())
            )
        })
        .collect::<Vec<_>>()
        .join(";");
    let actual = [
        bits(spread.left),
        spread.unreadable.to_string(),
        bits(spread.easy_floor),
        spread
            .first
            .iter()
            .map(|v| format!("{v:?}").to_uppercase())
            .collect::<Vec<_>>()
            .join(","),
        spread.chain_held.to_string(),
        spread.any_run.to_string(),
        spread.editable.to_string(),
        spread.share_cap.map(bits).unwrap_or_else(|| "-".into()),
        spread.share_alongside.to_string(),
        spread
            .over_share
            .iter()
            .map(ToString::to_string)
            .collect::<Vec<_>>()
            .join(","),
        edits,
    ]
    .join("|");
    assert_eq!(actual, expected);
}

fn quality(expected: &str) {
    let (method, bands) = daniels();
    let plan = classify(
        vec![
            workout(
                1,
                0,
                vec![StepNode::Leaf(easy(&bands, 5.0, step_labels::EASY))],
            ),
            workout(2, 1, session(&bands, 4, t_rep(&bands, 1.0))),
            workout(
                3,
                3,
                vec![StepNode::Leaf(easy(&bands, 5.0, step_labels::EASY))],
            ),
            workout(
                4,
                6,
                vec![StepNode::Leaf(easy(&bands, 8.0, step_labels::LONG))],
            ),
        ],
        &method,
        &bands,
    );
    let actual = QualityRules::rule3(&input(plan, date(2027, 3, 1)))
        .iter()
        .map(quality_draft)
        .collect::<Vec<_>>()
        .join(";");
    assert_eq!(actual, expected);
}

fn layoff(expected: &str) {
    let (method, bands) = daniels();
    let plan = classify(
        (10..=40)
            .map(|day| {
                workout(
                    day as i64,
                    day,
                    vec![StepNode::Leaf(easy(&bands, 4.0, step_labels::EASY))],
                )
            })
            .collect(),
        &method,
        &bands,
    );
    let mut input = input(plan, date(2027, 3, 17));
    input.runs_per_week = 4;
    input.activities_from = date(2027, 3, 1);
    input.activities = [2, 3].map(|day| activity(date(2027, 3, 1 + day))).to_vec();
    let stretch = LayoffRule::layoff(&input).expect("ten-day layoff");
    let drafts = LayoffRule::rule0(&input);
    let targets = drafts
        .iter()
        .filter_map(|draft| {
            draft.target.as_ref().map(|target| {
                let volume = draft
                    .after_steps
                    .as_ref()
                    .and_then(|steps| steps.first())
                    .and_then(|node| match node {
                        StepNode::Leaf(l) => Some(l.volume(
                            runningcoach_domain::workout_model::VolumeUnit::DistanceM,
                            false,
                        )),
                        StepNode::Repeat(_) => None,
                    })
                    .map(bits)
                    .unwrap_or_else(|| "-".into());
                format!("{}:{volume}", target.workout.id)
            })
        })
        .collect::<Vec<_>>()
        .join(";");
    let actual = format!(
        "{}|{}|{}|{}",
        stretch.first,
        stretch.last,
        targets,
        drafts
            .iter()
            .map(|d| sha256(d.reason.as_bytes()))
            .collect::<Vec<_>>()
            .join(";")
    );
    assert_eq!(actual, expected);
}

/// The Away card over a steady 4-week plan with one UNAVAILABLE away stretch: four workouts removed
/// inside the stretch and the return window's runs rewritten to one easy step each. Mirrors the
/// exporter's `awayScenario`; holds the Rust port to the same drafts, changes and encodability.
fn away(expected: &str) {
    let (method, bands) = daniels();
    let workouts: Vec<PlanWorkout> = (0..4i32)
        .flat_map(|w| {
            let easy_mi = if w == 0 { 4.0 } else { 5.0 };
            let long_mi = if w == 0 { 8.0 } else { 10.0 };
            let id = 100 + 7 * w;
            vec![
                workout(
                    id as i64,
                    7 * w,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 2) as i64,
                    7 * w + 2,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 4) as i64,
                    7 * w + 4,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 6) as i64,
                    7 * w + 6,
                    vec![StepNode::Leaf(easy(&bands, long_mi, step_labels::LONG))],
                ),
            ]
        })
        .collect();
    let plan = classify(workouts, &method, &bands);
    let span = CalendarSpan::new(
        -1,
        SpanKind::Away,
        date(2027, 3, 14),
        date(2027, 3, 20),
        "",
        None,
        Availability::Unavailable,
    );
    let mut input = input(plan, date(2027, 3, 9));
    input.runs_per_week = 4;
    input.calendar_spans = vec![span];
    let drafts = AwayRule::drafts(&input);
    let changes = AwayRule::changes(&input);
    let drafts_str = drafts
        .iter()
        .map(|d| {
            format!(
                "{}:{}:{}",
                d.rule_id,
                sha256(d.reason.as_bytes()),
                d.encodable
            )
        })
        .collect::<Vec<_>>()
        .join(";");
    let changes_str = changes
        .iter()
        .map(|c| {
            format!(
                "{}:{}:{}:{}",
                c.workout.workout.id,
                c.replacement
                    .as_ref()
                    .map(|r| sha256(r.name.as_bytes()))
                    .unwrap_or_else(|| "-".into()),
                c.replacement
                    .as_ref()
                    .map(|r| sha256(r.description.as_deref().unwrap_or("").as_bytes()))
                    .unwrap_or_else(|| "-".into()),
                c.written
                    .as_ref()
                    .map(|w| sha256(w.as_bytes()))
                    .unwrap_or_else(|| "-".into()),
            )
        })
        .collect::<Vec<_>>()
        .join(";");
    let actual = format!("{drafts_str}||{changes_str}");
    assert_eq!(actual, expected);
}

/// The §6 volume rules over a steady two-week plan with a weekly ceiling and a long run over the method's
/// share. Mirrors the exporter's `volumeScenario`; holds the Rust port to the same rule 1 weekly cuts,
/// per-run/spike advisories and rule 2 long-run cuts.
fn volume(expected: &str) {
    let (method, bands) = daniels();
    let workouts: Vec<PlanWorkout> = (0..2i32)
        .flat_map(|w| {
            let easy_mi = if w == 0 { 4.0 } else { 5.0 };
            let long_mi = if w == 0 { 8.0 } else { 10.0 };
            let id = 100 + 7 * w;
            vec![
                workout(
                    id as i64,
                    7 * w,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 2) as i64,
                    7 * w + 2,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 4) as i64,
                    7 * w + 4,
                    vec![StepNode::Leaf(easy(&bands, easy_mi, step_labels::EASY))],
                ),
                workout(
                    (id + 6) as i64,
                    7 * w + 6,
                    vec![StepNode::Leaf(easy(&bands, long_mi, step_labels::LONG))],
                ),
            ]
        })
        .collect();
    let plan = classify(workouts, &method, &bands);
    let mut input = input(plan, date(2027, 3, 1));
    input.runs_per_week = 4;
    input.volume_ceiling = Some(22.0);
    let rule1 = VolumeRules::rule1(&input);
    let rule2 = VolumeRules::rule2(&input);
    let r1 = rule1.iter().map(volume_draft).collect::<Vec<_>>().join(";");
    let r2 = rule2.iter().map(volume_draft).collect::<Vec<_>>().join(";");
    let actual = format!("{r1}||{r2}");
    assert_eq!(actual, expected);
}

/// One draft's parity-relevant fields, mirroring the exporter's `volumeDraft`.
fn volume_draft(d: &RuleDraft) -> String {
    let mut uncovered: Vec<i64> = d.uncovered.iter().copied().collect();
    uncovered.sort();
    format!(
        "{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}:{}",
        d.rule_id,
        d.group_key.as_deref().unwrap_or("-"),
        sha256(d.reason.as_bytes()),
        sha256(d.citation.as_bytes()),
        opt_sha(d.current_value.as_deref()),
        opt_sha(d.proposed_value.as_deref()),
        opt_sha(d.finding.as_deref()),
        d.problem.as_deref().unwrap_or("-"),
        opt_sha(d.title.as_deref()),
        d.action
            .as_ref()
            .map(|a| format!("{a:?}"))
            .unwrap_or_else(|| "-".into()),
        d.change
            .as_ref()
            .map(|c| format!("{c:?}"))
            .unwrap_or_else(|| "-".into()),
        d.date
            .map(|dt| dt.to_string())
            .unwrap_or_else(|| "-".into()),
        d.target
            .as_ref()
            .map(|t| t.workout.id.to_string())
            .unwrap_or_else(|| "-".into()),
        d.subject
            .as_ref()
            .map(|s| s.workout.id.to_string())
            .unwrap_or_else(|| "-".into()),
        d.after_steps
            .as_ref()
            .map(|s| sha256(canonical_steps(s).as_bytes()))
            .unwrap_or_else(|| "-".into()),
        d.compared_values
            .iter()
            .map(|v| sha256(v.as_bytes()))
            .collect::<Vec<_>>()
            .join(","),
        uncovered
            .iter()
            .map(|x| x.to_string())
            .collect::<Vec<_>>()
            .join(","),
        d.notes
            .iter()
            .map(|n| sha256(n.as_bytes()))
            .collect::<Vec<_>>()
            .join(","),
        d.edits
            .iter()
            .map(|e| {
                format!(
                    "{}:{}:{}",
                    e.run.workout.id,
                    bits(e.cut),
                    sha256(canonical_steps(&e.steps).as_bytes()),
                )
            })
            .collect::<Vec<_>>()
            .join(","),
    )
}

fn opt_sha(value: Option<&str>) -> String {
    value
        .map(|v| sha256(v.as_bytes()))
        .unwrap_or_else(|| "-".into())
}

fn quality_draft(draft: &RuleDraft) -> String {
    [
        draft.rule_id.clone(),
        draft
            .about()
            .map(|w| w.workout.id.to_string())
            .unwrap_or_else(|| "-".into()),
        sha256(draft.reason.as_bytes()),
        draft
            .after_steps
            .as_ref()
            .map(|s| sha256(canonical_steps(s).as_bytes()))
            .unwrap_or_else(|| "-".into()),
        draft
            .compared_values
            .iter()
            .map(|v| sha256(v.as_bytes()))
            .collect::<Vec<_>>()
            .join(","),
    ]
    .join(":")
}

/// Rule 3 over a session reaching E, T, rest and R zones: its zone volumes in step order, the week's
/// zone distance summed in that order, and the drafts quoting it (review D1).
fn three_zones(expected: &str) {
    let (method, bands) = daniels();
    let jog = LeafStep::new(
        Some(step_labels::JOG),
        Some(60),
        None,
        None,
        Some(bands.rest),
        StepIntensity::Rest,
    );
    let r_rep = LeafStep::new(
        Some(step_labels::R),
        None,
        Some(0.3 * 1000.0),
        Some(DistanceUnit::KM),
        bands.r,
        StepIntensity::Interval,
    );
    let mixed = vec![
        StepNode::Leaf(warm_cool(
            &bands,
            1.3,
            step_labels::WARM_UP,
            StepIntensity::Warmup,
        )),
        StepNode::Repeat(RepeatBlock {
            reps: 4,
            steps: vec![t_rep(&bands, 1.1), jog.clone()],
        }),
        StepNode::Repeat(RepeatBlock {
            reps: 5,
            steps: vec![r_rep, jog],
        }),
        StepNode::Leaf(warm_cool(
            &bands,
            0.7,
            step_labels::COOL_DOWN,
            StepIntensity::Cooldown,
        )),
    ];
    let plan = classify(
        vec![
            workout(
                1,
                0,
                vec![StepNode::Leaf(easy(&bands, 5.3, step_labels::EASY))],
            ),
            workout(2, 1, mixed),
            workout(
                3,
                3,
                vec![StepNode::Leaf(easy(&bands, 5.3, step_labels::EASY))],
            ),
            workout(
                4,
                6,
                vec![StepNode::Leaf(easy(&bands, 8.7, step_labels::LONG))],
            ),
        ],
        &method,
        &bands,
    );
    let session = plan
        .workouts
        .iter()
        .find(|w| w.workout.id == 2)
        .expect("the mixed session");
    let zones = session
        .zone_distance_m
        .iter()
        .map(|(zone, m)| format!("{}:{}", format!("{zone:?}").to_uppercase(), bits(*m)))
        .collect::<Vec<_>>()
        .join(",");
    let week = bits(
        plan.week(0)
            .iter()
            .map(|w| w.zone_distance_m.values().kotlin_sum())
            .kotlin_sum(),
    );
    let drafts = QualityRules::rule3(&input(plan, date(2027, 3, 1)))
        .iter()
        .map(quality_draft)
        .collect::<Vec<_>>()
        .join(";");
    assert_eq!(format!("{zones}|{week}|{drafts}"), expected);
}

fn daniels() -> (
    TrainingMethod,
    runningcoach_domain::training_method::MethodBands,
) {
    let method = TrainingMethod::Daniels(DanielsMethod::default());
    let bands = method.bands(40.0).unwrap();
    (method, bands)
}

fn classify(
    workouts: Vec<PlanWorkout>,
    method: &TrainingMethod,
    bands: &runningcoach_domain::training_method::MethodBands,
) -> AnalysedPlan {
    workout_classifier::classify_with_bands(
        &folder(),
        &workouts,
        method,
        Some(bands),
        None,
        None,
        false,
        DistanceUnit::MI,
        false,
    )
}

fn folder() -> FolderSnapshot {
    FolderSnapshot {
        id: 900,
        name: "Spring".into(),
        start_date: Some(date(2027, 3, 1)),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    }
}

/// `RuleFixtures.workout`: a workout as the app writes it — its description is its encoded steps when
/// they encode, else null. Without this the harness diverges from the oracle on anything that reads a
/// workout's text (an Away card's `encodable`/`written`, a suggestion preview).
fn workout(id: i64, day: i32, steps: Vec<StepNode>) -> PlanWorkout {
    let doc = WorkoutDoc {
        steps: steps.clone(),
    };
    let description = if workout_classifier::is_fully_encodable(Some(&doc)) {
        Some(
            runningcoach_domain::workout_encoder::encode(&steps, DistanceUnit::MI)
                .expect("a fully encodable doc encodes"),
        )
    } else {
        None
    };
    PlanWorkout {
        id,
        folder_id: 900,
        day,
        name: format!("Run {id}"),
        description,
        doc: Some(doc),
    }
}

fn easy(
    bands: &runningcoach_domain::training_method::MethodBands,
    miles: f64,
    label: &str,
) -> LeafStep {
    LeafStep::new(
        Some(label),
        None,
        Some(miles * METERS_PER_MILE),
        Some(DistanceUnit::MI),
        Some(bands.e),
        StepIntensity::Active,
    )
}

fn warm_cool(
    bands: &runningcoach_domain::training_method::MethodBands,
    miles: f64,
    label: &str,
    intensity: StepIntensity,
) -> LeafStep {
    LeafStep::new(
        Some(label),
        None,
        Some(miles * METERS_PER_MILE),
        Some(DistanceUnit::MI),
        Some(bands.e),
        intensity,
    )
}

fn t_rep(bands: &runningcoach_domain::training_method::MethodBands, miles: f64) -> LeafStep {
    LeafStep::new(
        Some(step_labels::T),
        None,
        Some(miles * METERS_PER_MILE),
        Some(DistanceUnit::MI),
        bands.t,
        StepIntensity::Interval,
    )
}

fn session(
    bands: &runningcoach_domain::training_method::MethodBands,
    reps: i32,
    rep: LeafStep,
) -> Vec<StepNode> {
    vec![
        StepNode::Leaf(warm_cool(
            bands,
            1.0,
            step_labels::WARM_UP,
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
                    Some(bands.rest),
                    StepIntensity::Rest,
                ),
            ],
        }),
        StepNode::Leaf(warm_cool(
            bands,
            1.0,
            step_labels::COOL_DOWN,
            StepIntensity::Cooldown,
        )),
    ]
}

fn input(plan: AnalysedPlan, today: NaiveDate) -> AnalysisInput {
    let recent = today - chrono::Duration::days(1);
    AnalysisInput {
        today,
        plan: Some(plan),
        method_known: true,
        runs_per_week: 5,
        volume_ceiling: None,
        activities: vec![],
        activities_from: recent - chrono::Duration::weeks(12),
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: None,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis: ProgressionBasis {
            current_volume: None,
            recent_longest_run: None,
            current_volume_edited: false,
            peak_week: None,
            recent_runs: vec![runningcoach_domain::run_spike_guard::RunVolume {
                date: recent,
                volume: 100.0 * METERS_PER_MILE,
            }],
        },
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
        realign_input: None::<RealignInput>,
        accepted_deviations: vec![] as Vec<AcceptedDeviation>,
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

fn activity(date: NaiveDate) -> RunActivity {
    RunActivity {
        id: date.to_string(),
        start_date_local: date.and_hms_opt(7, 0, 0).unwrap(),
        r#type: Some("Run".into()),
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

fn canonical_steps(nodes: &[StepNode]) -> String {
    nodes
        .iter()
        .map(|node| match node {
            StepNode::Leaf(s) => [
                "L".into(),
                s.label
                    .as_deref()
                    .map(base64_url)
                    .unwrap_or_else(|| "-".into()),
                s.duration_sec
                    .map(|v| v.to_string())
                    .unwrap_or_else(|| "-".into()),
                s.distance_m.map(bits).unwrap_or_else(|| "-".into()),
                s.distance_unit
                    .map(|v| if v == DistanceUnit::MI { "MI" } else { "KM" })
                    .unwrap_or("-")
                    .into(),
                s.pace
                    .map(|p| format!("{},{}", bits(p.fast_sec_per_mi), bits(p.slow_sec_per_mi)))
                    .unwrap_or_else(|| "-".into()),
                format!("{:?}", s.intensity).to_uppercase(),
                s.unread_pace_units
                    .as_deref()
                    .map(base64_url)
                    .unwrap_or_else(|| "-".into()),
                s.stated_pace.map(bits).unwrap_or_else(|| "-".into()),
            ]
            .join(","),
            StepNode::Repeat(r) => [
                "R".into(),
                r.reps.to_string(),
                base64_url(
                    &r.steps
                        .iter()
                        .map(|s| canonical_steps(&[StepNode::Leaf(s.clone())]))
                        .collect::<Vec<_>>()
                        .join(";"),
                ),
            ]
            .join(","),
        })
        .collect::<Vec<_>>()
        .join(";")
}

fn base64_url(value: &str) -> String {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::new();
    for c in value.as_bytes().chunks(3) {
        let n = (c[0] as u32) << 16
            | c.get(1).copied().map(|v| (v as u32) << 8).unwrap_or(0)
            | c.get(2).copied().unwrap_or(0) as u32;
        out.push(A[((n >> 18) & 63) as usize] as char);
        out.push(A[((n >> 12) & 63) as usize] as char);
        if c.len() > 1 {
            out.push(A[((n >> 6) & 63) as usize] as char);
        }
        if c.len() > 2 {
            out.push(A[(n & 63) as usize] as char);
        }
    }
    out
}

fn date(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).unwrap()
}
fn bits(v: f64) -> String {
    format!("{:016x}", v.to_bits())
}

fn sha256(input: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut v = input.to_vec();
    v.push(128);
    while v.len() % 64 != 56 {
        v.push(0)
    }
    v.extend_from_slice(&(input.len() as u64 * 8).to_be_bytes());
    let mut s = [
        0x6a09e667u32,
        0xbb67ae85,
        0x3c6ef372,
        0xa54ff53a,
        0x510e527f,
        0x9b05688c,
        0x1f83d9ab,
        0x5be0cd19,
    ];
    for b in v.as_chunks::<64>().0 {
        let mut w = [0; 64];
        for (i, x) in b.as_chunks::<4>().0.iter().enumerate() {
            w[i] = u32::from_be_bytes(*x)
        }
        for i in 16..64 {
            let a = w[i - 15];
            let q = w[i - 2];
            w[i] = w[i - 16]
                .wrapping_add(a.rotate_right(7) ^ a.rotate_right(18) ^ (a >> 3))
                .wrapping_add(w[i - 7])
                .wrapping_add(q.rotate_right(17) ^ q.rotate_right(19) ^ (q >> 10))
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = s;
        for i in 0..64 {
            let t1 = h
                .wrapping_add(e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25))
                .wrapping_add((e & f) ^ (!e & g))
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let t2 = (a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22))
                .wrapping_add((a & b) ^ (a & c) ^ (b & c));
            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2)
        }
        for (sv, x) in s.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *sv = sv.wrapping_add(x)
        }
    }
    s.iter().map(|x| format!("{x:08x}")).collect()
}
