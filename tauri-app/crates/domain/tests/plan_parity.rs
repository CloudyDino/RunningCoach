//! Kotlin/JVM golden parity for the PlanGrid corpus plus the extra goal, availability, history and
//! validation cases (review D2).
//!
//! Each row carries the full request the oracle validated, encoded field by field, so this test
//! decodes it rather than rebuilding the Kotlin fixtures. Regenerate the corpus with
//! `scripts/parity/regenerate-plan-fixtures.sh`.

use std::collections::{BTreeMap, BTreeSet, HashMap};
use std::io::Read;

use chrono::NaiveDate;
use runningcoach_domain::anchor::{AnchorCandidate, AnchorSource};
use runningcoach_domain::availability::{Availability, DayAvailability};
use runningcoach_domain::date_stretch::DateStretch;
use runningcoach_domain::plan_availability::PlanAvailability;
use runningcoach_domain::plan_generator::{DayNum, GeneratedPlan};
use runningcoach_domain::plan_goal::{PlanGoalInput, RecoveryRace};
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::plan_request_validator::{self, PlanValidation};
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::planned_week::PlanPhaseName;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::run_spike_guard::RunVolume;
use runningcoach_domain::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use runningcoach_domain::workout_model::{DistanceUnit, StepNode};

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

/// The exporter's `encodeRequest`: every `PlanRequest` field, `|`-separated.
fn decode_request(text: &str) -> PlanRequest {
    let f: Vec<_> = text.split('|').collect();
    assert_eq!(f.len(), 17, "request {text}");
    let method = match f[1] {
        "DANIELS" => TrainingMethod::Daniels(DanielsMethod::default()),
        "SINGLES" => TrainingMethod::Singles(SinglesMethod::default()),
        other => panic!("unknown method {other}"),
    };
    let anchor = opt(f[2]).map(|a| {
        let a: Vec<_> = a.split(',').collect();
        AnchorCandidate {
            source: match a[0] {
                "RACE" => AnchorSource::Race,
                "HARD_EFFORT" => AnchorSource::HardEffort,
                "MANUAL" => AnchorSource::Manual,
                "EASY_RUNS" => AnchorSource::EasyRuns,
                other => panic!("unknown anchor source {other}"),
            },
            date: parse_date(a[1]),
            distance_m: from_bits(a[2]),
            time_sec: from_bits(a[3]),
            activity_id: opt(a[4]).map(base64_url_decode),
        }
    });
    let goal_fields: Vec<_> = f[3].split(',').collect();
    let goal = match goal_fields[0] {
        "RACE" => PlanGoalInput::Race {
            date: opt(goal_fields[1]).map(parse_date),
            distance_m: from_bits(goal_fields[2]),
        },
        "BASE" => PlanGoalInput::Base {
            weeks: goal_fields[1].parse().unwrap(),
        },
        "MAINTENANCE" => PlanGoalInput::Maintenance,
        "POST_RACE" => PlanGoalInput::PostRace {
            race: opt(goal_fields[1]).map(|r| {
                let (date, distance) = r.split_once(':').unwrap();
                RecoveryRace {
                    race_date: parse_date(date),
                    race_distance_m: from_bits(distance),
                }
            }),
            v_race: opt(goal_fields[2]).map(from_bits),
        },
        other => panic!("unknown goal {other}"),
    };
    let mut request = PlanRequest::new(
        base64_url_decode(f[0]),
        method,
        anchor,
        goal,
        opt(f[4]).map(parse_date),
        f[5].parse().unwrap(),
        list(f[6]).map(weekday).collect::<BTreeSet<_>>(),
        weekday(f[7]),
        opt(f[8]).map(from_bits),
        parse_date(f[9]),
    );
    let basis: Vec<_> = f[10].split(',').collect();
    request.basis = ProgressionBasis {
        current_volume: opt(basis[0]).map(from_bits),
        recent_longest_run: opt(basis[1]).map(from_bits),
        current_volume_edited: basis[2] == "true",
        peak_week: opt(basis[3]).map(from_bits),
        recent_runs: list(basis[4])
            .map(|run| {
                let (date, volume) = run.split_once(':').unwrap();
                RunVolume {
                    date: parse_date(date),
                    volume: from_bits(volume),
                }
            })
            .collect(),
    };
    request.goal_time_sec = opt(f[11]).map(|v| v.parse().unwrap());
    request.down_week_every = opt(f[12]).map(|v| v.parse().unwrap());
    let availability: Vec<_> = f[13].split(',').collect();
    request.availability = PlanAvailability {
        days: list(availability[0])
            .map(|day| {
                let d: Vec<_> = day.split(':').collect();
                (
                    parse_date(d[0]),
                    DayAvailability {
                        availability: match d[1] {
                            "NORMAL" => Availability::Normal,
                            "LIMITED" => Availability::Limited,
                            "UNAVAILABLE" => Availability::Unavailable,
                            other => panic!("unknown availability {other}"),
                        },
                        cap_sec: opt(d[2]).map(|v| v.parse().unwrap()),
                    },
                )
            })
            .collect::<HashMap<_, _>>(),
        earlier_stretches: list(availability[1])
            .map(|s| {
                let (first, last) = s.split_once(':').unwrap();
                DateStretch {
                    first: parse_date(first),
                    last: parse_date(last),
                }
            })
            .collect(),
        earlier_v_pre: list(availability[2])
            .map(|v| {
                let (date, value) = v.split_once(':').unwrap();
                (parse_date(date), from_bits(value))
            })
            .collect(),
    };
    request.limited_weekdays = list(f[14])
        .map(|entry| {
            let (day, cap) = entry.split_once(':').unwrap();
            (weekday(day), opt(cap).map(|v| v.parse().unwrap()))
        })
        .collect::<BTreeMap<_, _>>();
    request.distance_unit = match f[15] {
        "MI" => DistanceUnit::MI,
        "KM" => DistanceUnit::KM,
        other => panic!("unknown unit {other}"),
    };
    request.anchor_projected = f[16] == "true";
    request
}

fn opt(value: &str) -> Option<&str> {
    (value != "-").then_some(value)
}

fn list(value: &str) -> impl Iterator<Item = &str> {
    value.split(';').filter(|v| !v.is_empty())
}

fn parse_date(value: &str) -> NaiveDate {
    NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
}

/// A Kotlin `DayOfWeek` name as its ordinal, Monday = 0.
fn weekday(name: &str) -> DayNum {
    [
        "MONDAY",
        "TUESDAY",
        "WEDNESDAY",
        "THURSDAY",
        "FRIDAY",
        "SATURDAY",
        "SUNDAY",
    ]
    .iter()
    .position(|d| *d == name)
    .unwrap_or_else(|| panic!("unknown weekday {name}")) as DayNum
}

fn base64_url_decode(value: &str) -> String {
    const ALPHABET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut bytes = Vec::new();
    let (mut acc, mut n) = (0u32, 0);
    for c in value.bytes() {
        acc = (acc << 6) | ALPHABET.iter().position(|a| *a == c).unwrap() as u32;
        n += 6;
        if n >= 8 {
            n -= 8;
            bytes.push((acc >> n) as u8);
            acc &= (1 << n) - 1;
        }
    }
    String::from_utf8(bytes).unwrap()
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

fn from_bits(value: &str) -> f64 {
    f64::from_bits(u64::from_str_radix(value, 16).unwrap())
}
fn bits(value: f64) -> String {
    format!("{:016x}", value.to_bits())
}
fn sha16(input: &[u8]) -> String {
    sha256(input)[..16].to_string()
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
