//! What moving a plan workout to another date is checked against, before anything is written —
//! MoveCheck.kt. Kotlin's `object MoveCheck` becomes this module's free functions; its `internal`
//! members are `pub` (the crate is a library), per the repo's standing convention.

use crate::num::KotlinSum;
use chrono::{Datelike, Duration, NaiveDate};
use std::collections::{BTreeMap, BTreeSet};

use indexmap::{IndexMap, IndexSet};
use std::ops::RangeInclusive;

use crate::analysed_plan::AnalysedPlan;
use crate::availabilities;
use crate::availability::Availability;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_span::{CalendarSpan, EventSpans};
use crate::classified_workout::ClassifiedWorkout;
use crate::date_format::format_display_date;
use crate::date_stretch::days_between_long;
use crate::hard_days::{self, WorkoutKind};
use crate::hard_days_spacing;
use crate::move_labels::MoveLabels;
use crate::move_violation_line::move_violation_line;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::{self, ProgressionBasis};
use crate::rule_table::{FindingDetail, PlanFinding};
use crate::rules_engine;
use crate::span_kind::SpanKind;
use crate::taper_shape::RaceWeekShape;
use crate::time_format::count_of;
use crate::training_method::TrainingMethod;
use crate::volume_format;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_classifier;
use crate::workout_model::{VolumeUnit, Zone};

/// What moving plan workout `source_workout_id` of `plan` to `destination` is checked against
/// (move SPEC AC 30–64): the athlete's `today`, whether their time zone is known
/// (`time_zone_valid`) and whether they have completed a run today (`completed_run_today`);
/// their SICK, INJURED and HOLIDAY spans and away periods (`calendar_spans`) and their RACE_A,
/// RACE_B and RACE_C events (`race_events`); the plan's `race_date`, stored `intent` and whether
/// its record is `external`; and what its rule-table checks hold it to: `runs_per_week`, the
/// `effective_ceiling` and the progression `basis`.
#[derive(Debug, Clone)]
pub struct MoveCheckInput {
    pub plan: AnalysedPlan,
    pub source_workout_id: i64,
    pub destination: NaiveDate,
    pub today: NaiveDate,
    pub time_zone_valid: bool,
    pub completed_run_today: bool,
    pub calendar_spans: Vec<CalendarSpan>,
    pub race_events: Vec<CalendarEvent>,
    pub race_date: Option<NaiveDate>,
    pub intent: PlanIntent,
    pub external: bool,
    pub runs_per_week: i32,
    pub effective_ceiling: Option<f64>,
    pub basis: ProgressionBasis,
}

/// One moved session: workout `workout_id`'s session, titled `title`, moves from `from` into slot
/// `receiving_workout_id` on `to`. A move's session stays in its own slot; a swap's two sessions
/// exchange slots.
#[derive(Debug, Clone, PartialEq)]
pub struct MoveChange {
    pub workout_id: i64,
    pub receiving_workout_id: i64,
    pub title: String,
    pub from: NaiveDate,
    pub to: NaiveDate,
}

/// A rule the move breaks, which an accepted deviation may override: its `label`, a one-line
/// `reason`, for a rule-table violation the Monday of its week and the workouts its rule's findings
/// there are about (`targets`, each on its date in the moved plan), and the receiving slots of the
/// moved sessions it concerns. Its warning tag says the `problem`.
#[derive(Debug, Clone, PartialEq)]
pub struct MoveViolation {
    pub label: String,
    pub reason: String,
    pub week_monday: Option<NaiveDate>,
    pub workout_ids: IndexSet<i64>,
    pub targets: IndexMap<i64, NaiveDate>,
    pub problem: String,
}

impl MoveViolation {
    /// A new violation; `week_monday`, `workout_ids` and `targets` default to empty, and `problem`
    /// to the label. Set them with struct update, as the Kotlin named arguments do.
    pub fn new(label: &str, reason: &str) -> Self {
        Self {
            label: label.to_string(),
            reason: reason.to_string(),
            week_monday: None,
            workout_ids: IndexSet::new(),
            targets: IndexMap::new(),
            problem: label.to_string(),
        }
    }
}

/// The planned volume of the Monday–Sunday week starting `monday`, in the plan method's unit,
/// `before` and `after` the move.
#[derive(Debug, Clone, PartialEq)]
pub struct MoveWeekVolume {
    pub monday: NaiveDate,
    pub before: f64,
    pub after: f64,
}

/// A move's verdict: the plan as it would be (`resulting_plan`, null when the move cannot be laid
/// out), each moved session, the `hard_blocks` that forbid it whatever is accepted, the `violations`
/// an accepted deviation may override, and the volume of each week a moved session leaves or enters.
#[derive(Debug, Clone)]
pub struct MoveCheckResult {
    pub resulting_plan: Option<AnalysedPlan>,
    pub changes: Vec<MoveChange>,
    pub hard_blocks: Vec<String>,
    pub violations: Vec<MoveViolation>,
    pub week_volumes: Vec<MoveWeekVolume>,
}

/// What the plan-check rules hold a plan to when a user's change is checked ([`new_findings`]).
#[derive(Debug, Clone)]
pub struct RuleTableInput {
    pub today: NaiveDate,
    pub runs_per_week: i32,
    pub effective_ceiling: Option<f64>,
    pub race_date: Option<NaiveDate>,
    pub basis: ProgressionBasis,
    pub external: bool,
    pub intent: PlanIntent,
}

pub const RACE_FIXED: &str = "The race is fixed.";
pub const RAN_TODAY: &str = "You've already run today; today's workout stays.";
pub const NO_TIME_ZONE: &str = "Set your time zone in intervals.icu to move workouts.";
pub const PAST: &str = "Dates before today can't be changed.";
const CROWDED: &str = "That day has more than one workout; choose another day.";
pub const NOT_IN_PLAN: &str = "That workout is not in this plan.";
const NO_START: &str = "This plan's folder has no start date.";
const SAME_DAY: &str = "The workout is already on that day.";
pub const UNAVAILABLE_DAY: &str = MoveLabels::UNAVAILABLE_DAY;
pub const LIMITED_DAY: &str = MoveLabels::LIMITED_DAY;
const BACK_TO_BACK: &str = "Back-to-back hard days";
const DOWN_WEEK: &str = "Down week";
pub const RACE_TAPER: &str = MoveLabels::RACE_TAPER;
// How an away period without a note is named.
const AWAY_NAME: &str = "Away";

/// Checks a move of one plan workout to another date, or its swap with the one workout already
/// there, before anything is written (move SPEC AC 30–64). Pure: the caller reads every input,
/// including today.
pub fn check(input: &MoveCheckInput) -> MoveCheckResult {
    // Without the athlete's own date, neither today nor the past is known.
    if !input.time_zone_valid {
        return blocked(NO_TIME_ZONE);
    }
    let Some(start) = input.plan.folder.start_date else {
        return blocked(NO_START);
    };
    // Both plans are classified alike, so only the move separates their findings.
    let workouts: Vec<PlanWorkout> = input
        .plan
        .workouts
        .iter()
        .map(|cw| cw.workout.clone())
        .collect();
    let current = reclassify(&input.plan, &workouts, input.race_date, input.external);
    let Some(source) = current
        .workouts
        .iter()
        .find(|cw| cw.workout.id == input.source_workout_id)
    else {
        return blocked(NOT_IN_PLAN);
    };
    let destination = input.destination;
    if destination == source.date {
        return blocked(SAME_DAY);
    }
    let race_day = input
        .race_date
        .filter(|_| input.intent.plan_type.has_race());
    let holders: Vec<&ClassifiedWorkout> = current
        .workouts
        .iter()
        .filter(|cw| cw.date == destination)
        .collect();
    let blocks = hard_blocks(input, &current, source, &holders, race_day);
    if holders.len() > 1 {
        return MoveCheckResult {
            resulting_plan: None,
            changes: Vec::new(),
            hard_blocks: blocks,
            violations: Vec::new(),
            week_volumes: Vec::new(),
        };
    }
    let partner = holders.first().copied();

    let (workouts, changes) = laid_out(&current, source, partner, destination);
    let moved = reclassify(&input.plan, &workouts, input.race_date, input.external);
    let sessions: Vec<&ClassifiedWorkout> = changes
        .iter()
        .map(|change| {
            moved
                .workouts
                .iter()
                .find(|cw| cw.workout.id == change.receiving_workout_id)
                .expect("a moved session is in the moved plan")
        })
        .collect();
    let mut violations: Vec<MoveViolation> = Vec::new();
    for session in sessions.iter().copied() {
        violations.extend(availability(input, &moved, session));
        violations.extend(down_week(input, start, session));
        violations.extend(taper(
            &moved.method,
            session,
            race_day,
            input.intent.race_week.as_ref(),
        ));
    }
    violations.extend(spacing(&moved, &sessions));
    violations.extend(rule_table(input, &current, &moved, &sessions));
    // Calendar Monday weeks, as the rule-table violations are keyed, whatever weekday the folder
    // starts on.
    let mut mondays: Vec<NaiveDate> = changes
        .iter()
        .flat_map(|c| [c.from, c.to])
        .map(monday_on_or_before)
        .collect();
    mondays.sort();
    mondays.dedup();
    let week_volumes: Vec<MoveWeekVolume> = mondays
        .iter()
        .map(|&m| MoveWeekVolume {
            monday: m,
            before: volume_in_week_of(&current, m),
            after: volume_in_week_of(&moved, m),
        })
        .collect();
    MoveCheckResult {
        resulting_plan: Some(moved),
        changes,
        hard_blocks: blocks,
        violations,
        week_volumes,
    }
}

/// The days `plan`, which holds a workout, may hold one on (AC 13, 32–34): from its requested
/// start, else its first workout, through `race_day`, a Race plan's race, else its last workout.
pub fn plan_range(plan: &AnalysedPlan, race_day: Option<NaiveDate>) -> RangeInclusive<NaiveDate> {
    // Dates are unique in a plan, so the min/max tie-break is moot; the strict comparisons keep
    // Kotlin's first-minimum / last-maximum reading.
    let first = plan.requested_start_date.unwrap_or_else(|| {
        plan.workouts
            .iter()
            .map(|cw| cw.date)
            .min()
            .expect("a plan has workouts")
    });
    let last = race_day.unwrap_or_else(|| {
        plan.workouts
            .iter()
            .map(|cw| cw.date)
            .max()
            .expect("a plan has workouts")
    });
    first..=last
}

/// The planned volume of the Monday–Sunday week starting `monday`.
pub fn volume_in_week_of(plan: &AnalysedPlan, monday: NaiveDate) -> f64 {
    plan.workouts
        .iter()
        .filter(|cw| monday_on_or_before(cw.date) == monday)
        .map(|cw| cw.volume)
        .kotlin_sum()
}

fn blocked(block: &str) -> MoveCheckResult {
    MoveCheckResult {
        resulting_plan: None,
        changes: Vec::new(),
        hard_blocks: vec![block.to_string()],
        violations: Vec::new(),
        week_volumes: Vec::new(),
    }
}

/// The absolute limits (AC 30–38): the past, the plan's range from its requested start (else first
/// workout) to its race (else last workout), the race and race days, a day already holding two
/// workouts, and today once the athlete has run.
#[allow(clippy::too_many_arguments)]
fn hard_blocks(
    input: &MoveCheckInput,
    plan: &AnalysedPlan,
    source: &ClassifiedWorkout,
    holders: &[&ClassifiedWorkout],
    race_day: Option<NaiveDate>,
) -> Vec<String> {
    let destination = input.destination;
    let today = input.today;
    let range = plan_range(plan, race_day);
    let first = *range.start();
    let last = *range.end();
    let mut blocks: Vec<String> = Vec::new();
    if source.date < today || destination < today {
        blocks.push(PAST.to_string());
    }
    if destination < first {
        blocks.push(format!(
            "Before the plan's start ({})",
            format_display_date(first)
        ));
    }
    if destination > last {
        blocks.push(format!(
            "After the plan's end ({})",
            format_display_date(last)
        ));
    }
    if race_day == Some(destination)
        || holders.iter().any(|h| h.kind == WorkoutKind::Race)
        || source.kind == WorkoutKind::Race
    {
        blocks.push(RACE_FIXED.to_string());
    }
    for event in &input.race_events {
        if event.date <= destination && destination <= event.last_date {
            blocks.push(format!("Race day ({})", event.name));
        }
    }
    if holders.len() > 1 {
        blocks.push(CROWDED.to_string());
    }
    if input.completed_run_today && (source.date == today || destination == today) {
        blocks.push(RAN_TODAY.to_string());
    }
    blocks
}

/// `plan`'s workouts with `source`'s session on `destination`, and each session moved: a move
/// changes `source`'s day; a swap with `partner` keeps both slots' ids and days and exchanges their
/// sessions (REQUEST decision 2). Kotlin's `it === source` reference identity becomes a workout-id
/// comparison — ids are unique in a plan, per the repo's standing convention.
fn laid_out(
    plan: &AnalysedPlan,
    source: &ClassifiedWorkout,
    partner: Option<&ClassifiedWorkout>,
    destination: NaiveDate,
) -> (Vec<PlanWorkout>, Vec<MoveChange>) {
    let s = &source.workout;
    if partner.is_none() {
        let day = s.day + days_between_long(source.date, destination) as i32;
        let workouts: Vec<PlanWorkout> = plan
            .workouts
            .iter()
            .map(|cw| {
                if cw.workout.id == source.workout.id {
                    let mut w = s.clone();
                    w.day = day;
                    w
                } else {
                    cw.workout.clone()
                }
            })
            .collect();
        return (
            workouts,
            vec![MoveChange {
                workout_id: s.id,
                receiving_workout_id: s.id,
                title: s.name.clone(),
                from: source.date,
                to: destination,
            }],
        );
    }
    let p = &partner.expect("a partner is present").workout;
    let workouts: Vec<PlanWorkout> = plan
        .workouts
        .iter()
        .map(|cw| {
            if cw.workout.id == source.workout.id {
                holding(s, p)
            } else if cw.workout.id == p.id {
                holding(p, s)
            } else {
                cw.workout.clone()
            }
        })
        .collect();
    (
        workouts,
        vec![
            MoveChange {
                workout_id: s.id,
                receiving_workout_id: p.id,
                title: s.name.clone(),
                from: source.date,
                to: destination,
            },
            MoveChange {
                workout_id: p.id,
                receiving_workout_id: s.id,
                title: p.name.clone(),
                from: destination,
                to: source.date,
            },
        ],
    )
}

/// This slot holding `other`'s session: its name, description and steps.
fn holding(slot: &PlanWorkout, other: &PlanWorkout) -> PlanWorkout {
    PlanWorkout {
        id: slot.id,
        folder_id: slot.folder_id,
        day: slot.day,
        name: other.name.clone(),
        description: other.description.clone(),
        doc: other.doc.clone(),
    }
}

/// `workouts` classified as `plan` was: its method, bands or paces, requested start, unit and
/// measure, as an `external` plan or not.
pub fn reclassify(
    plan: &AnalysedPlan,
    workouts: &[PlanWorkout],
    race_date: Option<NaiveDate>,
    external: bool,
) -> AnalysedPlan {
    match &plan.bands {
        Some(bands) => workout_classifier::classify_with_bands(
            &plan.folder,
            workouts,
            &plan.method,
            Some(bands),
            race_date,
            plan.requested_start_date,
            external,
            plan.distance_unit,
            plan.walks_counted,
        ),
        None => workout_classifier::classify(
            &plan.folder,
            workouts,
            &plan.method,
            race_date,
            &plan.paces,
            plan.requested_start_date,
            external,
            plan.distance_unit,
            plan.walks_counted,
        ),
    }
}

/// The availability of moved `session`'s date (AC 39–44), resolved as the plan logic resolves it.
fn availability(
    input: &MoveCheckInput,
    plan: &AnalysedPlan,
    session: &ClassifiedWorkout,
) -> Vec<MoveViolation> {
    let date = session.date;
    let title = session.workout.name.clone();
    let day = availabilities::resolve(&input.calendar_spans, date);
    if day.availability == Availability::Unavailable {
        let span = *EventSpans::covering(&input.calendar_spans, date)
            .iter()
            .find(|s| s.effective_availability() == Availability::Unavailable)
            .expect("an unavailable day has a covering span");
        let name = if span.kind == SpanKind::Away {
            span.note.clone().unwrap_or_else(|| AWAY_NAME.to_string())
        } else {
            span.name.clone()
        };
        let mut violation = MoveViolation::new(
            UNAVAILABLE_DAY,
            &format!("{title} on {}, in {name}", format_display_date(date)),
        );
        violation.workout_ids.insert(session.workout.id);
        return vec![violation];
    }
    let empty_weekdays: BTreeMap<u32, Option<i32>> = BTreeMap::new();
    let weekdays = if input.external {
        &empty_weekdays
    } else {
        &input.intent.limited_weekdays
    };
    let day_num = date.weekday().num_days_from_monday();
    let weekday_limited = weekdays.contains_key(&day_num);
    if day.availability != Availability::Limited && !weekday_limited {
        return Vec::new();
    }
    let cap_sec: Option<i32> = [day.cap_sec, weekdays.get(&day_num).copied().flatten()]
        .into_iter()
        .flatten()
        .min();
    let reason = match session.kind {
        WorkoutKind::Quality | WorkoutKind::Long => Some(format!(
            "{title} on {}, a limited day",
            format_display_date(date)
        )),
        WorkoutKind::Easy => {
            let cap = cap_sec.and_then(|c| cap_volume(plan, c));
            if cap_sec.is_none() {
                None
            } else if cap.is_none() {
                Some(format!(
                    "{title} on {}, a limited day whose cap it cannot be sized against",
                    format_display_date(date)
                ))
            } else if session.volume > cap.expect("a cap is present") + VOLUME_EPSILON {
                Some(format!(
                    "{title} on {} is over the limited day's {} cap",
                    format_display_date(date),
                    volume_format::format_volume(
                        &plan.method,
                        cap.expect("a cap is present"),
                        plan.distance_unit
                    )
                ))
            } else {
                None
            }
        }
        WorkoutKind::Race => None,
    };
    match reason {
        Some(reason) => {
            let mut violation = MoveViolation::new(LIMITED_DAY, &reason);
            violation.workout_ids.insert(session.workout.id);
            vec![violation]
        }
        None => Vec::new(),
    }
}

/// A limited day's `cap_sec` in `plan`'s unit, as `ProgressionRule.capVolume` sizes it; null for
/// distance without an easy pace.
fn cap_volume(plan: &AnalysedPlan, cap_sec: i32) -> Option<f64> {
    let unit = plan.method.volume_unit();
    let e_slow = plan
        .bands
        .as_ref()
        .map(|b| b.e.slow_sec_per_mi)
        .or_else(|| plan.paces.get(&Zone::E).map(|p| p.slow_sec_per_mi));
    if unit == VolumeUnit::DistanceM && e_slow.is_none() {
        return None;
    }
    Some(
        progression_rule::cap_volume(cap_sec, unit, e_slow.unwrap_or(0.0), plan.distance_unit)
            as f64
            * progression_rule::rounding_unit(unit, plan.distance_unit),
    )
}

/// A session moved into a down week the generated plan's record names (AC 52); an external plan has
/// none (AC 63).
fn down_week(
    input: &MoveCheckInput,
    start: NaiveDate,
    session: &ClassifiedWorkout,
) -> Vec<MoveViolation> {
    if input.external
        || session.kind != WorkoutKind::Quality
        || !input.intent.down_week_indexes.contains(&session.week_index)
    {
        return Vec::new();
    }
    let monday = start + Duration::weeks(session.week_index as i64);
    let mut violation = MoveViolation::new(
        DOWN_WEEK,
        &format!(
            "{} in the down week of {}",
            session.workout.name,
            format_display_date(monday)
        ),
    );
    violation.workout_ids.insert(session.workout.id);
    vec![violation]
}

/// A long run or session moved inside its window before the race (AC 53–55), as AwayRule's `fits`
/// judges it.
fn taper(
    method: &TrainingMethod,
    session: &ClassifiedWorkout,
    race_day: Option<NaiveDate>,
    race_week: Option<&RaceWeekShape>,
) -> Vec<MoveViolation> {
    let Some(race) = race_day else {
        return Vec::new();
    };
    if hard_days::race_window(method, session.kind, race_week).is_none() {
        return Vec::new();
    }
    if !hard_days::in_race_window(method, session.kind, session.date, race, race_week) {
        return Vec::new();
    }
    let days = days_between_long(session.date, race);
    let window =
        hard_days::race_window(method, session.kind, race_week).expect("a window is present");
    let mut violation = MoveViolation::new(
        RACE_TAPER,
        &format!(
            "{} on {}, {} before the race (none within {})",
            session.workout.name,
            format_display_date(session.date),
            count_of(days, "day"),
            count_of(window, "day")
        ),
    );
    violation.workout_ids.insert(session.workout.id);
    vec![violation]
}

/// Each long run or session next to another one, only where one of the pair is a moved session
/// (AC 45–50). A pair is listed once.
fn spacing(plan: &AnalysedPlan, sessions: &[&ClassifiedWorkout]) -> Vec<MoveViolation> {
    let mut pairs: Vec<IndexSet<i64>> = Vec::new();
    for session in sessions
        .iter()
        .copied()
        .filter(|s| hard_days::is_hard(s.kind))
    {
        for other in plan.workouts.iter() {
            if hard_days_spacing::hard_days_next_to(session, other) {
                let mut set = IndexSet::new();
                set.insert(session.workout.id);
                set.insert(other.workout.id);
                if !pairs.contains(&set) {
                    pairs.push(set);
                }
            }
        }
    }
    let session_ids: BTreeSet<i64> = sessions.iter().map(|s| s.workout.id).collect();
    pairs
        .iter()
        .map(|ids| {
            let mut pair: Vec<&ClassifiedWorkout> = plan
                .workouts
                .iter()
                .filter(|cw| ids.contains(&cw.workout.id))
                .collect();
            pair.sort_by_key(|cw| cw.date);
            let a = pair[0];
            let b = pair[1];
            let mut violation = MoveViolation::new(
                BACK_TO_BACK,
                &format!(
                    "{} on {} and {} on {}",
                    a.workout.name,
                    format_display_date(a.date),
                    b.workout.name,
                    format_display_date(b.date)
                ),
            );
            violation.workout_ids = ids
                .iter()
                .filter(|id| session_ids.contains(id))
                .copied()
                .collect();
            violation
        })
        .collect()
}

/// Each plan-check rule finding of the `moved` plan in a week where the `current` plan has none of
/// that rule (AC 56, 57), as [`new_findings`] lists them.
fn rule_table(
    input: &MoveCheckInput,
    current: &AnalysedPlan,
    moved: &AnalysedPlan,
    sessions: &[&ClassifiedWorkout],
) -> Vec<MoveViolation> {
    let concerns = |finding: &PlanFinding, _detail: &FindingDetail| -> IndexSet<i64> {
        let filtered: Vec<i64> = sessions
            .iter()
            .copied()
            .filter(|s| finding.week_monday == Some(monday_on_or_before(s.date)))
            .map(|s| s.workout.id)
            .collect();
        if filtered.is_empty() {
            sessions.iter().map(|s| s.workout.id).collect()
        } else {
            filtered.into_iter().collect()
        }
    };
    new_findings(&to_rule_table(input), current, moved, &concerns)
}

fn to_rule_table(input: &MoveCheckInput) -> RuleTableInput {
    RuleTableInput {
        today: input.today,
        runs_per_week: input.runs_per_week,
        effective_ceiling: input.effective_ceiling,
        race_date: input.race_date,
        basis: input.basis.clone(),
        external: input.external,
        intent: input.intent.clone(),
    }
}

/// Each plan-check rule finding of the `changed` plan in a week where the `current` plan has none
/// of that rule (move SPEC AC 56, 57; availability SPEC AC 89), labelled with the rule's check
/// name. It concerns the workouts `concerns` gives for it, and targets the workouts the rule's
/// suggestions there are about.
pub fn new_findings(
    input: &RuleTableInput,
    current: &AnalysedPlan,
    changed: &AnalysedPlan,
    concerns: &dyn Fn(&PlanFinding, &FindingDetail) -> IndexSet<i64>,
) -> Vec<MoveViolation> {
    let plan_basis = if input.external {
        None
    } else {
        Some(input.basis.clone())
    };
    let findings = |plan: &AnalysedPlan| {
        rules_engine::plan_finding_targets(
            plan,
            input.today,
            input.runs_per_week,
            input.effective_ceiling,
            input.race_date,
            &input.basis,
            plan_basis.clone(),
            &input.intent,
            // A down week, planned lighter, excuses none of the user's changes to it (QA-4).
            false,
        )
    };
    let before: Vec<PlanFinding> = findings(current).into_iter().map(|(f, _)| f).collect();
    let after: Vec<(PlanFinding, FindingDetail)> = findings(changed);
    let mut new: Vec<(PlanFinding, FindingDetail)> = after
        .into_iter()
        .filter(|(f, _)| !before.contains(f))
        .collect();
    // Kotlin sorts by rule ordinal then week (nulls first); PlanFinding's derived Ord is exactly
    // (rule declaration order, week with None first).
    new.sort_by(|a, b| a.0.cmp(&b.0));
    new.into_iter()
        .map(|(finding, detail)| {
            let monday = finding.week_monday;
            let mut violation = MoveViolation::new(
                &finding
                    .rule
                    .check_name_for(&input.intent)
                    .expect("a checked rule has a check name"),
                &violation_line(monday, &detail.reasons),
            );
            violation.week_monday = monday;
            violation.workout_ids = concerns(&finding, &detail);
            violation.targets = detail.workouts.clone();
            let problem = problem_sentence(&detail.problems);
            violation.problem = if problem.is_empty() {
                finding
                    .rule
                    .violation_for(&input.intent)
                    .expect("a checked rule has a violation")
            } else {
                problem
            };
            violation
        })
        .collect()
}

/// A rule-table violation's line under its tag (QA-22).
pub fn violation_line(monday: Option<NaiveDate>, reasons: &[String]) -> String {
    move_violation_line(monday, reasons)
}

/// Kotlin's `String.replaceFirstChar(Char::lowercase)`, keeping a multi-char lowercase (ß → ss).
fn first_char_lowercase(text: &str) -> String {
    let mut chars = text.chars();
    match chars.next() {
        Some(c) => c.to_lowercase().collect::<String>() + chars.as_str(),
        None => String::new(),
    }
}

/// One sentence of the limits a finding breaks, in the order its suggestions first named them (Kotlin's
/// `linkedSetOf`): "Weekly volume above the ceiling; run above the safe build rate".
fn problem_sentence(problems: &indexmap::IndexSet<String>) -> String {
    problems
        .iter()
        .enumerate()
        .map(|(i, problem)| {
            if i == 0 {
                problem.clone()
            } else {
                first_char_lowercase(problem)
            }
        })
        .collect::<Vec<_>>()
        .join("; ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::plan_type::PlanType;
    use crate::training_method::DanielsMethod;
    use crate::workout_model::DistanceUnit;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `MoveCheckCommonTest.kt`.
    #[test]
    fn a_findings_problems_read_in_the_order_first_named_not_alphabetically() {
        let problems: indexmap::IndexSet<String> = [
            "Weekly volume above the ceiling".to_string(),
            "Run above the safe build rate".to_string(),
        ]
        .into_iter()
        .collect();
        assert_eq!(
            "Weekly volume above the ceiling; run above the safe build rate",
            problem_sentence(&problems)
        );
    }

    #[test]
    fn a_swap_preserves_slots_and_a_completed_run_blocks_changes_today() {
        let start = d(2027, 3, 1);
        let next = d(2027, 3, 2);
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let workouts = vec![
            PlanWorkout {
                id: 1,
                folder_id: 10,
                day: 0,
                name: "First".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 2,
                folder_id: 10,
                day: 1,
                name: "Second".to_string(),
                description: None,
                doc: None,
            },
        ];
        let plan = workout_classifier::classify(
            &folder,
            &workouts,
            &TrainingMethod::Daniels(DanielsMethod::default()),
            None,
            &workout_classifier::labelled_paces(&workouts),
            None,
            false,
            DistanceUnit::MI,
            false,
        );
        let input = MoveCheckInput {
            plan,
            source_workout_id: 1,
            destination: next,
            today: start,
            time_zone_valid: true,
            completed_run_today: false,
            calendar_spans: Vec::new(),
            race_events: Vec::new(),
            race_date: None,
            intent: PlanIntent {
                plan_type: PlanType::Base,
                ..PlanIntent::NONE
            },
            external: false,
            runs_per_week: 3,
            effective_ceiling: None,
            basis: ProgressionBasis::default(),
        };
        let result = check(&input);
        assert_eq!(
            vec![
                MoveChange {
                    workout_id: 1,
                    receiving_workout_id: 2,
                    title: "First".to_string(),
                    from: start,
                    to: next,
                },
                MoveChange {
                    workout_id: 2,
                    receiving_workout_id: 1,
                    title: "Second".to_string(),
                    from: next,
                    to: start,
                },
            ],
            result.changes
        );
        assert!(check(&MoveCheckInput {
            completed_run_today: true,
            ..input.clone()
        })
        .hard_blocks
        .contains(&RAN_TODAY.to_string()));
        let deletion = crate::delete_check::DeleteCheckInput {
            plan: input.plan.clone(),
            workout_id: 1,
            today: start,
            completed_run_today: true,
            race_date: None,
            intent: PlanIntent {
                plan_type: PlanType::Base,
                ..PlanIntent::NONE
            },
            external: false,
            runs_per_week: 3,
            effective_ceiling: None,
            basis: ProgressionBasis::default(),
        };
        assert!(crate::delete_check::check(&deletion)
            .hard_blocks
            .contains(&RAN_TODAY.to_string()));
        assert_eq!(
            vec![NO_TIME_ZONE.to_string()],
            check(&MoveCheckInput {
                time_zone_valid: false,
                ..input.clone()
            })
            .hard_blocks
        );
    }
}
