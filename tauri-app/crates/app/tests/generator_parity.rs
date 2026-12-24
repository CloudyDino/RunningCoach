use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;
use runningcoach_app::generator::defaults;
use runningcoach_app::generator::request;
use runningcoach_app::generator::state::{GeneratorState, LoadedInputs};
use runningcoach_domain::anchor::{self, AnchorCandidate, AnchorSource};
use runningcoach_domain::availability::{Availability, DayAvailability};
use runningcoach_domain::constants::{FIVE_K_M, METERS_PER_MILE};
use runningcoach_domain::plan_request_validator;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::recent_run_pattern::RunPattern;
use runningcoach_domain::training_method::MethodId;
use runningcoach_domain::workout_model::DistanceUnit;

const FIXTURE: &str = include_str!("fixtures/generator/generator-corpus.tsv");
const SOURCE: &str = include_str!("fixtures/generator/.source-revision");

fn date(value: &str) -> NaiveDate {
    NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
}

fn loaded() -> LoadedInputs {
    let basis = ProgressionBasis {
        current_volume: Some(20.0 * METERS_PER_MILE),
        recent_longest_run: Some(5.0 * METERS_PER_MILE),
        ..Default::default()
    };
    LoadedInputs {
        today: Some(date("2026-12-09")),
        distance_basis: Some(basis.clone()),
        time_basis: Some(basis),
        pattern: Some(RunPattern {
            runs_per_week: 4,
            run_days: BTreeSet::from([0, 2, 4, 6]),
            long_run_day: 6,
        }),
        weekdays: Some(BTreeMap::from([
            (0, DayAvailability::NORMAL),
            (
                1,
                DayAvailability {
                    availability: Availability::Unavailable,
                    cap_sec: None,
                },
            ),
            (2, DayAvailability::NORMAL),
            (
                3,
                DayAvailability {
                    availability: Availability::Limited,
                    cap_sec: Some(2_700),
                },
            ),
            (4, DayAvailability::NORMAL),
            (5, DayAvailability::NORMAL),
            (6, DayAvailability::NORMAL),
        ])),
        taken_names: BTreeSet::from(["5K · Dec 2026".to_string()]),
        ..Default::default()
    }
}

fn fixture_rows() -> BTreeMap<(String, String), String> {
    FIXTURE
        .lines()
        .filter(|line| !line.starts_with('#'))
        .map(|line| {
            let fields = line.split('\t').collect::<Vec<_>>();
            (
                (fields[0].to_string(), fields[1].to_string()),
                fields[2].to_string(),
            )
        })
        .collect()
}

fn day_name(day: u32) -> &'static str {
    [
        "MONDAY",
        "TUESDAY",
        "WEDNESDAY",
        "THURSDAY",
        "FRIDAY",
        "SATURDAY",
        "SUNDAY",
    ][day as usize]
}

fn prefill_name(value: runningcoach_app::generator::state::Prefill) -> &'static str {
    use runningcoach_app::generator::state::Prefill;
    match value {
        Prefill::RunPattern => "RUN_PATTERN",
        Prefill::PlanType => "PLAN_TYPE",
        Prefill::DownWeeks => "DOWN_WEEKS",
        Prefill::RaceDistance => "RACE_DISTANCE",
        Prefill::RaceDate => "RACE_DATE",
        Prefill::Name => "NAME",
        Prefill::Goal => "GOAL",
    }
}

fn assert_row(rows: &BTreeMap<(String, String), String>, kind: &str, case: &str, value: String) {
    assert_eq!(
        rows.get(&(kind.to_string(), case.to_string()))
            .map(String::as_str),
        Some(value.as_str()),
        "{kind}/{case}"
    );
}

#[test]
fn generator_defaults_and_request_match_kotlin_fixtures() {
    let rows = fixture_rows();
    let inputs = loaded();
    let state = defaults::apply(GeneratorState::default(), &inputs);
    assert_row(
        &rows,
        "DEFAULT",
        "start",
        state.draft.start_date.unwrap().to_string(),
    );
    assert_row(
        &rows,
        "DEFAULT",
        "runs",
        state.draft.runs_per_week.to_string(),
    );
    assert_row(
        &rows,
        "DEFAULT",
        "unavailable",
        state
            .draft
            .unavailable_days
            .iter()
            .map(|day| day_name(*day))
            .collect::<Vec<_>>()
            .join(","),
    );
    assert_row(
        &rows,
        "DEFAULT",
        "longDay",
        day_name(state.draft.long_run_day).to_string(),
    );
    assert_row(
        &rows,
        "DEFAULT",
        "limited",
        state.limited_weekdays[&3].unwrap().to_string(),
    );
    assert_row(&rows, "DEFAULT", "name", state.draft.name.clone());
    assert_row(
        &rows,
        "DEFAULT",
        "prefill",
        state
            .prefilled
            .iter()
            .map(|value| prefill_name(*value))
            .collect::<Vec<_>>()
            .join(","),
    );

    let mut touched = GeneratorState::default();
    touched.draft.runs_per_week = 3;
    touched.draft.unavailable_days = BTreeSet::from([1, 3]);
    touched.draft.long_run_day = 5;
    touched
        .touched
        .insert(runningcoach_app::generator::state::Prefill::RunPattern);
    let touched = defaults::apply(touched, &inputs);
    assert_row(
        &rows,
        "TOUCHED",
        "runs",
        touched.draft.runs_per_week.to_string(),
    );
    assert_row(
        &rows,
        "TOUCHED",
        "unavailable",
        touched
            .draft
            .unavailable_days
            .iter()
            .map(|day| day_name(*day))
            .collect::<Vec<_>>()
            .join(","),
    );
    assert_row(
        &rows,
        "TOUCHED",
        "longDay",
        day_name(touched.draft.long_run_day).to_string(),
    );

    let mut missing = GeneratorState::default();
    missing.draft.method = MethodId::Daniels;
    missing.draft.start_date = Some(date("2026-12-16"));
    let (_, errors) = request::read(&missing, &inputs);
    assert_row(
        &rows,
        "ERROR",
        "fields",
        errors.keys().cloned().collect::<Vec<_>>().join(","),
    );
}

#[test]
fn generated_plan_matches_kotlin_fixture_bits() {
    let rows = fixture_rows();
    let inputs = loaded();
    let candidate = AnchorCandidate {
        source: AnchorSource::Race,
        date: date("2026-11-18"),
        distance_m: FIVE_K_M,
        time_sec: 1_500.0,
        activity_id: Some("synthetic-race".to_string()),
    };
    let mut form = GeneratorState::default();
    form.draft.method = MethodId::Daniels;
    form.draft.start_date = Some(date("2026-12-14"));
    form.draft.race_date = Some(date("2027-03-21"));
    form.draft.race_distance_m = FIVE_K_M;
    form.draft.distance_unit = DistanceUnit::MI;
    form.selected_anchor = Some(candidate.clone());
    form.base_anchor = Some(candidate);
    form.computed_current_volume = Some(20.0 * METERS_PER_MILE);
    form.computed_recent_longest_run = Some(5.0 * METERS_PER_MILE);
    let form = defaults::apply(form, &inputs);
    let (request, errors) = request::read(&form, &inputs);
    assert!(errors.is_empty(), "{errors:?}");
    let plan = plan_request_validator::plan(&request.expect("request")).expect("plan");
    assert_row(&rows, "READY", "weeks", plan.spec.weeks.to_string());
    assert_row(&rows, "READY", "workouts", plan.workouts.len().to_string());
    assert_row(&rows, "READY", "start", plan.spec.start_date.to_string());
    assert_row(
        &rows,
        "READY",
        "ceiling",
        format!("{:x}", plan.spec.volume_ceiling.to_bits()),
    );
    assert_row(
        &rows,
        "READY",
        "vdot",
        format!(
            "{:x}",
            anchor::anchor_vdot(plan.spec.anchor.as_ref().unwrap()).to_bits()
        ),
    );
    assert_row(&rows, "READY", "name", plan.spec.name);
}

#[test]
fn fixture_pins_the_kotlin_source_tree() {
    assert!(SOURCE.starts_with("e86bb002d90aed53f72c130d7a8ac986c491bde5"));
}
