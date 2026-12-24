//! The versioned stored state against the shared golden (`fixtures/stored_state/v1.json`): the
//! golden round-trips, the migration hook runs, a newer schema is refused, corrupt input is refused,
//! a malformed nested safety entry is refused, and every semantic check the browser codec held is
//! kept (slice 11 K1, C3/C8).

use chrono::NaiveDate;
use indexmap::IndexMap;
use runningcoach_data::preference_records::{
    deletion_state, AcceptedDeviationRecord, AppPreferences, AthleteSettings, DeletedWorkoutRecord,
    MovedEventRecord, PlanRecord, ProgressionBasisRecord, StretchRecord,
};
use runningcoach_data::stored_state::{
    Migration, StoreError, StoredState, CURRENT_SCHEMA, MIGRATIONS,
};
use serde_json::{json, Value};

const V1_GOLDEN: &str = include_str!("fixtures/stored_state/v1.json");
const GOLDEN: &str = include_str!("fixtures/stored_state/v2.json");

fn stored_date(text: &str) -> NaiveDate {
    text.parse().expect("a valid stored date")
}

/// A valid owner-bound state: one athlete and one plan with the safety records a move, a deviation
/// and a deletion leave behind. Every semantic check passes on it.
fn base_preferences() -> AppPreferences {
    AppPreferences {
        owner_athlete_id: Some("i1".into()),
        coached_athlete_ids: vec!["i2".to_string()],
        athletes: IndexMap::from([("i2".to_string(), AthleteSettings::default())]),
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
                moved_workouts: IndexMap::from([(10, stored_date("2026-02-01"))]),
                accepted_deviations: vec![AcceptedDeviationRecord {
                    workout_id: 10,
                    date: stored_date("2026-02-01"),
                    label: "rule".into(),
                    week_monday: None,
                    reason: "reason".into(),
                    targets: IndexMap::new(),
                }],
                deleted_workouts: IndexMap::from([(
                    11,
                    DeletedWorkoutRecord {
                        date: stored_date("2026-02-02"),
                        athlete_id: "i2".into(),
                        event_id: 12,
                        state: deletion_state::PENDING.into(),
                        accepted: Vec::new(),
                    },
                )]),
                ..Default::default()
            },
        )]),
        ..Default::default()
    }
}

fn base_state() -> StoredState<AppPreferences> {
    StoredState::new(base_preferences())
}

/// The test-only v0→v1 migration: stamp the schema version, leaving the state untouched. It proves
/// the hook runs; a real migration would also reshape the state.
fn stamp_v1(mut tree: Value) -> Result<Value, StoreError> {
    tree.as_object_mut()
        .expect("a stored tree is an object")
        .insert("schemaVersion".to_string(), Value::from(1));
    Ok(tree)
}

/// The golden loads, validates for its owner, and re-encodes to itself — compact byte-for-byte and
/// pretty round-tripping to an equal state.
#[test]
fn the_golden_round_trips() {
    let state = StoredState::load(GOLDEN).expect("the golden is valid v1 state");
    assert_eq!(state.schema_version, CURRENT_SCHEMA);
    assert_eq!(state.state, base_preferences());
    state
        .validate("i1")
        .expect("the golden validates for its owner");
    assert_eq!(state.encode(false).expect("the golden encodes"), GOLDEN);
    let pretty = state.encode(true).expect("the golden encodes pretty");
    let reparsed: Value = serde_json::from_str(&pretty).expect("the pretty form parses");
    assert_eq!(
        reparsed,
        serde_json::from_str::<Value>(GOLDEN).expect("the golden parses")
    );
}

/// The v1-to-v2 production migration adds each PlanRecord's independent schema version.
#[test]
fn the_v1_state_migrates_to_the_versioned_plan_record() {
    assert_eq!(CURRENT_SCHEMA, 2);
    let migrated = StoredState::load(V1_GOLDEN).expect("v1 migrates");
    assert_eq!(migrated.schema_version, CURRENT_SCHEMA);
    assert_eq!(migrated.state, base_preferences());
    migrated
        .validate("i1")
        .expect("the migrated state validates");
}

/// A test-only v0→v1 migration runs through the hook; without one, a v0 state is refused as
/// corrupt rather than silently read.
#[test]
fn a_v0_state_migrates_through_a_test_hook() {
    let mut v0 = serde_json::from_str::<Value>(V1_GOLDEN).expect("the v1 golden parses");
    v0.as_object_mut()
        .expect("an object")
        .insert("schemaVersion".to_string(), Value::from(0));
    let text = v0.to_string();

    let migrations: &[Migration] = &[stamp_v1, MIGRATIONS[1]];
    let state = StoredState::load_with(&text, migrations).expect("the hook migrates v0 to v2");
    assert_eq!(state.schema_version, CURRENT_SCHEMA);
    assert_eq!(state.state, base_preferences());

    // The production table has no v0 migration, so the same state is corrupt, not read.
    assert!(matches!(
        StoredState::load(&text),
        Err(StoreError::Corrupt(_))
    ));
}

/// A state from a newer build is refused, so an older build never writes over it.
#[test]
fn a_newer_schema_is_refused() {
    let mut newer = serde_json::from_str::<Value>(GOLDEN).expect("the golden parses");
    newer
        .as_object_mut()
        .expect("an object")
        .insert("schemaVersion".to_string(), Value::from(CURRENT_SCHEMA + 1));
    assert_eq!(
        StoredState::load(&newer.to_string()),
        Err(StoreError::NewerSchema {
            found: CURRENT_SCHEMA + 1,
            supported: CURRENT_SCHEMA,
        })
    );
}

/// Input that is not a valid stored state is corrupt: it does not parse, holds no schema version,
/// holds a schema version that is not a number, or holds an unknown top-level field.
#[test]
fn corrupt_input_is_refused() {
    // Does not parse.
    assert!(matches!(
        StoredState::load("{\"schemaVersion\": 1,"),
        Err(StoreError::Corrupt(_))
    ));
    // Holds no schema version.
    assert!(matches!(
        StoredState::load(r#"{"state":{}}"#),
        Err(StoreError::Corrupt(_))
    ));
    // The schema version is not a number.
    assert!(matches!(
        StoredState::load(r#"{"schemaVersion":"1","state":{}}"#),
        Err(StoreError::Corrupt(_))
    ));
    // An unknown top-level field is refused, so a state from a different build is never read.
    assert!(matches!(
        StoredState::load(r#"{"schemaVersion":1,"state":{},"futureField":1}"#),
        Err(StoreError::Corrupt(_))
    ));
}

/// Every persisted date is decoded as a `NaiveDate`, so a malformed value anywhere in the tree is
/// corruption rather than text that a later validator may reinterpret.
#[test]
fn a_malformed_persisted_date_is_refused_during_load() {
    let plan = r#""recordSchemaVersion":1,"folderId":700,"ownerId":"i1","athleteId":"i2","method":"DANIELS","volumeCeilingMetersConfigured":false,"volumeCeilingSecondsConfigured":false"#;
    let cases = [
        r#"{"schemaVersion":1,"state":{"athletes":{"i2":{"manualRaceResults":[{"date":"2026-02-30","distanceMeters":5000.0,"timeSeconds":1200.0}]}}}}"#.to_string(),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"raceDate":"2026-13-01"}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"requestedStartDate":"2026-02-30"}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"builtOn":"2026-02-30"}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"runCaps":{{"2026-13-01":5.0}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"movedWorkouts":{{"10":"2026-02-30"}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"acceptedDeviations":[{{"workoutId":10,"date":"2026-02-30","label":"rule","reason":"why"}}]}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"acceptedDeviations":[{{"workoutId":10,"date":"2026-02-01","weekMonday":"2026-02-30","label":"rule","reason":"why"}}]}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"acceptedDeviations":[{{"workoutId":10,"date":"2026-02-01","label":"rule","reason":"why","targets":{{"11":"2026-02-30"}}}}]}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"deletedWorkouts":{{"11":{{"date":"2026-02-30","athleteId":"i2","eventId":12,"state":"PENDING"}}}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"stretches":[{{"first":"2026-02-30","last":"2026-03-01","availability":"LIMITED"}}]}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"realignedLayoff":{{"first":"2026-02-30","last":"2026-03-01"}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"goalBeforeLayoff":{{"layoffStart":"2026-02-30","goalTimeSec":1200}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"basis":{{"currentVolume":100.0,"recentRuns":[{{"date":"2026-02-30","volume":10.0}}]}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"fitnessAnchor":{{"source":"race","date":"2026-02-30","distanceMeters":10000.0,"timeSeconds":3000.0,"vdot":40.0}}}}}}}}}}"#),
        format!(r#"{{"schemaVersion":1,"state":{{"plans":{{"700":{{{plan},"sharedDetailsBaseline":{{"goalBeforeLayoff":{{"layoffStart":"2026-02-01","layoffLast":"2026-02-30","goalTimeSec":1200}},"volumeCeilingMetersConfigured":false,"volumeCeilingSecondsConfigured":false}}}}}}}}}}"#),
    ];
    for case in cases {
        assert!(
            matches!(StoredState::load(&case), Err(StoreError::Corrupt(_))),
            "{case} should be corrupt"
        );
    }
}

/// A malformed nested safety entry is an error, not dropped (slice 11 K1, C8). Each of the five
/// nested maps the old reader silently pruned now refuses the whole record.
#[test]
fn a_malformed_nested_entry_is_refused() {
    let cases = [
        // A moved event that is a bare workout id with no athlete.
        json!({"schemaVersion": 1, "state": {"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i1", "athleteId": "i2", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "movedEvents": {"9": 3002}}}}}),
        // A moved workout whose key is not a workout id.
        json!({"schemaVersion": 1, "state": {"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i1", "athleteId": "i2", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "movedWorkouts": {"x": "2026-12-09"}}}}}),
        // An accepted deviation whose workout id is text.
        json!({"schemaVersion": 1, "state": {"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i1", "athleteId": "i2", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "acceptedDeviations": [{"workoutId": "3002", "date": "2026-12-09", "label": "rule", "reason": "why", "targets": {}}]}}}}),
        // A deleted workout that is not an object.
        json!({"schemaVersion": 1, "state": {"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i1", "athleteId": "i2", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "deletedWorkouts": {"11": "not a deletion"}}}}}),
        // A recent run whose volume is not a number.
        json!({"schemaVersion": 1, "state": {"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i1", "athleteId": "i2", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "basis": {"currentVolume": 16000.0, "recentRuns": [{"date": "2026-12-30", "volume": "big"}]}}}}}),
    ];
    for case in cases {
        assert!(
            matches!(
                StoredState::load(&case.to_string()),
                Err(StoreError::Corrupt(_))
            ),
            "{case} should be corrupt"
        );
    }
}

/// Every semantic check the browser codec held is kept, ported one-for-one. Each case mutates one
/// field of the valid base state and asserts the exact violation.
#[test]
fn the_semantic_checks_are_kept() {
    // The owner must match, and must not be blank.
    let mut state = base_state();
    state.state.owner_athlete_id = Some("i2".into());
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt(
            "stored preferences owner does not match".into()
        ))
    );
    let mut state = base_state();
    state.state.owner_athlete_id = None;
    assert!(state.validate("i1").is_err());
    assert!(base_state().validate("  ").is_err());

    // Every athlete identity is present.
    let mut state = base_state();
    state.state.athletes.insert("  ".into(), Default::default());
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt(
            "stored athlete identity is invalid".into()
        ))
    );

    // A plan's key is its folder id, its owner is the owner, and its athlete is present.
    let mut state = base_state();
    state.state.plans.get_mut("700").expect("700").folder_id = 701;
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt(
            "stored plan identity is invalid".into()
        ))
    );
    let mut state = base_state();
    state.state.plans.get_mut("700").expect("700").owner_id = "i2".into();
    assert!(matches!(
        state.validate("i1"),
        Err(StoreError::Corrupt(msg)) if msg == "stored plan identity is invalid"
    ));
    let mut state = base_state();
    state.state.plans.get_mut("700").expect("700").athlete_id = "  ".into();
    assert!(matches!(
        state.validate("i1"),
        Err(StoreError::Corrupt(msg)) if msg == "stored plan identity is invalid"
    ));
    let mut state = base_state();
    state
        .state
        .plans
        .get_mut("700")
        .expect("700")
        .record_schema_version = PlanRecord::RECORD_SCHEMA_VERSION + 1;
    assert!(matches!(
        state.validate("i1"),
        Err(StoreError::Corrupt(msg)) if msg == "the plan record uses an unsupported schema"
    ));

    // A moved event has an athlete.
    let mut state = base_state();
    state
        .state
        .plans
        .get_mut("700")
        .expect("700")
        .moved_events
        .get_mut(&9)
        .expect("9")
        .athlete_id = "  ".into();
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt("moved event has no athlete".into()))
    );
    // A stretch and a realigned layoff are ordered ranges of stored dates.
    let mut state = base_state();
    state
        .state
        .plans
        .get_mut("700")
        .expect("700")
        .stretches
        .push(StretchRecord {
            first: stored_date("2027-03-26"),
            last: stored_date("2027-03-20"),
            availability: "UNAVAILABLE".into(),
            cap_sec: None,
        });
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt("stored plan stretch is invalid".into()))
    );

    // A deleted workout has an athlete and a known state.
    let mut state = base_state();
    state
        .state
        .plans
        .get_mut("700")
        .expect("700")
        .deleted_workouts
        .get_mut(&11)
        .expect("11")
        .athlete_id = "  ".into();
    assert_eq!(
        state.validate("i1"),
        Err(StoreError::Corrupt("deleted workout is invalid".into()))
    );
    let mut state = base_state();
    state
        .state
        .plans
        .get_mut("700")
        .expect("700")
        .deleted_workouts
        .get_mut(&11)
        .expect("11")
        .state = "GONE".into();
    assert!(matches!(
        state.validate("i1"),
        Err(StoreError::Corrupt(msg)) if msg == "deleted workout is invalid"
    ));
}

/// A non-finite float refuses to encode, as the stored records have always done.
#[test]
fn a_non_finite_float_refuses_to_encode() {
    let mut state = base_state();
    state.state.plans.get_mut("700").expect("700").basis = Some(ProgressionBasisRecord {
        current_volume: f64::NAN,
        recent_longest_run: None,
        current_volume_edited: false,
        recent_runs: Vec::new(),
    });
    assert!(matches!(state.encode(false), Err(StoreError::Encode(_))));
    assert!(matches!(state.encode(true), Err(StoreError::Encode(_))));
}
