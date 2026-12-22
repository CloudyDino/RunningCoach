//! Mirrors `SharedPlanVerifierTest.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::calendar_event::CalendarEvent;
use crate::folder_snapshot::FolderSnapshot;
use crate::plan_intent::PlanIntent;
use crate::plan_verifier::{
    self, AppliedPlanRef, MoveExpectedEvent, MoveExpectedSlot, MoveVerificationInput, PlanVerifier,
    VerificationInput, VerificationScope,
};
use crate::plan_workout::PlanWorkout;
use crate::training_method::{DanielsMethod, TrainingMethod};
use crate::verification_report::{CheckNames, CheckResult, CheckStatus};
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, StepIntensity, StepNode, WorkoutDoc,
};

fn date(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
}

fn start() -> NaiveDate {
    date(2027, 3, 1)
}

fn moved_date() -> NaiveDate {
    date(2027, 3, 3)
}

fn workout() -> PlanWorkout {
    PlanWorkout {
        id: 7,
        folder_id: 10,
        day: 2,
        name: "Easy".to_string(),
        description: None,
        doc: None,
    }
}

fn event() -> CalendarEvent {
    CalendarEvent::new(
        20,
        CalendarEvent::WORKOUT,
        moved_date(),
        "Easy",
        Some(10),
        Some(7),
    )
}

fn base() -> VerificationInput {
    VerificationInput {
        folder: FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        },
        workouts: vec![workout()],
        expected_workout_count: 1,
        method: None,
        applied_plan: Some(AppliedPlanRef {
            training_plan_id: Some(10),
            start_date: Some(start()),
        }),
        requested_start_date: Some(start()),
        race_date: None,
        future_events: Some(vec![event()]),
        today: start(),
        scope: VerificationScope::AfterMove {
            pre_move_long_run_flagged: 0,
            event_dates: (start(), moved_date()),
            moved_dates: BTreeSet::new(),
        },
        bands: None,
        external: false,
        intent: PlanIntent::NONE,
        moved_workout_ids: BTreeSet::new(),
        moved_events: BTreeMap::new(),
        accepted_deviations: Vec::new(),
        distance_unit: DistanceUnit::MI,
        walks_counted: false,
        deleted_workout_ids: BTreeSet::new(),
        run_history: Vec::new(),
    }
}

fn move_input() -> MoveVerificationInput {
    MoveVerificationInput {
        base: base(),
        expected_slots: vec![MoveExpectedSlot {
            workout_id: 7,
            expected_day: 2,
            name: "Easy".to_string(),
            description: None,
            doc: None,
        }],
        expected_events: vec![MoveExpectedEvent {
            event_id: 20,
            workout_id: 7,
            expected_folder_id: Some(10),
            expected_plan_workout_id: Some(7),
            date: moved_date(),
            name: "Easy".to_string(),
            description: None,
        }],
        applied: true,
        moved_workout_ids: BTreeSet::from([7]),
        moved_events: BTreeMap::new(),
        before_workouts: None,
        before_events: None,
    }
}

/// `move_input()` with its base's future events `events`.
fn with_events(events: Vec<CalendarEvent>) -> MoveVerificationInput {
    MoveVerificationInput {
        base: VerificationInput {
            future_events: Some(events),
            ..base()
        },
        ..move_input()
    }
}

fn check(input: &MoveVerificationInput, name: &str) -> CheckResult {
    let checks: Vec<CheckResult> = PlanVerifier::verify_move(input)
        .checks
        .into_iter()
        .filter(|c| c.name == name)
        .collect();
    assert_eq!(checks.len(), 1, "{name}");
    checks[0].clone()
}

#[test]
fn moved_event_must_retain_identity_date_and_link() {
    let mv = move_input();
    assert_eq!(CheckStatus::Pass, check(&mv, CheckNames::MOVE_EVENT).status);
    assert_eq!(CheckStatus::Pass, check(&mv, CheckNames::EVENT_LINK).status);
    let wrong_date = with_events(vec![CalendarEvent {
        date: start(),
        ..event()
    }]);
    assert_eq!(
        CheckStatus::Fail,
        check(&wrong_date, CheckNames::MOVE_EVENT).status
    );
    let missing = with_events(vec![CalendarEvent { id: 21, ..event() }]);
    assert_eq!(
        CheckStatus::Fail,
        check(&missing, CheckNames::MOVE_EVENT).status
    );
    let dropped = with_events(vec![CalendarEvent {
        plan_folder_id: None,
        plan_workout_id: None,
        ..event()
    }]);
    assert_eq!(
        CheckStatus::Info,
        check(&dropped, CheckNames::EVENT_LINK).status
    );
    assert_eq!(
        CheckStatus::Pass,
        check(&dropped, CheckNames::CALENDAR).status
    );
    let relinked = with_events(vec![CalendarEvent {
        plan_workout_id: Some(8),
        ..event()
    }]);
    assert_eq!(
        CheckStatus::Fail,
        check(&relinked, CheckNames::EVENT_LINK).status
    );
}

#[test]
fn duplicate_and_calendar_problems_fail_unless_identical_problems_predate_the_move() {
    let duplicate = CalendarEvent { id: 21, ..event() };
    let broken = with_events(vec![event(), duplicate.clone()]);
    assert_eq!(
        CheckStatus::Fail,
        check(&broken, CheckNames::DUPLICATE_EVENT).status
    );
    assert_eq!(
        CheckStatus::Fail,
        check(&broken, CheckNames::CALENDAR).status
    );
    let baseline = MoveVerificationInput {
        before_workouts: Some(vec![workout()]),
        before_events: Some(vec![event(), duplicate.clone()]),
        ..broken
    };
    for name in [CheckNames::DUPLICATE_EVENT, CheckNames::CALENDAR] {
        let check = check(&baseline, name);
        assert_eq!(CheckStatus::Info, check.status);
        assert!(check.detail.starts_with(plan_verifier::PRE_EXISTING));
    }
    let changed = MoveVerificationInput {
        base: VerificationInput {
            future_events: Some(vec![
                event(),
                CalendarEvent {
                    name: "Different".to_string(),
                    ..duplicate
                },
            ]),
            ..base()
        },
        ..baseline
    };
    assert_eq!(
        CheckStatus::Fail,
        check(&changed, CheckNames::CALENDAR).status
    );
}

#[test]
fn mismatched_race_date_and_missing_calendar_event_fail() {
    let race = PlanWorkout {
        id: 7,
        folder_id: 10,
        day: 2,
        name: "Race".to_string(),
        description: None,
        doc: Some(WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some(step_labels::RACE),
                None,
                Some(10_000.0),
                Some(DistanceUnit::KM),
                None,
                StepIntensity::Interval,
            ))],
        }),
    };
    let input = VerificationInput {
        workouts: vec![race],
        method: Some(TrainingMethod::Daniels(DanielsMethod::default())),
        race_date: Some(date(2027, 3, 4)),
        future_events: Some(Vec::new()),
        scope: VerificationScope::AfterCreate,
        ..base()
    };
    let checks: BTreeMap<String, CheckStatus> = PlanVerifier::verify(&input)
        .checks
        .into_iter()
        .map(|c| (c.name, c.status))
        .collect();
    assert_eq!(CheckStatus::Fail, checks[CheckNames::RACE_DATE]);
    assert_eq!(CheckStatus::Fail, checks[CheckNames::CALENDAR]);
}
