//! The write path against the JVM (`scripts/parity/WritePathExporter.kt`): for a sample of the
//! plan corpus's generated plans, the Rust `plan_checks`, `analyse`, `pre_write`, two move checks,
//! a delete check and a realign proposal around a layoff must answer as the Kotlin ones did. Each
//! row carries the full encoded request; this test regenerates the plan from it. Free text is
//! compared by SHA-256 prefix, doubles by raw bits, lists in the order they are returned.

use std::collections::BTreeSet;
use std::io::Read;
use std::panic::{catch_unwind, AssertUnwindSafe};

use chrono::{Days, NaiveDate, NaiveTime};
use runningcoach_app::{dto_mapping, plan_record_analysis};
use runningcoach_domain::analysed_plan::AnalysedPlan;
use runningcoach_domain::analysis_input::AnalysisInput;
use runningcoach_domain::anchor::{AnchorCandidate, AnchorSource};
use runningcoach_domain::constants::METERS_PER_MILE;
use runningcoach_domain::delete_check::{self, DeleteCheckInput, DeleteCheckResult};
use runningcoach_domain::hard_days::WorkoutKind;
use runningcoach_domain::move_check::{self, MoveCheckInput, MoveCheckResult, MoveViolation};
use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::{self, PlanValidation};
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::plan_verifier::PlanVerifier;
use runningcoach_domain::realign_input::RealignOption;
use runningcoach_domain::realign_proposal::RealignedPlan;
use runningcoach_domain::realigner::Realigner;
use runningcoach_domain::revisable::Revisable;
use runningcoach_domain::rules_engine;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::suggestion::Suggestion;
use runningcoach_domain::verification_report::{CheckStatus, VerificationReport};
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::VolumeUnit;

#[path = "../../domain/tests/support/codec.rs"]
mod codec;
use codec::{bits, decode_request, sha16};

const CORPUS_GZ: &[u8] =
    include_bytes!("../../domain/tests/fixtures/parity/write-path-corpus.tsv.gz");
/// Every 37th plan-corpus case that validates.
const CORPUS_ROWS: usize = 84;
const COLUMNS: [&str; 7] = [
    "checks", "prewrite", "analyse", "move1", "move2", "delete", "realign",
];

fn h(text: &str) -> String {
    sha16(text.as_bytes())
}

#[test]
fn the_write_path_matches_the_jvm_over_sampled_plans() {
    let mut text = String::new();
    flate2::read::GzDecoder::new(CORPUS_GZ)
        .read_to_string(&mut text)
        .expect("the corpus is gzipped UTF-8");
    let mut rows = 0;
    let mut failures = Vec::new();
    for line in text
        .lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
    {
        let cols: Vec<&str> = line.split('\t').collect();
        assert_eq!(cols.len(), 9, "{}", cols[0]);
        rows += 1;
        let request = decode_request(cols[1]);
        let actual = row(&request);
        for (index, name) in COLUMNS.iter().enumerate() {
            let expected = cols[index + 2];
            if actual[index] != expected {
                failures.push(format!(
                    "{} {name}\n  rust:   {}\n  kotlin: {expected}",
                    cols[0], actual[index]
                ));
            }
        }
    }
    assert_eq!(rows, CORPUS_ROWS);
    assert!(
        failures.is_empty(),
        "{} differences over {} rows:\n{}",
        failures.len(),
        rows,
        failures.join("\n")
    );
}

/// The corpus exercises what it is meant to: suggestions, move and delete violations, rebuilt
/// proposals and none, so a renderer that silently wrote nothing could not pass.
#[test]
fn the_write_path_corpus_covers_each_result() {
    let mut text = String::new();
    flate2::read::GzDecoder::new(CORPUS_GZ)
        .read_to_string(&mut text)
        .unwrap();
    let rows: Vec<Vec<&str>> = text
        .lines()
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(|l| l.split('\t').collect())
        .collect();
    let count = |pred: &dyn Fn(&Vec<&str>) -> bool| rows.iter().filter(|r| pred(r)).count();
    let part = |cell: &str, index: usize| cell.split('|').nth(index).is_some_and(|p| !p.is_empty());
    assert!(
        count(&|r| r[3].contains(":INFO:")) > 0,
        "an info pre-write check"
    );
    assert!(count(&|r| !r[4].is_empty()) > 0, "suggestions");
    assert!(
        count(&|r| part(r[5], 3) || part(r[6], 3)) > 0,
        "move violations"
    );
    assert!(count(&|r| part(r[7], 2)) > 0, "delete violations");
    assert!(
        count(&|r| r[8].starts_with("REBUILT")) > 0,
        "rebuilt proposals"
    );
    assert!(count(&|r| r[8].starts_with("NONE")) > 0, "no proposal");
}

fn row(request: &PlanRequest) -> Vec<String> {
    let default = request
        .volume_ceiling
        .is_none()
        .then(|| plan_request_validator::default_ceiling(request))
        .flatten();
    let spec = match plan_request_validator::validate(&PlanRequest {
        volume_ceiling: request.volume_ceiling.or(default),
        ..request.clone()
    }) {
        PlanValidation::Ok { spec } => spec,
        _ => panic!("the exporter wrote only valid plans"),
    };
    let plan = runningcoach_domain::plan_generator::generate(&spec).unwrap();
    let today = request.today;
    let analysed = analysed(&plan);
    let mut workouts: Vec<_> = analysed.workouts.iter().collect();
    workouts.sort_by_key(|w| (w.date, w.workout.id));
    let n = workouts.len();
    let (first, second, third) = (
        workouts[n / 3],
        workouts[n / 2],
        workouts[(n / 3 + 1).min(n - 1)],
    );
    let checks = rules_engine::plan_checks_generated(&plan, today)
        .iter()
        .map(|c| {
            format!(
                "{}:{}:{}",
                c.rule.id(),
                h(&c.name),
                c.finding.as_ref().map_or("-", |f| f.fingerprint.as_str())
            )
        })
        .collect::<Vec<_>>()
        .join(";");
    let pre_write = report(&PlanVerifier::pre_write_generated(&plan, today));
    let suggestions = rules_engine::analyse(&analysis_input(&plan, today))
        .iter()
        .map(suggestion)
        .collect::<Vec<_>>()
        .join(";");
    let move1 = attempt(|| {
        render_move(&move_check::check(&move_input(
            &plan,
            &analysed,
            first.workout.id,
            first.date + Days::new(1),
            today,
        )))
    });
    let move2 = attempt(|| {
        render_move(&move_check::check(&move_input(
            &plan,
            &analysed,
            second.workout.id,
            second.date - Days::new(2),
            today,
        )))
    });
    let spec = &plan.spec;
    let delete = attempt(|| {
        render_delete(&delete_check::check(&DeleteCheckInput {
            plan: analysed.clone(),
            workout_id: third.workout.id,
            today,
            completed_run_today: false,
            race_date: spec.race_date(),
            intent: plan.intent.clone(),
            external: false,
            runs_per_week: spec.runs_per_week,
            effective_ceiling: Some(spec.volume_ceiling),
            basis: spec.basis.clone(),
        }))
    });
    let realign = attempt(|| realign(&plan, request));
    vec![
        checks,
        pre_write,
        suggestions,
        move1,
        move2,
        delete,
        realign,
    ]
}

fn analysed(plan: &GeneratedPlan) -> AnalysedPlan {
    let spec = &plan.spec;
    let written = plan.written();
    workout_classifier::classify(
        &plan.preview_folder(),
        &written,
        &spec.method,
        spec.race_date(),
        &workout_classifier::labelled_paces(&written),
        Some(spec.start_date),
        false,
        spec.distance_unit,
        false,
    )
}

/// Kotlin's `AnalysisInput` with its defaults for every field the exporter leaves out.
fn analysis_input(plan: &GeneratedPlan, today: NaiveDate) -> AnalysisInput {
    let spec = &plan.spec;
    AnalysisInput {
        today,
        plan: Some(analysed(plan)),
        method_known: true,
        runs_per_week: spec.runs_per_week,
        volume_ceiling: Some(spec.volume_ceiling),
        activities: vec![],
        activities_from: today,
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date: spec.race_date(),
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis: spec.basis.clone(),
        plan_basis: Some(spec.basis.clone()),
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: None,
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: plan.intent.clone(),
        revisable: Revisable::NotBuiltHere,
        realign_input: None,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: Default::default(),
        chains_per_run: false,
        race_days: Default::default(),
    }
}

fn move_input(
    plan: &GeneratedPlan,
    analysed: &AnalysedPlan,
    source: i64,
    destination: NaiveDate,
    today: NaiveDate,
) -> MoveCheckInput {
    let spec = &plan.spec;
    MoveCheckInput {
        plan: analysed.clone(),
        source_workout_id: source,
        destination,
        today,
        time_zone_valid: true,
        completed_run_today: false,
        calendar_spans: vec![],
        race_events: vec![],
        race_date: spec.race_date(),
        intent: plan.intent.clone(),
        external: false,
        runs_per_week: spec.runs_per_week,
        effective_ceiling: Some(spec.volume_ceiling),
        basis: spec.basis.clone(),
    }
}

/// The exporter's `realign`: judged 25 days after the start, 5 mi every day from six weeks before
/// it but for a 10-day layoff ending two days before.
fn realign(plan: &GeneratedPlan, request: &PlanRequest) -> String {
    let spec = &plan.spec;
    if !matches!(
        plan.intent.plan_type,
        PlanType::Race | PlanType::Base | PlanType::Maintenance
    ) {
        return "-".into();
    }
    let day = spec.start_date + Days::new(25);
    let from = spec.start_date - Days::new(42);
    let layoff = (day - Days::new(12))..=(day - Days::new(3));
    let history: Vec<RunActivity> = from
        .iter_days()
        .take_while(|d| *d < day)
        .filter(|d| !layoff.contains(d))
        .map(|d| RunActivity {
            id: format!("a{d}"),
            start_date_local: d.and_time(NaiveTime::from_hms_opt(7, 0, 0).unwrap()),
            r#type: Some("Run".into()),
            distance_m: Some(5.0 * METERS_PER_MILE),
            moving_time_sec: Some(2700),
            elapsed_time_sec: Some(2700),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        })
        .collect();
    let record = dto_mapping::plan_record(plan, 900, "o1", "o1", None);
    let Some(realign_input) = plan_record_analysis::realign_input(&record).unwrap() else {
        return "NO_INPUT".into();
    };
    let input = AnalysisInput {
        today: day,
        activities: history,
        activities_from: from,
        goal_time_sec: request.goal_time_sec,
        anchor: Some(AnchorCandidate {
            source: AnchorSource::Manual,
            date: day - Days::new(10),
            distance_m: 5000.0,
            time_sec: 1500.0,
            activity_id: None,
        }),
        revisable: Revisable::Yes,
        realign_input: Some(realign_input),
        ..analysis_input(plan, day)
    };
    let p = Realigner::propose(&input, None, None, false, None);
    let realigned = match &p.realigned {
        Some(RealignedPlan::Rebuilt { plan }) => format!(
            "REBUILT:{}",
            h(&plan
                .workouts
                .iter()
                .map(|w| format!("{}|{}|{}", w.date, w.name, bits(w.volume)))
                .collect::<Vec<_>>()
                .join(";"))
        ),
        Some(RealignedPlan::Shifted { plan }) => format!(
            "SHIFTED:{}",
            h(&plan
                .workouts
                .iter()
                .map(|w| format!(
                    "{}|{}|{}|{}",
                    w.workout.id,
                    w.date,
                    w.workout.name,
                    bits(w.volume)
                ))
                .collect::<Vec<_>>()
                .join(";"))
        ),
        None => "NONE".into(),
    };
    let option = |o: &RealignOption| match o {
        RealignOption::ShiftLater => "SHIFT_LATER",
        RealignOption::Rebuild => "REBUILD",
    };
    [
        realigned,
        p.diff
            .iter()
            .map(|d| {
                h(&format!(
                    "{}\u{1}{}\u{1}{}",
                    d.label,
                    d.now,
                    d.proposed.as_deref().unwrap_or("-")
                ))
            })
            .collect::<Vec<_>>()
            .join(","),
        p.failing_checks.join(","),
        p.options.iter().map(option).collect::<Vec<_>>().join(","),
        p.option.as_ref().map_or("-", option).to_string(),
        opt_date(p.race_date),
        p.notes.iter().map(|n| h(n)).collect::<Vec<_>>().join(","),
        p.goal.as_ref().map_or("-".into(), |g| {
            format!(
                "{}:{}:{}:{}",
                g.goal_sec, g.from.layoff_start, g.from.goal_sec, g.from.layoff_last
            )
        }),
        p.layoff
            .as_ref()
            .map_or("-".into(), |l| format!("{}:{}", l.first, l.last)),
        p.basis.current_volume.map_or("-".into(), bits),
        p.limited_spans
            .iter()
            .map(|(s, cap)| {
                format!(
                    "{}:{}:{}",
                    s.first,
                    s.last,
                    cap.map_or("-".into(), |c| c.to_string())
                )
            })
            .collect::<Vec<_>>()
            .join(","),
        p.encodable.to_string(),
        p.too_hard.to_string(),
    ]
    .join("|")
}

fn opt_date(date: Option<NaiveDate>) -> String {
    date.map_or("-".into(), |d| d.to_string())
}

fn status(status: CheckStatus) -> &'static str {
    match status {
        CheckStatus::Pass => "PASS",
        CheckStatus::Fail => "FAIL",
        CheckStatus::Skipped => "SKIPPED",
        CheckStatus::Info => "INFO",
    }
}

fn report(report: &VerificationReport) -> String {
    report
        .checks
        .iter()
        .map(|c| format!("{}:{}:{}", c.name, status(c.status), h(&c.detail)))
        .collect::<Vec<_>>()
        .join(";")
}

fn kind(kind: WorkoutKind) -> &'static str {
    match kind {
        WorkoutKind::Easy => "EASY",
        WorkoutKind::Long => "LONG",
        WorkoutKind::Quality => "QUALITY",
        WorkoutKind::Race => "RACE",
    }
}

fn suggestion(s: &Suggestion) -> String {
    [
        s.rule_id.clone(),
        s.target_workout_id.map_or("-".into(), |id| id.to_string()),
        opt_date(s.target_date),
        s.writable.to_string(),
        s.fingerprint.clone(),
        s.after_volume.map_or("-".into(), bits),
        s.target_kind.map_or("-", kind).to_string(),
        h(&[
            s.reason.as_str(),
            s.citation.as_str(),
            s.current_value.as_deref().unwrap_or("-"),
            s.proposed_value.as_deref().unwrap_or("-"),
            s.group_id.as_deref().unwrap_or("-"),
        ]
        .join("\u{1}")),
    ]
    .join(",")
}

fn violation(v: &MoveViolation) -> String {
    [
        h(&v.label),
        h(&v.reason),
        opt_date(v.week_monday),
        v.workout_ids
            .iter()
            .map(|id| id.to_string())
            .collect::<Vec<_>>()
            .join(","),
        v.targets
            .iter()
            .map(|(id, date)| format!("{id}@{date}"))
            .collect::<Vec<_>>()
            .join(","),
        h(&v.problem),
    ]
    .join(":")
}

fn render_move(r: &MoveCheckResult) -> String {
    [
        if r.resulting_plan.is_none() { "N" } else { "Y" }.to_string(),
        r.changes
            .iter()
            .map(|c| {
                format!(
                    "{}>{}@{}>{}:{}",
                    c.workout_id,
                    c.receiving_workout_id,
                    c.from,
                    c.to,
                    h(&c.title)
                )
            })
            .collect::<Vec<_>>()
            .join(";"),
        r.hard_blocks
            .iter()
            .map(|b| h(b))
            .collect::<Vec<_>>()
            .join(";"),
        r.violations
            .iter()
            .map(violation)
            .collect::<Vec<_>>()
            .join(";"),
        r.week_volumes
            .iter()
            .map(|w| format!("{}:{}:{}", w.monday, bits(w.before), bits(w.after)))
            .collect::<Vec<_>>()
            .join(";"),
    ]
    .join("|")
}

fn render_delete(r: &DeleteCheckResult) -> String {
    [
        r.hard_blocks
            .iter()
            .map(|b| h(b))
            .collect::<Vec<_>>()
            .join(";"),
        r.week_volume.as_ref().map_or("-".into(), |w| {
            format!("{}:{}:{}", w.monday, bits(w.before), bits(w.after))
        }),
        r.violations
            .iter()
            .map(violation)
            .collect::<Vec<_>>()
            .join(";"),
        match r.volume_unit {
            VolumeUnit::DistanceM => "DISTANCE_M",
            VolumeUnit::TimeSec => "TIME_SEC",
        }
        .to_string(),
    ]
    .join("|")
}

/// `block`'s text, or `THROWS` when it panics, as the exporter writes for a JVM throw.
fn attempt(block: impl FnOnce() -> String) -> String {
    catch_unwind(AssertUnwindSafe(block)).unwrap_or_else(|_| "THROWS".into())
}
