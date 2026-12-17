//! Kotlin/JVM golden parity for the complete PlanGrid corpus.
//!
//! Regenerate the 2,700-case corpus with:
//! `scripts/parity/regenerate-plan-fixtures.sh`

use std::collections::BTreeSet;

use chrono::{Datelike, Duration, NaiveDate, Weekday};
use runningcoach_domain::anchor::{AnchorCandidate, AnchorSource};
use runningcoach_domain::constants::FIVE_K_M;
use runningcoach_domain::plan_generator::GeneratedPlan;
use runningcoach_domain::plan_goal::PlanGoalInput;
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::{self, PlanValidation};
use runningcoach_domain::planned_week::PlanPhaseName;
use runningcoach_domain::progression_rule::{self, ProgressionBasis};
use runningcoach_domain::run_spike_guard::RunVolume;
use runningcoach_domain::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use runningcoach_domain::vdot;
use runningcoach_domain::workout_model::{DistanceUnit, StepNode};

const PLAN_CORPUS: &str = include_str!("fixtures/parity/plan-corpus.tsv");

#[test]
fn generated_plans_match_complete_kotlin_plan_grid() {
    let mut checked = 0;
    let mut failures = Vec::new();
    for (line_index, line) in PLAN_CORPUS.lines().enumerate() {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let cols: Vec<_> = line.split('\t').collect();
        assert_eq!(
            cols.len(),
            17,
            "line {} has {} columns",
            line_index + 1,
            cols.len()
        );
        let context = format!("line {} {}", line_index + 1, cols[0]);
        let (request, default) = request_from(&cols);
        let validation = plan_request_validator::validate(&PlanRequest {
            volume_ceiling: request.volume_ceiling.or(default),
            ..request
        });
        match (cols[11], validation) {
            ("INVALID", PlanValidation::Ok { .. }) => {
                failures.push(format!("{context}: expected NotOk, got PlanValidation::Ok"))
            }
            ("INVALID", _) => {}
            ("PLAN", PlanValidation::Ok { spec }) => {
                let plan = runningcoach_domain::plan_generator::generate(&spec).unwrap();
                compare_opt_bits(
                    &mut failures,
                    default,
                    cols[12],
                    &context,
                    "default ceiling",
                );
                compare_blob(
                    &mut failures,
                    &context,
                    "workouts",
                    &workouts(&plan),
                    cols[13],
                );
                compare_blob(&mut failures, &context, "weeks", &weeks(&plan), cols[14]);
                compare_equal(&mut failures, &context, "intent", &intent(&plan), cols[15]);
                compare_opt_bits(
                    &mut failures,
                    plan.longest_week1_run,
                    cols[16],
                    &context,
                    "longest week 1 run",
                );
            }
            ("PLAN", other) => panic!("{context}: expected plan, got {other:?}"),
            (status, _) => panic!("{context}: unknown status {status}"),
        }
        checked += 1;
    }
    assert_eq!(checked, 2_700, "PlanGrid corpus changed size");
    assert!(
        failures.is_empty(),
        "{} field mismatches; first 20:\n{}",
        failures.len(),
        failures.into_iter().take(20).collect::<Vec<_>>().join("\n")
    );
}

fn request_from(cols: &[&str]) -> (PlanRequest, Option<f64>) {
    let vdot_value = from_bits(cols[7]);
    let miles = from_bits(cols[5]);
    let method = match cols[1] {
        "DANIELS" => TrainingMethod::Daniels(DanielsMethod::default()),
        "SINGLES" => TrainingMethod::Singles(SinglesMethod::default()),
        other => panic!("unknown method {other}"),
    };
    let mile = progression_rule::per_session_step(
        method.volume_unit(),
        method.bands(vdot_value).unwrap().e.fast_sec_per_mi.into(),
    );
    let current = miles * mile;
    let longest = miles * 0.30 * mile;
    let explicit_ceiling = match cols[6] {
        "BLANK" => None,
        "TIMES_1_3" => Some(1.3 * current),
        "SIXTY" => Some(60.0 * mile),
        other => panic!("unknown ceiling {other}"),
    };
    let start = date(2027, 3, 8);
    let weeks: i32 = cols[4].parse().unwrap();
    let race_date = saturday_on_or_after(start + Duration::weeks((weeks - 1) as i64));
    let recent_date = date(2027, 2, 28);
    let anchor = AnchorCandidate {
        source: AnchorSource::Manual,
        date: date(2027, 2, 21),
        distance_m: FIVE_K_M,
        time_sec: vdot::race_time_sec(vdot_value, FIVE_K_M).unwrap(),
        activity_id: None,
    };
    let mut request = PlanRequest::new(
        "Test Runner plan".to_string(),
        method,
        Some(anchor),
        PlanGoalInput::Race {
            date: Some(race_date),
            distance_m: from_bits(cols[2]),
        },
        None,
        cols[3].parse().unwrap(),
        BTreeSet::new(),
        6,
        explicit_ceiling,
        date(2027, 3, 3),
    );
    request.down_week_every = (cols[9] == "true").then_some(4);
    request.distance_unit = match cols[8] {
        "MI" => DistanceUnit::MI,
        "KM" => DistanceUnit::KM,
        other => panic!("unknown unit {other}"),
    };
    request.basis = ProgressionBasis {
        current_volume: Some(current),
        recent_longest_run: Some(longest),
        current_volume_edited: false,
        peak_week: (cols[10] == "true").then_some(current * 1.1),
        recent_runs: vec![RunVolume {
            date: recent_date,
            volume: longest,
        }],
    };
    let default = (cols[6] == "BLANK").then(|| {
        plan_request_validator::default_ceiling(&request).expect("PlanGrid default ceiling")
    });
    (request, default)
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
                sha256(w.name.as_bytes()),
                sha256(w.description.as_bytes()),
                sha256(canonical_steps(&w.steps).as_bytes()),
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
        format!("{:?}", i.plan_type).to_uppercase(),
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

fn from_bits(value: &str) -> f64 {
    f64::from_bits(u64::from_str_radix(value, 16).unwrap())
}
fn bits(value: f64) -> String {
    format!("{:016x}", value.to_bits())
}
fn date(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).unwrap()
}
fn saturday_on_or_after(d: NaiveDate) -> NaiveDate {
    d + Duration::days(
        (Weekday::Sat.num_days_from_monday() as i64 - d.weekday().num_days_from_monday() as i64)
            .rem_euclid(7),
    )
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
    let mut data = input.to_vec();
    data.push(0x80);
    while data.len() % 64 != 56 {
        data.push(0);
    }
    data.extend_from_slice(&(input.len() as u64).wrapping_mul(8).to_be_bytes());
    let mut state = [
        0x6a09e667u32,
        0xbb67ae85,
        0x3c6ef372,
        0xa54ff53a,
        0x510e527f,
        0x9b05688c,
        0x1f83d9ab,
        0x5be0cd19,
    ];
    for block in data.as_chunks::<64>().0 {
        let mut w = [0u32; 64];
        for (i, word) in block.as_chunks::<4>().0.iter().enumerate() {
            w[i] = u32::from_be_bytes(*word);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = state;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        for (s, v) in state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *s = s.wrapping_add(v);
        }
    }
    state.iter().map(|v| format!("{v:08x}")).collect()
}
