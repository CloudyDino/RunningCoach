//! The plan corpus's request codec and hashing helpers, shared by the parity tests that read
//! exporter rows (`plan_parity` here, `write_path_parity` in the app crate).
#![allow(dead_code)]

use std::collections::{BTreeMap, BTreeSet, HashMap};

use chrono::NaiveDate;
use runningcoach_domain::anchor::{AnchorCandidate, AnchorSource};
use runningcoach_domain::availability::{Availability, DayAvailability};
use runningcoach_domain::date_stretch::DateStretch;
use runningcoach_domain::plan_availability::PlanAvailability;
use runningcoach_domain::plan_generator::DayNum;
use runningcoach_domain::plan_goal::{PlanGoalInput, RecoveryRace};
use runningcoach_domain::plan_request::PlanRequest;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::run_spike_guard::RunVolume;
use runningcoach_domain::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use runningcoach_domain::workout_model::DistanceUnit;

/// The exporter's `encodeRequest`: every `PlanRequest` field, `|`-separated.
pub fn decode_request(text: &str) -> PlanRequest {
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

pub fn opt(value: &str) -> Option<&str> {
    (value != "-").then_some(value)
}

pub fn list(value: &str) -> impl Iterator<Item = &str> {
    value.split(';').filter(|v| !v.is_empty())
}

pub fn parse_date(value: &str) -> NaiveDate {
    NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
}

/// A Kotlin `DayOfWeek` name as its ordinal, Monday = 0.
pub fn weekday(name: &str) -> DayNum {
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

pub fn base64_url_decode(value: &str) -> String {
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

pub fn from_bits(value: &str) -> f64 {
    f64::from_bits(u64::from_str_radix(value, 16).unwrap())
}
pub fn bits(value: f64) -> String {
    format!("{:016x}", value.to_bits())
}
pub fn sha16(input: &[u8]) -> String {
    sha256(input)[..16].to_string()
}

pub fn sha256(input: &[u8]) -> String {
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
