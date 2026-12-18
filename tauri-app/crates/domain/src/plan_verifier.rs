//! Checks a read-back folder against what was written — PlanVerifier.kt.
//!
//! Ported from `R/scripts/plan_check.py`. The public surface is [`PlanVerifier`]: [`pre_write_generated`] and
//! [`pre_write_analysed`] verify a plan before any write, [`verify`] a folder read back after a create or accept, and
//! [`verify_move`] a move's read-back. Everything else is a private check.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::accepted_deviation::AcceptedDeviation;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::monday_on_or_before;
use crate::date_format::format_short_date;
use crate::decimal_format::kotlin_double_to_string;
use crate::folder_calendar::weekday_name;
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::plan_deviations::PlanDeviations;
use crate::plan_generator::GeneratedPlan;
use crate::plan_intent::PlanIntent;
use crate::plan_type::PlanType;
use crate::plan_workout::PlanWorkout;
use crate::rule::Rule;
use crate::run_spike_guard::{self, RunVolume};
use crate::title_deriver;
use crate::training_method::{DanielsMethod, MethodBands, TrainingMethod};
use crate::verification_report::{CheckNames, CheckResult, CheckStatus, VerificationReport};
use crate::volume_format::format_volume;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_classifier;
use crate::workout_model::{DistanceUnit, LeafStep, Zone};

/// The athlete's applied plan from `/training-plan`.
#[derive(Debug, Clone, PartialEq)]
pub struct AppliedPlanRef {
    pub training_plan_id: Option<i64>,
    pub start_date: Option<NaiveDate>,
}

/// What was just written: a whole new folder, or one accepted workout edit.
#[derive(Debug, Clone, PartialEq)]
pub enum VerificationScope {
    AfterCreate,

    /// `pre_edit_long_run_flagged` is the pre-edit plan's raw violating-week count,
    /// `WorkoutClassifier.longRunShareViolations(pre-edit plan).size`, the unit the post-edit count is compared in;
    /// `pre_edit_start_date` is the folder's start before the edit. `written_workout_ids` are the workouts it wrote:
    /// one, or a week card's.
    AfterAccept {
        written_workout_ids: BTreeSet<i64>,
        pre_edit_long_run_flagged: i32,
        pre_edit_start_date: Option<NaiveDate>,
    },

    /// A move or swap (move SPEC AC 97, 106): `pre_move_long_run_flagged` is the plan's raw violating-week count
    /// before it, as [`VerificationScope::AfterAccept`]'s `pre_edit_long_run_flagged` is; `event_dates` are the dates
    /// the athlete's events were read back over (start, end inclusive), and `moved_dates`, when given, the dates the
    /// move left or entered: only those are compared on the calendar. It rewrites no steps, which `move-workout` checks
    /// follow a swapped session.
    AfterMove {
        pre_move_long_run_flagged: i32,
        event_dates: (NaiveDate, NaiveDate),
        moved_dates: BTreeSet<NaiveDate>,
    },
}

/// A folder read back after a write. `method` is None when unknown; `requested_start_date` is the plan's stored start
/// date, None when none is stored, so the plan starts on its folder Monday (SPEC AC 136); `future_events` are the
/// athlete's events from `today` on, None when not read.
#[derive(Debug, Clone, PartialEq)]
pub struct VerificationInput {
    pub folder: FolderSnapshot,
    pub workouts: Vec<PlanWorkout>,
    pub expected_workout_count: i32,
    pub method: Option<TrainingMethod>,
    pub applied_plan: Option<AppliedPlanRef>,
    pub requested_start_date: Option<NaiveDate>,
    pub race_date: Option<NaiveDate>,
    pub future_events: Option<Vec<CalendarEvent>>,
    pub today: NaiveDate,
    pub scope: VerificationScope,
    /// The bands the plan was paced from, when the caller knows them: steps are then zoned by pace, so a paced step
    /// needs no zone label. Without them, zones come from step labels.
    pub bands: Option<MethodBands>,
    /// Whether the folder is an external plan not held to the app's rules: its rule-check failures are then reported
    /// as INFO.
    pub external: bool,
    /// What the plan meant its weeks to be, as built or as its generated record stores it; [`PlanIntent::NONE`] when
    /// unknown.
    pub intent: PlanIntent,
    /// The workouts the plan record lists as moved (move SPEC AC 106), which the id order leaves out.
    pub moved_workout_ids: BTreeSet<i64>,
    /// The athlete's events the plan record maps to its workouts, event id to workout id (move SPEC AC 101, 134).
    pub moved_events: BTreeMap<i64, i64>,
    /// The deviations the plan record stores as accepted (move SPEC AC 110, 118, 127).
    pub accepted_deviations: Vec<AcceptedDeviation>,
    /// The unit the plan is written in (QA-6), which its titles state distances in; miles for a plan stored without
    /// one.
    pub distance_unit: DistanceUnit,
    /// Whether the plan's volume counts its walks, as its record says ([`crate::analysed_plan::AnalysedPlan`]'s
    /// `walks_counted`, COR-1).
    pub walks_counted: bool,
    /// The workouts the plan record lists as deleted (availability SPEC AC 112): no folder check counts one its folder
    /// still holds.
    pub deleted_workout_ids: BTreeSet<i64>,
    /// Comparable completed runs before the plan was built, in the method's distance or duration unit.
    pub run_history: Vec<RunVolume>,
}

/// A move's read-back (move SPEC AC 97–108): `base`, the folder and, when `applied`, the athlete's events over the
/// moved dates as read back; each moved slot and its event as expected; the slots this move wrote (`moved_workout_ids`)
/// and the athlete's mapped events (`moved_events`), added to `base`'s. `before_workouts` and `before_events` are the
/// folder's workouts and the athlete's events over the same dates as read before the move, when known: a check failing
/// alike on them failed before the move, so the move's report holds it as INFO.
#[derive(Debug, Clone, PartialEq)]
pub struct MoveVerificationInput {
    pub base: VerificationInput,
    pub expected_slots: Vec<MoveExpectedSlot>,
    pub expected_events: Vec<MoveExpectedEvent>,
    pub applied: bool,
    pub moved_workout_ids: BTreeSet<i64>,
    pub moved_events: BTreeMap<i64, i64>,
    pub before_workouts: Option<Vec<PlanWorkout>>,
    pub before_events: Option<Vec<CalendarEvent>>,
}

/// Moved slot `workout_id` as it should read back: on `expected_day`, holding the session named `name` and described
/// `description`; a swapped slot also with that session's steps, `doc` (None: not compared).
#[derive(Debug, Clone, PartialEq)]
pub struct MoveExpectedSlot {
    pub workout_id: i64,
    pub expected_day: i32,
    pub name: String,
    pub description: Option<String>,
    pub doc: Option<crate::workout_model::WorkoutDoc>,
}

/// Moved event `event_id`, holding slot `workout_id`, as it should read back: a WORKOUT on `date` named `name` and
/// described `description`, linked as it was sent (`expected_folder_id`, `expected_plan_workout_id`).
#[derive(Debug, Clone, PartialEq)]
pub struct MoveExpectedEvent {
    pub event_id: i64,
    pub workout_id: i64,
    pub expected_folder_id: Option<i64>,
    pub expected_plan_workout_id: Option<i64>,
    pub date: NaiveDate,
    pub name: String,
    pub description: Option<String>,
}

/// One problem a failed check lists, by what identifies it rather than by its display text, which can hold any workout
/// or event name: the `check`, the `date` and `name` it is about when it has them, and its `reason` (move C RR-2).
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
struct ProblemKey {
    check: String,
    date: Option<NaiveDate>,
    name: Option<String>,
    reason: String,
}

/// A check's `result` with the `problems` its FAIL lists, which a move's report compares with the plan before it.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Checked {
    result: CheckResult,
    problems: BTreeSet<ProblemKey>,
}

impl Checked {
    /// `result`, whose detail is one problem when it FAILs (no list joined from names).
    fn of(result: CheckResult) -> Checked {
        let failed = result.status == CheckStatus::Fail;
        let problems = if failed {
            BTreeSet::from([ProblemKey {
                check: result.name.clone(),
                date: None,
                name: None,
                reason: result.detail.clone(),
            }])
        } else {
            BTreeSet::new()
        };
        Checked { result, problems }
    }
}

const METHOD_UNKNOWN: &str = "method unknown";
const NO_START: &str = "folder has no start date";

/// A move's step checks, left to move-workout: it writes only days, or swaps whole sessions.
const NO_STEPS_WRITTEN: &str = "a move writes no steps; move-workout checks the moved sessions";

/// The detail of the calendar and move-event checks, skipped for a plan that is not applied (move SPEC AC 104).
pub const NOT_APPLIED: &str = "plan not applied";

/// How a move's report starts the detail of a check that failed alike before the move, held as INFO.
pub const PRE_EXISTING: &str = "pre-existing: ";

/// The checks a move's report compares with the plan as read before it. The move's own slot and event checks and the
/// workout count, which it never changes, are never held as pre-existing; the long-run check already compares with the
/// count before the move, and a move skips the step checks.
const BASELINED: &[&str] = &[
    CheckNames::START_ALIGNMENT,
    CheckNames::ID_ORDER,
    CheckNames::RACE_DATE,
    CheckNames::CALENDAR,
    CheckNames::DUPLICATE_EVENT,
    CheckNames::RUN_SPIKES,
];

/// The `event-link` detail when a moved event reads back without its plan link (move SPEC AC 101).
pub const LINK_DROPPED: &str = "plan link dropped; matched by event id";

/// The end of the `move-workout` detail when a swapped slot's `workout_doc` did not follow its new description.
pub const STEPS_DID_NOT_FOLLOW: &str = "written but steps did not follow";

const RACE_EFFORT_ZONES: &[Zone] = &[Zone::M, Zone::T, Zone::I, Zone::R, Zone::SubT];

/// The checks of the app's own plan rules; an external plan's structure still FAILs on every other check.
const RULE_CHECKS: &[&str] = &[
    CheckNames::TITLE,
    CheckNames::PACE_TARGET,
    CheckNames::LONG_RUN,
    CheckNames::RUN_SPIKES,
];

/// The problem a week with a run over its spike limit has ([`run_spikes`]).
const SPIKE_PROBLEM: &str = "a run over 1.3× the past 30 days' longest";

/// Checks a read-back folder against what was written.
pub struct PlanVerifier;

#[allow(clippy::too_many_arguments)]
impl PlanVerifier {
    /// `plan` verified as it will be written, before any write: one new folder holding its workouts with ids ascending
    /// by day, checked as after a create (SPEC AC 179).
    pub fn pre_write_generated(plan: &GeneratedPlan, today: NaiveDate) -> VerificationReport {
        let spec = &plan.spec;
        Self::pre_write(
            &plan.preview_folder(),
            &plan.written(),
            &spec.method,
            Some(spec.start_date),
            spec.race_date(),
            today,
            Some(&plan.bands),
            &plan.intent,
            spec.distance_unit,
            false,
            &run_spike_guard::with_post_race(
                &spec.basis.recent_runs,
                &plan.intent,
                spec.method.volume_unit(),
            ),
        )
    }

    /// The `plan` already read, as a realigned plan's shifted workouts are, verified as
    /// [`pre_write_generated`](PlanVerifier::pre_write_generated) verifies a generated one, with its race on
    /// `race_date` and its `intent` (SPEC AC 145).
    pub fn pre_write_analysed(
        plan: &crate::analysed_plan::AnalysedPlan,
        race_date: Option<NaiveDate>,
        intent: &PlanIntent,
        today: NaiveDate,
        run_history: &[RunVolume],
    ) -> VerificationReport {
        Self::pre_write(
            &plan.folder,
            &plan
                .workouts
                .iter()
                .map(|cw| cw.workout.clone())
                .collect::<Vec<_>>(),
            &plan.method,
            plan.requested_start_date,
            race_date,
            today,
            plan.bands.as_ref(),
            intent,
            plan.distance_unit,
            plan.walks_counted,
            &run_spike_guard::with_post_race(run_history, intent, plan.method.volume_unit()),
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn pre_write(
        folder: &FolderSnapshot,
        workouts: &[PlanWorkout],
        method: &TrainingMethod,
        requested_start_date: Option<NaiveDate>,
        race_date: Option<NaiveDate>,
        today: NaiveDate,
        bands: Option<&MethodBands>,
        intent: &PlanIntent,
        distance_unit: DistanceUnit,
        walks_counted: bool,
        run_history: &[RunVolume],
    ) -> VerificationReport {
        Self::verify(&VerificationInput {
            folder: folder.clone(),
            workouts: workouts.to_vec(),
            expected_workout_count: workouts.len() as i32,
            method: Some(method.clone()),
            applied_plan: None,
            requested_start_date,
            race_date,
            future_events: None,
            today,
            scope: VerificationScope::AfterCreate,
            bands: bands.cloned(),
            external: false,
            intent: intent.clone(),
            moved_workout_ids: BTreeSet::new(),
            moved_events: BTreeMap::new(),
            accepted_deviations: Vec::new(),
            distance_unit,
            walks_counted,
            deleted_workout_ids: BTreeSet::new(),
            run_history: run_history.to_vec(),
        })
    }

    /// `input` verified as read back.
    pub fn verify(input: &VerificationInput) -> VerificationReport {
        let mut checks: Vec<CheckResult> =
            folder_checks(input).into_iter().map(|c| c.result).collect();
        checks.extend(deviation_checks(input));
        VerificationReport::new(checks)
    }

    /// `input`'s move read back (move SPEC AC 98–108): the folder's checks, the moved slots' and events' checks, then
    /// one per accepted deviation. A deviation never waives a move check. A folder check, or a duplicate event, failing
    /// only on what already failed before the move ([`MoveVerificationInput`]'s `before_workouts`) is INFO,
    /// "pre-existing"; the move's own slot and event checks always count.
    pub fn verify_move(input: &MoveVerificationInput) -> VerificationReport {
        // The moved events are the folder's by their ids, whatever links they read back with (AC 101).
        let mut base = input.base.clone();
        base.moved_workout_ids
            .extend(input.moved_workout_ids.iter().copied());
        base.moved_events
            .extend(input.moved_events.iter().map(|(k, v)| (*k, *v)));
        base.moved_events.extend(
            input
                .expected_events
                .iter()
                .map(|e| (e.event_id, e.workout_id)),
        );

        let move_checks: Vec<Checked> = if input.applied {
            let events: Vec<CalendarEvent> = base.future_events.clone().unwrap_or_default();
            let mut checks = vec![
                Checked::of(move_workout(&base, &input.expected_slots)),
                Checked::of(move_event(&events, &input.expected_events)),
                Checked::of(event_link(&events, &input.expected_events)),
            ];
            checks.push(duplicate_event(&base, &events));
            checks
        } else {
            let mut checks = vec![Checked::of(move_workout(&base, &input.expected_slots))];
            for name in [
                CheckNames::MOVE_EVENT,
                CheckNames::EVENT_LINK,
                CheckNames::DUPLICATE_EVENT,
            ] {
                checks.push(Checked::of(skipped(name, NOT_APPLIED)));
            }
            checks
        };

        let baseline: BTreeMap<String, BTreeSet<ProblemKey>> = match input.before_workouts.as_ref()
        {
            Some(workouts) => {
                let mut before = base.clone();
                before.workouts = workouts.clone();
                before.future_events = input.before_events.clone();
                let mut checks = folder_checks(&before);
                if input.applied {
                    checks.push(duplicate_event(
                        &before,
                        input.before_events.as_deref().unwrap_or(&[]),
                    ));
                }
                checks
                    .into_iter()
                    .filter(|c| c.result.status == CheckStatus::Fail)
                    .map(|c| (c.result.name.clone(), c.problems.clone()))
                    .collect()
            }
            None => BTreeMap::new(),
        };

        let pre_existing = |checked: &Checked| -> CheckResult {
            let check = &checked.result;
            let before = baseline.get(&check.name);
            if check.status == CheckStatus::Fail
                && BASELINED.contains(&check.name.as_str())
                && before.is_some_and(|b| checked.problems.iter().all(|p| b.contains(p)))
            {
                check.with_status_and_detail(
                    CheckStatus::Info,
                    format!("{PRE_EXISTING}{}", check.detail),
                )
            } else {
                check.clone()
            }
        };

        let mut all_checks: Vec<CheckResult> = folder_checks(&base)
            .into_iter()
            .chain(move_checks)
            .map(|c| pre_existing(&c))
            .collect();
        all_checks.extend(deviation_checks(&base));
        VerificationReport::new(all_checks)
    }
}

/// Each moved slot reads back by id on its day, holding its session, and a swapped one with its steps (AC 98).
fn move_workout(input: &VerificationInput, slots: &[MoveExpectedSlot]) -> CheckResult {
    let by_id: BTreeMap<i64, &PlanWorkout> = input.workouts.iter().map(|w| (w.id, w)).collect();
    let wrong: Vec<&MoveExpectedSlot> = slots
        .iter()
        .filter(|s| match by_id.get(&s.workout_id) {
            Some(back) => {
                !(back.day == s.expected_day
                    && back.name == s.name
                    && back.description == s.description)
            }
            None => true,
        })
        .collect();
    let unfollowed: Vec<&MoveExpectedSlot> = slots
        .iter()
        .filter(|s| {
            !wrong.contains(s)
                && s.doc.is_some()
                && by_id.get(&s.workout_id).and_then(|b| b.doc.as_ref()) != s.doc.as_ref()
        })
        .collect();
    if !wrong.is_empty() {
        let ids: Vec<String> = wrong.iter().map(|s| s.workout_id.to_string()).collect();
        fail(
            CheckNames::MOVE_WORKOUT,
            &format!("workout {} reads back otherwise", ids.join(", ")),
        )
    } else if !unfollowed.is_empty() {
        let ids: Vec<String> = unfollowed
            .iter()
            .map(|s| s.workout_id.to_string())
            .collect();
        fail(
            CheckNames::MOVE_WORKOUT,
            &format!("workout {} {STEPS_DID_NOT_FOLLOW}", ids.join(", ")),
        )
    } else {
        result(
            CheckNames::MOVE_WORKOUT,
            true,
            "every moved slot reads back as written",
        )
    }
}

/// Each moved event reads back by id, a WORKOUT on its slot's date holding its session (AC 99).
fn move_event(events: &[CalendarEvent], expected: &[MoveExpectedEvent]) -> CheckResult {
    let by_id: BTreeMap<i64, &CalendarEvent> = events.iter().map(|e| (e.id, e)).collect();
    let misplaced: Vec<String> = expected
        .iter()
        .filter(|e| match by_id.get(&e.event_id) {
            Some(back) => {
                !(back.category == CalendarEvent::WORKOUT
                    && back.date == e.date
                    && back.name == e.name
                    && back.description == e.description)
            }
            None => true,
        })
        .map(|e| format!("event {} reads back otherwise", e.event_id))
        .collect();
    list_result(
        CheckNames::MOVE_EVENT,
        &misplaced,
        "every moved event reads back on its date with its session",
    )
}

/// Each moved event keeps the plan link sent (AC 100): one linked to another folder or workout FAILs (AC 102), one read
/// back without a link is INFO, matched by its id (AC 101), and one not read back FAILs.
fn event_link(events: &[CalendarEvent], expected: &[MoveExpectedEvent]) -> CheckResult {
    let by_id: BTreeMap<i64, &CalendarEvent> = events.iter().map(|e| (e.id, e)).collect();
    let read: Vec<(&MoveExpectedEvent, &CalendarEvent)> = expected
        .iter()
        .filter_map(|e| by_id.get(&e.event_id).map(|back| (e, *back)))
        .collect();
    let relinked: Vec<(&MoveExpectedEvent, &CalendarEvent)> = read
        .iter()
        .filter(|(e, back)| {
            back.plan_folder_id.is_some()
                && back.plan_workout_id.is_some()
                && (back.plan_folder_id != e.expected_folder_id
                    || back.plan_workout_id != e.expected_plan_workout_id)
        })
        .copied()
        .collect();
    if !relinked.is_empty() {
        let ids: Vec<String> = relinked
            .iter()
            .map(|(e, _)| e.event_id.to_string())
            .collect();
        fail(
            CheckNames::EVENT_LINK,
            &format!("event {} links elsewhere", ids.join(", ")),
        )
    } else if read
        .iter()
        .any(|(_, back)| back.plan_folder_id.is_none() || back.plan_workout_id.is_none())
    {
        CheckResult {
            name: CheckNames::EVENT_LINK.to_string(),
            status: CheckStatus::Info,
            detail: LINK_DROPPED.to_string(),
        }
    } else if read.len() < expected.len() {
        fail(CheckNames::EVENT_LINK, "a moved event did not read back")
    } else {
        result(
            CheckNames::EVENT_LINK,
            true,
            "every moved event keeps its plan link",
        )
    }
}

/// No plan workout has more than one WORKOUT event among `events`, found by its plan link or the plan record's map; an
/// event found both ways counts once (AC 103).
fn duplicate_event(input: &VerificationInput, events: &[CalendarEvent]) -> Checked {
    let mut seen: BTreeSet<(i64, i64)> = BTreeSet::new();
    let pairs: Vec<(i64, i64)> = events
        .iter()
        .filter(|e| e.category == CalendarEvent::WORKOUT)
        .filter_map(|e| plan_workout_of(e, input).map(|wid| (wid, e.id)))
        .filter(|p| seen.insert(*p))
        .collect();
    // Group by workout id, preserving first-appearance order of both the ids and the event ids within each.
    let mut groups: Vec<(i64, Vec<i64>)> = Vec::new();
    for (wid, eid) in &pairs {
        if let Some(g) = groups.iter_mut().find(|(k, _)| k == wid) {
            g.1.push(*eid);
        } else {
            groups.push((*wid, vec![*eid]));
        }
    }
    let duplicates: Vec<(ProblemKey, String)> = groups
        .iter()
        .filter(|(_, ids)| ids.len() > 1)
        .map(|(wid, ids)| {
            let id_strs: Vec<String> = ids.iter().map(|i| i.to_string()).collect();
            let text = format!("workout {wid} has events {}", id_strs.join(", "));
            (
                ProblemKey {
                    check: CheckNames::DUPLICATE_EVENT.to_string(),
                    date: None,
                    name: None,
                    reason: text.clone(),
                },
                text,
            )
        })
        .collect();
    keyed_list_result(
        CheckNames::DUPLICATE_EVENT,
        &duplicates,
        "one event for each plan workout read back",
    )
}

/// The folder's workout `event` holds: by its plan link to the folder, else by the plan record's map (AC 101, 134).
fn plan_workout_of(event: &CalendarEvent, input: &VerificationInput) -> Option<i64> {
    event
        .plan_workout_id
        .filter(|_| event.plan_folder_id == Some(input.folder.id))
        .or_else(|| input.moved_events.get(&event.id).copied())
}

/// One INFO check for each deviation the plan record stores (move SPEC AC 118, 119), with its workout's date, its label
/// and its reason; one a workout of which is on another date now says it has lapsed (AC 126).
fn deviation_checks(input: &VerificationInput) -> Vec<CheckResult> {
    let start = input.folder.start_date;
    let dates: BTreeMap<i64, Option<NaiveDate>> = input
        .workouts
        .iter()
        .map(|w| (w.id, start.map(|s| s + Duration::days(w.day as i64))))
        .collect();
    input
        .accepted_deviations
        .iter()
        .map(|d| {
            let involved = d.involved();
            let mut entries: Vec<(i64, NaiveDate)> = involved.into_iter().collect();
            // Kotlin sorts entries by `it.key != d.workoutId` (false first), a stable sort over the BTreeMap's key order.
            entries.sort_by_key(|(k, _)| if *k == d.workout_id { 0i8 } else { 1i8 });
            let away = entries
                .iter()
                .find(|(id, date)| dates.get(id).and_then(|v| v.as_ref()).copied() != Some(*date))
                .map(|(k, _)| *k);
            let lapsed = match away {
                None => String::new(),
                Some(away) => format!(" (lapsed: workout {away} is on another date)"),
            };
            CheckResult {
                name: CheckNames::ACCEPTED_DEVIATION.to_string(),
                status: CheckStatus::Info,
                detail: format!(
                    "workout {} on {}: {} — {}{lapsed}",
                    d.workout_id, d.date, d.label, d.reason
                ),
            }
        })
        .collect()
}

/// The checks of the folder itself (AC 13), an external plan's rule checks as INFO.
fn folder_checks(input: &VerificationInput) -> Vec<Checked> {
    let workouts: Vec<PlanWorkout> = input
        .workouts
        .iter()
        .filter(|w| w.folder_id == input.folder.id && !input.deleted_workout_ids.contains(&w.id))
        .cloned()
        .collect();
    let scope = &input.scope;
    let targets: Vec<PlanWorkout> = match scope {
        VerificationScope::AfterAccept {
            written_workout_ids,
            ..
        } => workouts
            .iter()
            .filter(|w| written_workout_ids.contains(&w.id))
            .cloned()
            .collect(),
        _ => workouts.clone(),
    };
    // An unknown method still dates workouts and finds the race; method-dependent checks skip.
    let method = input
        .method
        .clone()
        .unwrap_or_else(|| TrainingMethod::Daniels(DanielsMethod::default()));
    let plan = match &input.bands {
        Some(bands) => workout_classifier::classify_with_bands(
            &input.folder,
            &workouts,
            &method,
            Some(bands),
            input.race_date,
            input.requested_start_date,
            input.external,
            input.distance_unit,
            input.walks_counted,
        ),
        None => workout_classifier::classify(
            &input.folder,
            &workouts,
            &method,
            input.race_date,
            &workout_classifier::labelled_paces(&workouts),
            input.requested_start_date,
            input.external,
            input.distance_unit,
            input.walks_counted,
        ),
    };
    let steps: Vec<CheckResult> = match scope {
        VerificationScope::AfterMove { .. } => vec![
            skipped(CheckNames::TITLE, NO_STEPS_WRITTEN),
            skipped(CheckNames::DURATION, NO_STEPS_WRITTEN),
            skipped(CheckNames::PACE_TARGET, NO_STEPS_WRITTEN),
        ],
        _ => vec![
            title(&targets, input),
            step_check(
                CheckNames::DURATION,
                &targets,
                input,
                "no duration or distance",
                &|leaf| leaf.duration_sec.is_some() || leaf.distance_m.is_some(),
            ),
            // A step's zone is read from its label, so a paced step without one leaves the plan unzoned.
            step_check(
                CheckNames::PACE_TARGET,
                &targets,
                input,
                "no pace target or zone label",
                &|leaf| {
                    leaf.pace.is_some()
                        && (input.bands.is_some() || workout_classifier::is_labelled(leaf))
                },
            ),
        ],
    };
    let mut checks: Vec<Checked> = [
        workout_count(&workouts, input.expected_workout_count),
        start_alignment(input),
        id_order(&workouts, &input.moved_workout_ids),
    ]
    .into_iter()
    .chain(steps)
    .chain([long_run(&plan, input)])
    .map(Checked::of)
    .collect();
    checks.push(run_spikes(&plan, input));
    checks.push(race_date(&plan, input));
    checks.push(calendar(&plan, input));
    if input.external {
        checks.into_iter().map(as_info_when_rule).collect()
    } else {
        checks
    }
}

fn as_info_when_rule(checked: Checked) -> Checked {
    let check = &checked.result;
    let rule = check.status == CheckStatus::Fail && RULE_CHECKS.contains(&check.name.as_str());
    if rule {
        Checked::of(check.with_status(CheckStatus::Info))
    } else {
        checked
    }
}

fn workout_count(workouts: &[PlanWorkout], expected: i32) -> CheckResult {
    let detail = format!(
        "{} workouts in the folder, expected {expected}",
        workouts.len()
    );
    result(
        CheckNames::WORKOUT_COUNT,
        workouts.len() as i32 == expected,
        &detail,
    )
}

/// A Monday start that is the Monday on or before the requested start date, when one is stored (SPEC AC 137), and
/// equal to the applied plan's start, else the pre-edit (accept) start.
fn start_alignment(input: &VerificationInput) -> CheckResult {
    let start = match input.folder.start_date {
        Some(s) => s,
        None => return fail(CheckNames::START_ALIGNMENT, NO_START),
    };
    if start.weekday() != Weekday::Mon {
        return fail(
            CheckNames::START_ALIGNMENT,
            &format!(
                "folder starts on {}, {start}, not a Monday",
                weekday_name(start.weekday())
            ),
        );
    }
    let requested = input.requested_start_date;
    if let Some(req) = requested {
        let monday = monday_on_or_before(req);
        if monday != start {
            return fail(
                CheckNames::START_ALIGNMENT,
                &format!(
                    "folder start {start}, Monday on or before the requested start date {req} {monday}"
                ),
            );
        }
    }
    let applied = input
        .applied_plan
        .as_ref()
        .filter(|a| a.training_plan_id == Some(input.folder.id));
    let (reference, expected): (&str, Option<NaiveDate>) = match applied {
        Some(a) => ("training_plan_start_date", a.start_date),
        None => match &input.scope {
            VerificationScope::AfterAccept {
                pre_edit_start_date,
                ..
            } => ("pre-edit start date", *pre_edit_start_date),
            _ => {
                let detail = format!(
                    "folder start {start}, Monday on or before the requested start date {}",
                    requested
                        .map(|d| d.to_string())
                        .unwrap_or_else(|| "(none stored)".to_string())
                );
                return result(CheckNames::START_ALIGNMENT, true, &detail);
            }
        },
    };
    let expected_str = expected
        .map(|d| d.to_string())
        .unwrap_or_else(|| "null".to_string());
    result(
        CheckNames::START_ALIGNMENT,
        Some(start) == expected,
        &format!("folder start {start}, {reference} {expected_str}"),
    )
}

/// Workouts later in the plan never have smaller ids than earlier ones (AC 17), leaving out the `moved` ones, which a
/// move dated as it did (move SPEC AC 106–108).
fn id_order(workouts: &[PlanWorkout], moved: &BTreeSet<i64>) -> CheckResult {
    let ordered: Vec<&PlanWorkout> = workouts.iter().filter(|w| !moved.contains(&w.id)).collect();
    let mut by_day: BTreeMap<i32, Vec<&PlanWorkout>> = BTreeMap::new();
    for w in &ordered {
        by_day.entry(w.day).or_default().push(w);
    }
    // The largest-id workout on any earlier day.
    let mut largest_earlier: Option<&PlanWorkout> = None;
    for same_day in by_day.values() {
        if let Some(earlier) = largest_earlier {
            if let Some(it) = same_day.iter().find(|w| w.id < earlier.id) {
                let detail = format!(
                    "workout {} on day {} has a smaller id than workout {} on day {}",
                    it.id, it.day, earlier.id, earlier.day
                );
                return fail(CheckNames::ID_ORDER, &detail);
            }
        }
        // Kotlin maxBy takes the FIRST maximum; ids are unique, but keep that semantics.
        let mut candidates: Vec<&PlanWorkout> = same_day.clone();
        if let Some(earlier) = largest_earlier {
            candidates.push(earlier);
        }
        largest_earlier = candidates
            .into_iter()
            .reduce(|acc, w| if w.id > acc.id { w } else { acc });
    }
    let left: Vec<i64> = workouts
        .iter()
        .map(|w| w.id)
        .filter(|id| moved.contains(id))
        .collect();
    let left_out = if left.is_empty() {
        String::new()
    } else {
        let id_strs: Vec<String> = left.iter().map(|i| i.to_string()).collect();
        format!("; moved workouts {} left out", id_strs.join(", "))
    };
    result(
        CheckNames::ID_ORDER,
        true,
        &format!(
            "ids ascend with day across {} workouts{left_out}",
            ordered.len()
        ),
    )
}

/// Each target's live name is the title its steps derive (AC 18); a workout without steps fails other checks.
fn title(targets: &[PlanWorkout], input: &VerificationInput) -> CheckResult {
    let method = match &input.method {
        Some(m) => m.clone(),
        None => return skipped(CheckNames::TITLE, METHOD_UNKNOWN),
    };
    if let Some(missing) = missing_target(CheckNames::TITLE, targets, input) {
        return missing;
    }
    let mismatches: Vec<String> = targets
        .iter()
        .filter_map(|w| {
            let doc = w.doc.as_ref()?;
            let derived =
                title_deriver::derive(doc, None, method.title_style(), input.distance_unit)
                    .expect("a finite distance to format");
            if w.name == derived {
                None
            } else {
                Some(format!("workout {} '{}' derives '{derived}'", w.id, w.name))
            }
        })
        .collect();
    list_result(
        CheckNames::TITLE,
        &mismatches,
        &format!("{} titles match their steps", targets.len()),
    )
}

/// Every target has at least one step and every step passes `ok`, else FAIL naming `problem` (AC 19, 20).
fn step_check(
    name: &str,
    targets: &[PlanWorkout],
    input: &VerificationInput,
    problem: &str,
    ok: &dyn Fn(&LeafStep) -> bool,
) -> CheckResult {
    if let Some(missing) = missing_target(name, targets, input) {
        return missing;
    }
    let failures: Vec<String> = targets
        .iter()
        .filter_map(|w| {
            let doc = match w.doc.as_ref() {
                Some(d) => d,
                None => return Some(format!("workout {} has no workout_doc", w.id)),
            };
            let leaves = doc.leaves();
            if leaves.is_empty() {
                return Some(format!("workout {} has no steps", w.id));
            }
            let failing: Vec<&LeafStep> = leaves.iter().filter(|leaf| !ok(leaf)).collect();
            if failing.is_empty() {
                return None;
            }
            // A pace target intervals.icu returned in units this cannot read is named, never a target silently gone.
            let mut unread: Vec<String> = Vec::new();
            for leaf in &failing {
                if let Some(u) = &leaf.unread_pace_units {
                    if !unread.contains(u) {
                        unread.push(u.clone());
                    }
                }
            }
            let units = if unread.is_empty() {
                String::new()
            } else {
                let quoted: Vec<String> = unread.iter().map(|u| format!("\"{u}\"")).collect();
                format!(
                    " (pace target in units not understood: {})",
                    quoted.join(", ")
                )
            };
            Some(format!(
                "workout {} has {} steps with {problem}{units}",
                w.id,
                failing.len()
            ))
        })
        .collect();
    list_result(
        name,
        &failures,
        &format!("{} workouts checked", targets.len()),
    )
}

/// After a create, no week rule 2 judges is flagged beyond the method's exceptions (AC 21, SPEC AC 223); after an
/// accept, the edit adds no violating week beyond the larger of the pre-edit violating-week count and the allowance
/// (AC 26). A plan whose type has no long runs passes: its largest run is no long run (SPEC AC 126,
/// [`PlanType`]'s `has_long_runs`).
fn long_run(plan: &crate::analysed_plan::AnalysedPlan, input: &VerificationInput) -> CheckResult {
    let method = match &input.method {
        Some(m) => m.clone(),
        None => return skipped(CheckNames::LONG_RUN, METHOD_UNKNOWN),
    };
    if input.folder.start_date.is_none() {
        return skipped(CheckNames::LONG_RUN, NO_START);
    }
    let plan_type = input.intent.plan_type;
    if !plan_type.has_long_runs() {
        return result(
            CheckNames::LONG_RUN,
            true,
            &format!("no long run in a {} plan", plan_type_name(plan_type)),
        );
    }
    let violations = workout_classifier::long_run_share_violations(plan, &input.intent);
    let share = format!(
        "long run above {} of its week in weeks {}",
        kotlin_double_to_string(method.long_run_max_share()),
        kotlin_list_to_string(&violations)
    );
    // The over-share weeks the check blames, and how many of them may stand without an accepted deviation.
    let (failing, allowed, check) = match &input.scope {
        VerificationScope::AfterCreate => {
            // Weeks around recorded time away are left out, as rule 2 leaves them out (SPEC AC 223).
            let flagged = workout_classifier::judged_long_run_weeks(plan, &input.intent);
            (
                flagged.clone(),
                0,
                result(
                    CheckNames::LONG_RUN,
                    flagged.is_empty(),
                    &format!(
                        "{}; beyond {} exceptions: {}",
                        share,
                        method.long_run_exception_allowance(),
                        kotlin_list_to_string(&flagged)
                    ),
                ),
            )
        }
        VerificationScope::AfterAccept {
            pre_edit_long_run_flagged,
            ..
        } => within_count(&violations, *pre_edit_long_run_flagged, &method, &share),
        VerificationScope::AfterMove {
            pre_move_long_run_flagged,
            ..
        } => within_count(&violations, *pre_move_long_run_flagged, &method, &share),
    };
    if check.status == CheckStatus::Fail {
        acknowledged(&check, &failing, allowed, plan, input)
    } else {
        check
    }
}

/// PASS when `violations` number no more than the larger of `before`, the count before the write, and the allowance:
/// the weeks, that limit and the check.
fn within_count(
    violations: &[i32],
    before: i32,
    method: &TrainingMethod,
    share: &str,
) -> (Vec<i32>, i32, CheckResult) {
    let limit = before.max(method.long_run_exception_allowance());
    (
        violations.to_vec(),
        limit,
        result(
            CheckNames::LONG_RUN,
            violations.len() as i32 <= limit,
            &format!(
                "{share}; {} weeks, at most {limit} allowed",
                violations.len()
            ),
        ),
    )
}

/// The single-run spike guard (DOMAIN "Single-run spike guard"): each run, in date order, within 1.3 times the longest
/// of `run_history` and the plan's runs in the 30 days before it. An easy or long run over it FAILs; a session or race
/// over it, which the rules only advise on, is INFO. Each week holding an easy or long run over it is one problem, as a
/// move's check finds a rule broken per week ([`crate::move_check`]), so a move that leaves no other week over it finds
/// those pre-existing.
fn run_spikes(plan: &crate::analysed_plan::AnalysedPlan, input: &VerificationInput) -> Checked {
    let mut history = input.run_history.clone();
    // Kotlin `plan.workouts.sortedBy { it.date }` — a stable sort by date.
    let mut ordered: Vec<&crate::classified_workout::ClassifiedWorkout> =
        plan.workouts.iter().collect();
    ordered.sort_by_key(|a| a.date);
    let violations: Vec<(&crate::classified_workout::ClassifiedWorkout, String)> = ordered
        .into_iter()
        .filter_map(|run| {
            let cap = run_spike_guard::limit(run.date, &history);
            let violation = cap
                .filter(|cap| run.volume > *cap + VOLUME_EPSILON)
                .map(|cap| {
                    (
                        run,
                        format!(
                            "{} on {} is {}, over the {} 1.3× limit.",
                            run.workout.name,
                            format_short_date(run.date),
                            format_volume(&plan.method, run.volume, plan.distance_unit),
                            format_volume(&plan.method, cap, plan.distance_unit)
                        ),
                    )
                });
            if run.volume > VOLUME_EPSILON {
                history.push(RunVolume {
                    date: run.date,
                    volume: run.volume,
                });
            }
            violation
        })
        .collect();
    let hard: Vec<_> = violations
        .iter()
        .filter(|(run, _)| run.kind != WorkoutKind::Quality && run.kind != WorkoutKind::Race)
        .collect();
    let details: Vec<String> = if violations.is_empty() {
        vec!["No run spikes over 1.3× the past 30 days' longest.".to_string()]
    } else {
        violations.iter().map(|(_, v)| v.clone()).collect()
    };
    let detail = details.join("; ");
    let status = if !hard.is_empty() {
        CheckStatus::Fail
    } else if !violations.is_empty() {
        CheckStatus::Info
    } else {
        CheckStatus::Pass
    };
    let result = CheckResult {
        name: CheckNames::RUN_SPIKES.to_string(),
        status,
        detail,
    };
    Checked {
        result,
        problems: hard
            .iter()
            .map(|(run, _)| ProblemKey {
                check: CheckNames::RUN_SPIKES.to_string(),
                date: Some(monday_on_or_before(run.date)),
                name: None,
                reason: SPIKE_PROBLEM.to_string(),
            })
            .collect(),
    }
}

/// The failed long-run `check` as INFO, with the reasons given, when no more than `allowed` of its `failing` weeks hold
/// no workout an accepted long-run-share deviation that applies covers (move SPEC AC 127): after a create, every
/// flagged week needs one; after an accept or a move, the weeks left without one must fit the weeks the check already
/// allows over the share: the method's exceptions, or as many as the plan held before the write. Else as it is (AC 128).
fn acknowledged(
    check: &CheckResult,
    failing: &[i32],
    allowed: i32,
    plan: &crate::analysed_plan::AnalysedPlan,
    input: &VerificationInput,
) -> CheckResult {
    let label = Rule::R2.check_name();
    let accepted: Vec<AcceptedDeviation> = PlanDeviations::live(&input.accepted_deviations, plan)
        .into_iter()
        .filter(|d| Some(d.label.as_str()) == label)
        .collect();
    let weeks: BTreeMap<i64, i32> = plan
        .workouts
        .iter()
        .map(|cw| (cw.workout.id, cw.week_index))
        .collect();
    // Each accepted deviation's covered weeks, computed once and reused for the union and the reasons.
    let covered: Vec<BTreeSet<i32>> = accepted.iter().map(|d| covered_weeks(&weeks, d)).collect();
    let failing_set: BTreeSet<i32> = failing.iter().copied().collect();
    let union: BTreeSet<i32> = covered.iter().flat_map(|w| w.iter().copied()).collect();
    let accepted_weeks: BTreeSet<i32> = union.intersection(&failing_set).copied().collect();
    if accepted_weeks.is_empty()
        || failing
            .iter()
            .filter(|w| !accepted_weeks.contains(w))
            .count() as i32
            > allowed
    {
        return check.clone();
    }
    let reasons: Vec<String> = accepted
        .iter()
        .zip(&covered)
        .filter(|(_, w)| w.iter().any(|wk| accepted_weeks.contains(wk)))
        .map(|(d, _)| d.reason.clone())
        .collect();
    check.with_status_and_detail(
        CheckStatus::Info,
        format!(
            "{}; accepted deviation: {}",
            check.detail,
            reasons.join("; ")
        ),
    )
}

/// The weeks `d` covers that the plan holds: its covered workout ids mapped through `weeks`.
fn covered_weeks(weeks: &BTreeMap<i64, i32>, d: &AcceptedDeviation) -> BTreeSet<i32> {
    d.covered()
        .iter()
        .filter_map(|id| weeks.get(id).copied())
        .collect()
}

/// The race workout falls on the goal race date (AC 22). The race is one with `race` in its name or a label, or a
/// RACE-kind workout with race-effort (M, T, I, R or sub-T) steps; the RACE kind alone would also take an easy run
/// that replaced the race on the goal date.
fn race_date(plan: &crate::analysed_plan::AnalysedPlan, input: &VerificationInput) -> Checked {
    let race_date = match input.race_date {
        Some(d) => d,
        None => return Checked::of(skipped(CheckNames::RACE_DATE, "no goal race date stored")),
    };
    if input.folder.start_date.is_none() {
        return Checked::of(skipped(CheckNames::RACE_DATE, NO_START));
    }
    let races: Vec<_> = plan
        .workouts
        .iter()
        .filter(|cw| {
            workout_classifier::is_labelled_race(&cw.workout)
                || (cw.kind == WorkoutKind::Race
                    && cw
                        .zone_distance_m
                        .keys()
                        .any(|z| RACE_EFFORT_ZONES.contains(z)))
        })
        .collect();
    if races.is_empty() {
        return Checked::of(fail(CheckNames::RACE_DATE, "no race workout in the folder"));
    }
    let misdated: Vec<(ProblemKey, String)> = races
        .iter()
        .filter(|cw| cw.date != race_date)
        .map(|cw| {
            let key = ProblemKey {
                check: CheckNames::RACE_DATE.to_string(),
                date: Some(cw.date),
                name: Some(cw.workout.name.clone()),
                reason: format!("workout {}, goal race {race_date}", cw.workout.id),
            };
            let text = format!(
                "workout {} '{}' on {}, goal race {race_date}",
                cw.workout.id, cw.workout.name, cw.date
            );
            (key, text)
        })
        .collect();
    keyed_list_result(
        CheckNames::RACE_DATE,
        &misdated,
        &format!("race on {race_date}"),
    )
}

/// For the applied plan, the WORKOUT events from today on match the folder's workouts from today on one-to-one by
/// (date, name) (AC 23), an event the plan record maps to one of them counted as the folder's (move SPEC AC 134). Days
/// before the requested start date are not compared, so a plan day there is never reported missing (SPEC AC 138), nor
/// after a move, days its events were not read on or that it did not leave or enter.
fn calendar(plan: &crate::analysed_plan::AnalysedPlan, input: &VerificationInput) -> Checked {
    if input.applied_plan.as_ref().and_then(|a| a.training_plan_id) != Some(input.folder.id) {
        return Checked::of(skipped(CheckNames::CALENDAR, NOT_APPLIED));
    }
    if input.folder.start_date.is_none() {
        return Checked::of(skipped(CheckNames::CALENDAR, NO_START));
    }
    let events = match &input.future_events {
        Some(e) => e,
        None => return Checked::of(skipped(CheckNames::CALENDAR, "calendar events not read")),
    };
    let read = match &input.scope {
        VerificationScope::AfterMove { event_dates, .. } => Some(event_dates),
        _ => None,
    };
    let moved_empty: BTreeSet<NaiveDate> = BTreeSet::new();
    let moved = match &input.scope {
        VerificationScope::AfterMove { moved_dates, .. } => moved_dates,
        _ => &moved_empty,
    };
    let read_start = read.map(|r| r.0);
    let read_end = read.map(|r| r.1);
    let mut from = input.today;
    if let Some(r) = input.requested_start_date {
        from = from.max(r);
    }
    if let Some(s) = read_start {
        from = from.max(s);
    }
    let compared = |date: NaiveDate| -> bool {
        date >= from
            && read_end.is_none_or(|end| date <= end)
            && (moved.is_empty() || moved.contains(&date))
    };
    let mut expected: BTreeMap<(NaiveDate, String), i32> = BTreeMap::new();
    for cw in plan.workouts.iter().filter(|cw| compared(cw.date)) {
        *expected
            .entry((cw.date, cw.workout.name.clone()))
            .or_insert(0) += 1;
    }
    let mut actual: BTreeMap<(NaiveDate, String), i32> = BTreeMap::new();
    for e in events.iter().filter(|e| {
        e.category == CalendarEvent::WORKOUT
            && compared(e.date)
            && (e.plan_folder_id == Some(input.folder.id) || input.moved_events.contains_key(&e.id))
    }) {
        *actual.entry((e.date, e.name.clone())).or_insert(0) += 1;
    }
    // Kotlin unions the two key sets and stable-sorts by date; a BTreeSet sorts by (date, name), which is the
    // deterministic reading of that union.
    let mut keys: BTreeSet<(NaiveDate, String)> = expected.keys().cloned().collect();
    keys.extend(actual.keys().cloned());
    let problems: Vec<(ProblemKey, String)> = keys
        .iter()
        .filter_map(|key| {
            let want = expected.get(key).copied().unwrap_or(0);
            let have = actual.get(key).copied().unwrap_or(0);
            let reason = if have < want {
                Some("missing")
            } else if have > want && want == 0 {
                Some("stale")
            } else if have > want {
                Some("duplicate")
            } else {
                None
            };
            reason.map(|r| {
                let pk = ProblemKey {
                    check: CheckNames::CALENDAR.to_string(),
                    date: Some(key.0),
                    name: Some(key.1.clone()),
                    reason: r.to_string(),
                };
                (pk, format!("{r} '{}' on {}", key.1, key.0))
            })
        })
        .collect();
    let total: i32 = expected.values().sum();
    keyed_list_result(
        CheckNames::CALENDAR,
        &problems,
        &format!("{total} future workouts on the calendar"),
    )
}

/// FAIL when any workout an Accept wrote is not in the folder, so no check passes on what is missing.
fn missing_target(
    name: &str,
    targets: &[PlanWorkout],
    input: &VerificationInput,
) -> Option<CheckResult> {
    let written = match &input.scope {
        VerificationScope::AfterAccept {
            written_workout_ids,
            ..
        } => written_workout_ids,
        _ => return None,
    };
    let target_ids: BTreeSet<i64> = targets.iter().map(|w| w.id).collect();
    let missing: Vec<i64> = written
        .iter()
        .filter(|id| !target_ids.contains(id))
        .copied()
        .collect();
    if missing.is_empty() {
        None
    } else {
        let id_strs: Vec<String> = missing.iter().map(|i| i.to_string()).collect();
        Some(fail(
            name,
            &format!("written workout {} not in the folder", id_strs.join(", ")),
        ))
    }
}

/// PASS with `pass_detail` when `problems` is empty, else FAIL listing them.
fn list_result(name: &str, problems: &[String], pass_detail: &str) -> CheckResult {
    if problems.is_empty() {
        result(name, true, pass_detail)
    } else {
        fail(name, &problems.join("; "))
    }
}

/// [`list_result`] of `problems`' texts, each carried with its key so it is compared by what it is, not by its text.
fn keyed_list_result(name: &str, problems: &[(ProblemKey, String)], pass_detail: &str) -> Checked {
    let texts: Vec<String> = problems.iter().map(|(_, t)| t.clone()).collect();
    let keys: BTreeSet<ProblemKey> = problems.iter().map(|(k, _)| k.clone()).collect();
    Checked {
        result: list_result(name, &texts, pass_detail),
        problems: keys,
    }
}

fn skipped(name: &str, reason: &str) -> CheckResult {
    CheckResult {
        name: name.to_string(),
        status: CheckStatus::Skipped,
        detail: reason.to_string(),
    }
}

fn result(name: &str, ok: bool, detail: &str) -> CheckResult {
    CheckResult {
        name: name.to_string(),
        status: if ok {
            CheckStatus::Pass
        } else {
            CheckStatus::Fail
        },
        detail: detail.to_string(),
    }
}

fn fail(name: &str, detail: &str) -> CheckResult {
    CheckResult {
        name: name.to_string(),
        status: CheckStatus::Fail,
        detail: detail.to_string(),
    }
}

/// The PlanType's name as Kotlin's enum spells it in a message.
fn plan_type_name(plan_type: PlanType) -> &'static str {
    match plan_type {
        PlanType::Race => "RACE",
        PlanType::Base => "BASE",
        PlanType::Maintenance => "MAINTENANCE",
        PlanType::PostRace => "POST_RACE",
    }
}

/// A `Vec<T>` as Kotlin's `List.toString()` spells it: `[a, b, c]`, or `[]` when empty.
fn kotlin_list_to_string<T: std::fmt::Display>(items: &[T]) -> String {
    let inner: Vec<String> = items.iter().map(|x| x.to_string()).collect();
    format!("[{}]", inner.join(", "))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn folder(start: Option<NaiveDate>) -> FolderSnapshot {
        FolderSnapshot {
            id: 7,
            name: "Plan".to_string(),
            start_date: start,
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    fn input(
        folder: FolderSnapshot,
        workouts: Vec<PlanWorkout>,
        today: NaiveDate,
    ) -> VerificationInput {
        let expected_workout_count = workouts.len() as i32;
        VerificationInput {
            folder,
            workouts,
            expected_workout_count,
            method: Some(TrainingMethod::Daniels(DanielsMethod::default())),
            applied_plan: None,
            requested_start_date: None,
            race_date: None,
            future_events: None,
            today,
            scope: VerificationScope::AfterCreate,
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

    /// An empty Monday-started folder reads back as a passing create: every structural check passes and the two checks
    /// that need a race date or an applied plan skip, in report order.
    #[test]
    fn an_empty_folder_reads_back_as_a_passing_create() {
        let start = d(2027, 3, 1); // a Monday
        let report = PlanVerifier::verify(&input(folder(Some(start)), Vec::new(), start));
        assert!(report.passed());
        let names: Vec<&str> = report.checks.iter().map(|c| c.name.as_str()).collect();
        assert_eq!(
            names,
            vec![
                CheckNames::WORKOUT_COUNT,
                CheckNames::START_ALIGNMENT,
                CheckNames::ID_ORDER,
                CheckNames::TITLE,
                CheckNames::DURATION,
                CheckNames::PACE_TARGET,
                CheckNames::LONG_RUN,
                CheckNames::RUN_SPIKES,
                CheckNames::RACE_DATE,
                CheckNames::CALENDAR,
            ]
        );
        let by_name = |n: &str| {
            report
                .checks
                .iter()
                .find(|c| c.name == n)
                .expect("the check ran")
        };
        assert_eq!(by_name(CheckNames::WORKOUT_COUNT).status, CheckStatus::Pass);
        assert_eq!(by_name(CheckNames::RACE_DATE).status, CheckStatus::Skipped);
        assert_eq!(by_name(CheckNames::CALENDAR).status, CheckStatus::Skipped);
    }

    /// A workout without a `workout_doc` fails the duration check, so the create does not pass.
    #[test]
    fn a_workout_without_a_doc_fails_the_duration_check() {
        let start = d(2027, 3, 1);
        let workouts = vec![PlanWorkout {
            id: 1,
            folder_id: 7,
            day: 0,
            name: "Easy".to_string(),
            description: None,
            doc: None,
        }];
        let report = PlanVerifier::verify(&input(folder(Some(start)), workouts, start));
        assert!(!report.passed());
        let duration = report
            .checks
            .iter()
            .find(|c| c.name == CheckNames::DURATION)
            .expect("the duration check ran");
        assert_eq!(duration.status, CheckStatus::Fail);
        assert_eq!(duration.detail, "workout 1 has no workout_doc");
    }
}
