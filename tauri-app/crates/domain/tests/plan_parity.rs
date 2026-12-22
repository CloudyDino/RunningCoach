//! Kotlin/JVM golden parity for the PlanGrid corpus plus the extra goal, availability, history and
//! validation cases (review D2).
//!
//! Each row carries the full request the oracle validated, encoded field by field, so this test
//! decodes it rather than rebuilding the Kotlin fixtures. Regenerate the corpus with
//! `scripts/parity/regenerate-plan-fixtures.sh`.

use std::collections::BTreeMap;
use std::io::Read;

use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::{self, PlanValidation};
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::planned_week::PlanPhaseName;
use runningcoach_domain::workout_model::{DistanceUnit, StepNode};

#[path = "support/codec.rs"]
mod codec;
use codec::*;

const PLAN_CORPUS_GZ: &[u8] = include_bytes!("fixtures/parity/plan-corpus.tsv.gz");
/// 2,700 PlanGrid cases plus 465 extra ones.
const CORPUS_ROWS: usize = 3_165;

fn corpus() -> String {
    let mut text = String::new();
    flate2::read::GzDecoder::new(PLAN_CORPUS_GZ)
        .read_to_string(&mut text)
        .expect("the plan corpus is gzipped UTF-8");
    text
}

#[test]
fn generated_plans_match_complete_kotlin_plan_grid() {
    let corpus = corpus();
    let mut checked = 0;
    let mut extra = 0;
    let mut covered: BTreeMap<&str, usize> = BTreeMap::new();
    let mut failures = Vec::new();
    for (line_index, line) in corpus.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<_> = line.split('\t').collect();
        assert_eq!(
            cols.len(),
            9,
            "line {} has {} columns",
            line_index + 1,
            cols.len()
        );
        let context = format!("line {} {}", line_index + 1, cols[0]);
        let request = decode_request(cols[1]);
        let default = request
            .volume_ceiling
            .is_none()
            .then(|| plan_request_validator::default_ceiling(&request))
            .flatten();
        compare_opt_bits(&mut failures, default, cols[4], &context, "default ceiling");
        let validation = plan_request_validator::validate(&PlanRequest {
            volume_ceiling: request.volume_ceiling.or(default),
            ..request
        });
        match (cols[2], validation) {
            ("INVALID", PlanValidation::Invalid { errors }) => {
                *covered.entry("invalid").or_default() += 1;
                let actual = errors
                    .iter()
                    .map(|e| format!("{}={}", e.field, base64_url(&e.message)))
                    .collect::<Vec<_>>()
                    .join(";");
                compare_equal(
                    &mut failures,
                    &context,
                    "validation errors",
                    &actual,
                    cols[3],
                );
            }
            ("BLOCKED", PlanValidation::Blocked { message }) => {
                *covered.entry("blocked").or_default() += 1;
                compare_equal(
                    &mut failures,
                    &context,
                    "blocked message",
                    &base64_url(&message),
                    cols[3],
                );
            }
            ("PLAN", PlanValidation::Ok { spec }) => {
                let plan = runningcoach_domain::plan_generator::generate(&spec).unwrap();
                let mut cover = |axis| *covered.entry(axis).or_default() += 1;
                cover(match plan.intent.plan_type {
                    PlanType::Race => "race plan",
                    PlanType::Base => "base plan",
                    PlanType::Maintenance => "maintenance plan",
                    PlanType::PostRace => "post-race plan",
                });
                if !plan.intent.guard_held_weeks.is_empty() {
                    cover("spike guard held a week");
                }
                if !spec.availability.days.is_empty() {
                    cover("dated availability");
                }
                if !spec.limited_weekdays.is_empty() {
                    cover("limited weekday");
                }
                if spec.basis.current_volume_edited {
                    cover("edited current volume");
                }
                if spec.basis.recent_runs.len() > 2 {
                    cover("multi-run history");
                }
                compare_blob(
                    &mut failures,
                    &context,
                    "workouts",
                    &workouts(&plan),
                    cols[5],
                );
                compare_blob(&mut failures, &context, "weeks", &weeks(&plan), cols[6]);
                compare_equal(&mut failures, &context, "intent", &intent(&plan), cols[7]);
                compare_opt_bits(
                    &mut failures,
                    plan.longest_week1_run,
                    cols[8],
                    &context,
                    "longest week 1 run",
                );
            }
            (status, other) => failures.push(format!(
                "{context}: expected {status}, got {}",
                validation_name(&other)
            )),
        }
        checked += 1;
        if cols[0].starts_with("extra/") {
            extra += 1;
        }
    }
    assert_eq!(checked, CORPUS_ROWS, "plan corpus changed size");
    assert_eq!(checked - extra, 2_700, "PlanGrid changed size");
    eprintln!("coverage: {covered:?}");
    for axis in [
        "race plan",
        "base plan",
        "maintenance plan",
        "post-race plan",
        "spike guard held a week",
        "dated availability",
        "limited weekday",
        "edited current volume",
        "multi-run history",
        "invalid",
        "blocked",
    ] {
        assert!(
            covered.contains_key(axis),
            "the corpus no longer covers {axis}"
        );
    }
    assert!(
        failures.is_empty(),
        "{} field mismatches; first 20:\n{}",
        failures.len(),
        failures.into_iter().take(20).collect::<Vec<_>>().join("\n")
    );
}

fn validation_name(validation: &PlanValidation) -> String {
    match validation {
        PlanValidation::Ok { .. } => "PLAN".into(),
        PlanValidation::Invalid { errors } => format!("INVALID {errors:?}"),
        PlanValidation::Blocked { message } => format!("BLOCKED {message}"),
    }
}

fn workouts(plan: &GeneratedPlan) -> String {
    plan.workouts
        .iter()
        .map(|w| {
            [
                w.day.to_string(),
                w.date.to_string(),
                w.week_index.to_string(),
                kind(w.kind).to_string(),
                bits(w.volume),
                sha16(w.name.as_bytes()),
                sha16(w.description.as_bytes()),
                sha16(canonical_steps(&w.steps).as_bytes()),
            ]
            .join(",")
        })
        .collect::<Vec<_>>()
        .join(";")
}

fn weeks(plan: &GeneratedPlan) -> String {
    plan.weeks
        .iter()
        .map(|w| {
            [
                w.index.to_string(),
                w.full_week
                    .map(|v| v.to_string())
                    .unwrap_or_else(|| "-".into()),
                w.phase.map(phase).unwrap_or("-").to_string(),
                w.down_week.to_string(),
                bits(w.volume),
            ]
            .join(",")
        })
        .collect::<Vec<_>>()
        .join(";")
}

fn intent(plan: &GeneratedPlan) -> String {
    let i = &plan.intent;
    let race = i.race_week.as_ref();
    let sharpener = race
        .and_then(|r| r.sharpener.as_ref())
        .map(|s| {
            [
                s.reps.to_string(),
                s.rep_sec.to_string(),
                s.walk_sec.to_string(),
                bits(s.rep_pace_distance_m),
                s.goal_pace_reps.to_string(),
                s.days_before.start().to_string(),
                s.days_before.end().to_string(),
            ]
            .join(",")
        })
        .unwrap_or_else(|| "-".into());
    let text = [
        match i.plan_type {
            PlanType::Race => "RACE",
            PlanType::Base => "BASE",
            PlanType::Maintenance => "MAINTENANCE",
            PlanType::PostRace => "POST_RACE",
        }
        .to_string(),
        i.taper_weeks
            .map(|v| v.to_string())
            .unwrap_or_else(|| "-".into()),
        race.and_then(|r| r.sessions)
            .map(|v| v.to_string())
            .unwrap_or_else(|| "-".into()),
        race.and_then(|r| r.easy_cuts.as_ref())
            .map(|v| v.iter().map(|x| bits(*x)).collect::<Vec<_>>().join(","))
            .unwrap_or_else(|| "-".into()),
        race.and_then(|r| r.long_run_days_before)
            .map(|v| v.to_string())
            .unwrap_or_else(|| "-".into()),
        sharpener,
        i.down_week_indexes
            .iter()
            .map(ToString::to_string)
            .collect::<Vec<_>>()
            .join(","),
        i.replaced_longest_runs
            .iter()
            .map(|(k, v)| format!("{k}:{}", bits(*v)))
            .collect::<Vec<_>>()
            .join(","),
        i.replaced_volumes
            .iter()
            .map(|(k, v)| format!("{k}:{}", bits(*v)))
            .collect::<Vec<_>>()
            .join(","),
        i.run_caps
            .as_ref()
            .map(|m| {
                m.iter()
                    .map(|(k, v)| format!("{k}:{}", bits(*v)))
                    .collect::<Vec<_>>()
                    .join(",")
            })
            .unwrap_or_else(|| "-".into()),
        i.levels
            .as_ref()
            .map(|l| {
                [
                    bits(l.before_week1),
                    l.weeks
                        .iter()
                        .map(|v| bits(*v))
                        .collect::<Vec<_>>()
                        .join(","),
                    l.lead_in.map(bits).unwrap_or_else(|| "-".into()),
                    l.before_lead_in.map(bits).unwrap_or_else(|| "-".into()),
                ]
                .join(":")
            })
            .unwrap_or_else(|| "-".into()),
        i.built_on
            .map(|v| v.to_string())
            .unwrap_or_else(|| "-".into()),
        i.recovery_from
            .map(|v| v.to_string())
            .unwrap_or_else(|| "-".into()),
        i.recovery_distance_m
            .map(bits)
            .unwrap_or_else(|| "-".into()),
        i.daniels_max_run.map(bits).unwrap_or_else(|| "-".into()),
        i.guard_held_weeks
            .iter()
            .map(ToString::to_string)
            .collect::<Vec<_>>()
            .join(","),
    ]
    .join("|");
    sha256(text.as_bytes())
}

fn canonical_steps(nodes: &[StepNode]) -> String {
    nodes
        .iter()
        .map(|node| match node {
            StepNode::Leaf(s) => [
                "L".to_string(),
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
                "R".to_string(),
                r.reps.to_string(),
                base64_url(&canonical_steps(
                    &r.steps
                        .iter()
                        .cloned()
                        .map(StepNode::Leaf)
                        .collect::<Vec<_>>(),
                )),
            ]
            .join(","),
        })
        .collect::<Vec<_>>()
        .join(";")
}

fn base64_url(value: &str) -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let bytes = value.as_bytes();
    let mut out = String::new();
    for chunk in bytes.chunks(3) {
        let n = match chunk {
            [a] => (*a as u32) << 16,
            [a, b] => ((*a as u32) << 16) | ((*b as u32) << 8),
            [a, b, c] => ((*a as u32) << 16) | ((*b as u32) << 8) | *c as u32,
            _ => unreachable!(),
        };
        out.push(ALPHABET[((n >> 18) & 63) as usize] as char);
        out.push(ALPHABET[((n >> 12) & 63) as usize] as char);
        if chunk.len() > 1 {
            out.push(ALPHABET[((n >> 6) & 63) as usize] as char);
        }
        if chunk.len() > 2 {
            out.push(ALPHABET[(n & 63) as usize] as char);
        }
    }
    out
}

fn kind(value: runningcoach_domain::hard_days::WorkoutKind) -> &'static str {
    match value {
        runningcoach_domain::hard_days::WorkoutKind::Easy => "EASY",
        runningcoach_domain::hard_days::WorkoutKind::Long => "LONG",
        runningcoach_domain::hard_days::WorkoutKind::Quality => "QUALITY",
        runningcoach_domain::hard_days::WorkoutKind::Race => "RACE",
    }
}

fn phase(value: PlanPhaseName) -> &'static str {
    match value {
        PlanPhaseName::Base => "BASE",
        PlanPhaseName::Build => "BUILD",
        PlanPhaseName::Peak => "PEAK",
        PlanPhaseName::Taper => "TAPER",
    }
}

fn compare_opt_bits(
    failures: &mut Vec<String>,
    actual: Option<f64>,
    expected: &str,
    context: &str,
    field: &str,
) {
    match (actual, expected) {
        (None, "-") => {}
        (Some(v), expected) if bits(v) == expected => {}
        (Some(v), expected) => failures.push(format!(
            "{context}: {field} expected {expected}, got {}",
            bits(v)
        )),
        (None, expected) => {
            failures.push(format!("{context}: {field} expected {expected}, got None"))
        }
    }
}

fn compare_equal(
    failures: &mut Vec<String>,
    context: &str,
    field: &str,
    actual: &str,
    expected: &str,
) {
    if actual != expected {
        failures.push(format!(
            "{context}: {field} expected {expected}, got {actual}"
        ));
    }
}

fn compare_blob(
    failures: &mut Vec<String>,
    context: &str,
    field: &str,
    actual: &str,
    expected: &str,
) {
    let actual_rows: Vec<_> = actual.split(';').collect();
    let expected_rows: Vec<_> = expected.split(';').collect();
    if actual_rows.len() != expected_rows.len() {
        failures.push(format!(
            "{context}: {field} count expected {}, got {}",
            expected_rows.len(),
            actual_rows.len()
        ));
        return;
    }
    for (row, (actual_row, expected_row)) in actual_rows.iter().zip(&expected_rows).enumerate() {
        if actual_row == expected_row {
            continue;
        }
        let actual_fields: Vec<_> = actual_row.split(',').collect();
        let expected_fields: Vec<_> = expected_row.split(',').collect();
        let different = actual_fields
            .iter()
            .zip(&expected_fields)
            .position(|(a, e)| a != e);
        failures.push(format!(
            "{context}: {field}[{row}].field[{}] expected {}, got {}",
            different
                .map(|i| i.to_string())
                .unwrap_or_else(|| "count".into()),
            different
                .and_then(|i| expected_fields.get(i))
                .unwrap_or(&"<missing>"),
            different
                .and_then(|i| actual_fields.get(i))
                .unwrap_or(&"<missing>")
        ));
        return;
    }
}
