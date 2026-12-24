use runningcoach_data::plan_details_block::{
    decode, encode, replace, PlanDetailsRead, SharedPlanDetails, PLAN_DETAILS_PREFIX,
    PLAN_DETAILS_SUFFIX,
};
use runningcoach_data::preference_records::PlanRecord;

const DETAILS_GOLDEN: &str = include_str!("fixtures/plan_details/v1.json");
const RECORD_GOLDEN: &str = include_str!("fixtures/plan_record/v1.json");

fn details() -> SharedPlanDetails {
    serde_json::from_str(DETAILS_GOLDEN).expect("the details golden decodes")
}

#[test]
fn the_v1_goldens_are_canonical_and_round_trip() {
    let details = details();
    assert_eq!(serde_json::to_string(&details).unwrap(), DETAILS_GOLDEN);
    let block = encode(&details).expect("details encode");
    assert_eq!(
        block,
        format!("{PLAN_DETAILS_PREFIX}{DETAILS_GOLDEN}{PLAN_DETAILS_SUFFIX}")
    );
    assert_eq!(decode(Some(&block)), PlanDetailsRead::Found(details));

    let record: PlanRecord = serde_json::from_str(RECORD_GOLDEN).expect("record decodes");
    assert_eq!(
        record.record_schema_version,
        PlanRecord::RECORD_SCHEMA_VERSION
    );
    assert_eq!(serde_json::to_string(&record).unwrap(), RECORD_GOLDEN);
}

#[test]
fn shared_details_never_encode_or_retain_local_write_history() {
    let record: PlanRecord = serde_json::from_str(RECORD_GOLDEN).expect("record decodes");
    let details = SharedPlanDetails::from_record(&record);
    let encoded = encode(&details).expect("details encode");
    for local_only in [
        "movedEvents",
        "movedWorkouts",
        "acceptedDeviations",
        "deletedWorkouts",
        "sharedDetailsPending",
        "sharedDetailsBaseline",
        "sharedDetailsNotice",
    ] {
        assert!(
            !encoded.contains(local_only),
            "shared block leaked {local_only}"
        );
    }
    let restored = details.to_record();
    assert!(restored.moved_events.is_empty());
    assert!(restored.moved_workouts.is_empty());
    assert!(restored.accepted_deviations.is_empty());
    assert!(restored.deleted_workouts.is_empty());
    assert!(restored.shared_details_pending.is_empty());
    assert!(restored.shared_details_baseline.is_none());
    assert!(!restored.shared_details_notice);
}

#[test]
fn replacement_preserves_unrelated_description_text() {
    let details = details();
    let first = replace(Some("Coach note\nKeep this."), &details).expect("insert");
    assert!(first.starts_with("Coach note\nKeep this.\n"));
    assert_eq!(
        replace(Some(&first), &details).expect("replace"),
        first,
        "canonical replacement should preserve every byte outside the block"
    );
}

#[test]
fn absent_foreign_malformed_duplicate_and_unsupported_blocks_are_distinct() {
    assert_eq!(decode(None), PlanDetailsRead::Absent);
    assert_eq!(decode(Some("ordinary folder")), PlanDetailsRead::Absent);
    assert_eq!(
        decode(Some("<!-- runningcoach:v1\n{}\n/runningcoach -->")),
        PlanDetailsRead::Foreign
    );

    let malformed = format!("{PLAN_DETAILS_PREFIX}{{bad{PLAN_DETAILS_SUFFIX}");
    assert!(matches!(
        decode(Some(&malformed)),
        PlanDetailsRead::Malformed(_)
    ));

    let block = encode(&details()).expect("details encode");
    assert!(matches!(
        decode(Some(&format!("{block}\n{block}"))),
        PlanDetailsRead::Malformed(_)
    ));

    let unsupported = DETAILS_GOLDEN.replacen("\"schemaVersion\":1", "\"schemaVersion\":2", 1);
    assert_eq!(
        decode(Some(&format!(
            "{PLAN_DETAILS_PREFIX}{unsupported}{PLAN_DETAILS_SUFFIX}"
        ))),
        PlanDetailsRead::Unsupported {
            found: 2,
            supported: 1
        }
    );
    assert!(replace(
        Some("<!-- runningcoach:v1\n{}\n/runningcoach -->"),
        &details()
    )
    .is_err());
}

#[test]
fn unknown_fields_noncanonical_json_and_missing_record_versions_are_rejected() {
    let unknown = DETAILS_GOLDEN.strip_suffix('}').unwrap().to_string() + ",\"futureField\":true}";
    assert!(matches!(
        decode(Some(&format!(
            "{PLAN_DETAILS_PREFIX}{unknown}{PLAN_DETAILS_SUFFIX}"
        ))),
        PlanDetailsRead::Malformed(_)
    ));
    let pretty = serde_json::to_string_pretty(&details()).unwrap();
    assert!(matches!(
        decode(Some(&format!(
            "{PLAN_DETAILS_PREFIX}{pretty}{PLAN_DETAILS_SUFFIX}"
        ))),
        PlanDetailsRead::Malformed(_)
    ));

    let missing: String = RECORD_GOLDEN.replacen("\"recordSchemaVersion\":1,", "", 1);
    assert!(serde_json::from_str::<PlanRecord>(&missing).is_err());
}
