//! The strict record formats against Kotlin's own output (`scripts/parity/RecordFormatExporter.kt`):
//! every payload Kotlin accepts decodes in Rust and re-encodes to Kotlin's canonical bytes, every
//! one it rejects is rejected, and records built here encode to Kotlin's bytes.

use indexmap::IndexMap;
use runningcoach_data::preference_records::{
    deletion_state, encode_plain, encode_strict, AcceptedDeviationRecord, AppPreferences,
    DeletedWorkoutRecord, MovedEventRecord, PlanRecord, ProgressionBasisRecord,
};
use runningcoach_data::record_formats::{browser, local_file, plan_details, RecordFormatError};

const FIXTURE: &str = include_str!("../../domain/tests/fixtures/parity/record-formats.tsv");

struct Row<'a> {
    name: &'a str,
    kind: &'a str,
    payload: &'a str,
    canonical: Option<&'a str>,
}

fn rows() -> Vec<Row<'static>> {
    FIXTURE
        .lines()
        .filter(|line| !line.starts_with('#') && !line.is_empty())
        .map(|line| {
            let fields: Vec<&str> = line.split('\t').collect();
            assert_eq!(fields.len(), 4, "{line}");
            Row {
                name: fields[0],
                kind: fields[1],
                payload: fields[2],
                canonical: (fields[3] != "-").then_some(fields[3]),
            }
        })
        .collect()
}

fn row(kind: &str, name: &str) -> Row<'static> {
    rows()
        .into_iter()
        .find(|row| row.kind == kind && row.name == name)
        .unwrap_or_else(|| panic!("no {kind} row {name}"))
}

fn owner(payload: &str) -> String {
    serde_json::from_str::<serde_json::Value>(payload)
        .ok()
        .and_then(|tree| tree["ownerAthleteId"].as_str().map(str::to_string))
        .unwrap_or_else(|| "i1".to_string())
}

#[test]
fn every_kotlin_browser_record_reads_and_re_encodes_exactly_as_kotlin_does() {
    let rows: Vec<Row> = rows()
        .into_iter()
        .filter(|row| row.kind == "browser")
        .collect();
    assert_eq!(rows.len(), 11);
    for row in rows {
        let decoded = browser::decode(row.payload, &owner(row.payload));
        match row.canonical {
            None => assert!(decoded.is_err(), "{} should be rejected", row.name),
            Some(canonical) => {
                let preferences = decoded.unwrap_or_else(|error| panic!("{}: {error}", row.name));
                assert_eq!(
                    browser::encode(&preferences).unwrap(),
                    canonical,
                    "{}",
                    row.name
                );
            }
        }
    }
}

#[test]
fn every_kotlin_plan_details_payload_reads_and_re_encodes_exactly_as_kotlin_does() {
    let rows: Vec<Row> = rows()
        .into_iter()
        .filter(|row| row.kind == "details")
        .collect();
    assert_eq!(rows.len(), 12);
    for row in rows {
        let parsed = plan_details::parse(row.payload, 42);
        if row.name == "reject-vdot" {
            // Canonical in form; Kotlin's `PlanDetailsBlock.valid` rejects the anchor's VDOT, which
            // no longer matches its race. That check is app logic over the domain's VDOT.
            assert!(row.canonical.is_none());
            let record = parsed.expect("the payload is canonical in form");
            assert_eq!(plan_details::payload(&record).unwrap(), row.payload);
            continue;
        }
        match row.canonical {
            None => assert!(parsed.is_none(), "{} should be rejected", row.name),
            Some(canonical) => {
                let record = parsed.unwrap_or_else(|| panic!("{} should read", row.name));
                assert_eq!(record.folder_id, 42);
                assert!(record.moved_events.is_empty() && record.deleted_workouts.is_empty());
                assert_eq!(
                    plan_details::payload(&record).unwrap(),
                    canonical,
                    "{}",
                    row.name
                );
            }
        }
    }
}

#[test]
fn a_kotlin_map_out_of_key_order_keeps_its_order() {
    let sorted = row("browser", "sorted-athletes");
    let preferences = browser::decode(sorted.payload, "i9").unwrap();
    let ids: Vec<&String> = preferences.athletes.keys().collect();
    assert_eq!(ids, ["i2", "i9"]);
    assert_eq!(browser::encode(&preferences).unwrap(), sorted.payload);
    let rich = row("browser", "rich");
    let preferences = browser::decode(rich.payload, "i9").unwrap();
    let ids: Vec<&String> = preferences.athletes.keys().collect();
    assert_eq!(ids, ["i9", "i2"]);
}

/// `BrowserRecordStoreTest`'s `preferences` fixture, built here.
fn simple_preferences() -> AppPreferences {
    AppPreferences {
        owner_athlete_id: Some("i1".into()),
        plans: IndexMap::from([(
            "700".to_string(),
            PlanRecord {
                folder_id: 700,
                owner_id: "i1".into(),
                athlete_id: "i2".into(),
                method: "DANIELS".into(),
                moved_events: IndexMap::from([(
                    9,
                    MovedEventRecord {
                        workout_id: 10,
                        athlete_id: "i2".into(),
                    },
                )]),
                moved_workouts: IndexMap::from([(10, "2026-02-01".to_string())]),
                accepted_deviations: vec![AcceptedDeviationRecord {
                    workout_id: 10,
                    date: "2026-02-01".into(),
                    label: "rule".into(),
                    week_monday: None,
                    reason: "reason".into(),
                    targets: IndexMap::new(),
                }],
                deleted_workouts: IndexMap::from([(
                    11,
                    DeletedWorkoutRecord {
                        date: "2026-02-02".into(),
                        athlete_id: "i2".into(),
                        event_id: 12,
                        state: deletion_state::PENDING.into(),
                        accepted: Vec::new(),
                    },
                )]),
                ..PlanRecord::default()
            },
        )]),
        ..AppPreferences::default()
    }
}

fn plan(folder_id: i64) -> PlanRecord {
    PlanRecord {
        folder_id,
        owner_id: "i1".into(),
        athlete_id: "i2".into(),
        method: "DANIELS".into(),
        ..PlanRecord::default()
    }
}

#[test]
fn records_built_in_rust_encode_to_kotlins_bytes() {
    assert_eq!(
        browser::encode(&simple_preferences()).unwrap(),
        row("browser", "simple").payload
    );
    let baseline = row("details", "baseline").payload;
    assert_eq!(plan_details::payload(&plan(42)).unwrap(), baseline);
    // Explicit nulls and defaults, as a baseline v1 reader requires every key.
    assert!(baseline.contains("\"raceDate\":null"));
    assert!(baseline.contains("\"downWeekIndexes\":[]"));
    assert!(!baseline.contains("fitnessAnchor"));
    let mut with_basis = plan(42);
    with_basis.race_date = Some("2027-05-01".into());
    with_basis.requested_start_date = Some("2027-01-01".into());
    with_basis.goal_time_sec = Some(3600);
    with_basis.down_week_indexes = vec![-1];
    with_basis.replaced_volumes = IndexMap::from([(-1, 25.0)]);
    with_basis.walks_counted = Some(false);
    with_basis.basis = Some(ProgressionBasisRecord {
        current_volume: 16000.0,
        recent_longest_run: Some(6000.0),
        current_volume_edited: false,
        recent_runs: Vec::new(),
    });
    assert_eq!(
        plan_details::payload(&with_basis).unwrap(),
        row("details", "basis").payload
    );
}

#[test]
fn the_retired_basis_fields_read_and_are_written_without_them() {
    let retired = row("browser", "basis-retired");
    let canonical = row("browser", "basis").payload;
    assert!(retired.payload.contains("\"establishedVolume\":20000.0"));
    let preferences = browser::decode(retired.payload, "i1").unwrap();
    assert_eq!(browser::encode(&preferences).unwrap(), canonical);
    assert_eq!(
        preferences,
        browser::decode(canonical, "i1").unwrap(),
        "the retired fields leave no trace in the record"
    );
    let details = row("details", "basis-retired");
    let record = plan_details::parse(details.payload, 42).unwrap();
    assert_eq!(
        plan_details::payload(&record).unwrap(),
        row("details", "basis").payload
    );
}

#[test]
fn a_non_finite_float_refuses_to_encode_in_every_format() {
    let mut preferences = simple_preferences();
    preferences.plans["700"].basis = Some(ProgressionBasisRecord {
        current_volume: f64::NAN,
        recent_longest_run: None,
        current_volume_edited: false,
        recent_runs: Vec::new(),
    });
    assert!(matches!(
        browser::encode(&preferences),
        Err(RecordFormatError::Encode(_))
    ));
    assert!(local_file::encode(&preferences).is_err());
    let mut record = plan(42);
    record.replaced_volumes = IndexMap::from([(3, f64::INFINITY)]);
    assert!(plan_details::payload(&record).is_err());
    assert!(encode_plain(&record).is_err());
    let mut record = plan(42);
    record.run_caps = Some(IndexMap::from([("2027-01-01".to_string(), f64::NAN)]));
    assert!(encode_strict(&record).is_err());
}

#[test]
fn the_local_file_keeps_its_plain_form_after_a_strict_encode() {
    let preferences = simple_preferences();
    let before = local_file::encode(&preferences).unwrap();
    browser::encode(&preferences).unwrap();
    assert_eq!(local_file::encode(&preferences).unwrap(), before);
    assert!(!before.contains("null"));
    assert!(!before.contains("raceDate"));
}
