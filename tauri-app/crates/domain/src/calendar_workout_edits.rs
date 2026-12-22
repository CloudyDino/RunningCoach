//! The hard blocks and findings of moving or deleting a calendar workout that is not part of a
//! plan — CalendarWorkoutEdits.kt. Kotlin's `object LooseEdits` becomes this module's free
//! functions; the file keeps its name, the object keeps its name.

use chrono::NaiveDate;
use std::collections::BTreeSet;

use crate::calendar_event::CalendarEvent;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_workouts::CalendarWorkouts;
use crate::constants::RUN_TYPES;
use crate::date_format::format_short_date;
use crate::move_check::{self, MoveChange};
use crate::plan_workout::PlanWorkout;
use crate::rule::Rule;
use crate::rule_ids::RuleIds;
use crate::suggestion::Suggestion;
use crate::volume_rules;
use crate::workout_classifier;

/// What a move or deletion of a calendar workout that is not part of a plan
/// ([`CalendarWorkouts::is_loose`]) is checked against: the workout's `event`; the `destination` of
/// a move, null for a deletion; the athlete's `events` read over the event's date and the
/// destination; the events a plan record maps to its moved workouts (`planned`); the athlete's own
/// `today`, null without a valid time zone; and whether they have a run dated today (`ran_today`).
#[derive(Debug, Clone)]
pub struct LooseEditInput {
    pub event: CalendarEvent,
    pub destination: Option<NaiveDate>,
    pub events: Vec<CalendarEvent>,
    pub planned: BTreeSet<i64>,
    pub today: Option<NaiveDate>,
    pub ran_today: bool,
}

/// A checked move or deletion of a calendar workout: the `hard_blocks` that forbid it, the loose
/// workout on the destination it swaps with (`partner`, null for a move into a free day or a
/// deletion), and the sessions it moves (`changes`, each an event moving itself).
#[derive(Debug, Clone)]
pub struct LooseEditCheck {
    pub hard_blocks: Vec<String>,
    pub partner: Option<CalendarEvent>,
    pub changes: Vec<MoveChange>,
}

/// How a calendar workout is labelled where it is moved or deleted.
pub const LABEL: &str = "Calendar workout, not part of a plan";
pub const NOT_LOOSE: &str = "This workout is part of a plan now; refresh the calendar.";
pub const SAME_DAY: &str = "The workout is already on that day.";
pub const OCCUPIED: &str = "That day already has a workout; choose another day.";
pub const PLAN_SWAP: &str =
    "That day holds a plan workout, which a calendar workout can't swap with yet; choose another day.";
pub const NO_TIME_ZONE_DELETE: &str = "Set your time zone in intervals.icu to delete workouts.";
const RACE_CATEGORIES: &[&str] = &[
    CalendarEvent::RACE_A,
    CalendarEvent::RACE_B,
    CalendarEvent::RACE_C,
];
const BACK_TO_BACK: &str = "Back-to-back hard days";

/// Whether loose `event` reads as a race, which is fixed: named or labelled a race, or dated on a
/// race event's day among `events` (a RACE_A/B/C event of a run type or none), as
/// [`CalendarWorkouts::schedule`] reads it (review RR-2).
pub fn is_race(event: &CalendarEvent, events: &[CalendarEvent]) -> bool {
    let workout = PlanWorkout {
        id: event.id,
        folder_id: CalendarWorkouts::FOLDER_ID,
        day: 0,
        name: event.name.clone(),
        description: event.description.clone(),
        doc: event.doc.clone(),
    };
    workout_classifier::is_labelled_race(&workout)
        || events.iter().any(|it| {
            RACE_CATEGORIES.contains(&it.category.as_str())
                && (it.r#type.is_none()
                    || it.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t)))
                && it.date == event.date
        })
}

/// `input` checked: without a time zone nothing else is judged; else the workout must still be
/// loose and not a race, neither it nor the destination before today, neither today once the
/// athlete has run, and the destination no RACE_A/B/C day, no race workout's day and holding no
/// WORKOUT but one loose workout, which it swaps with.
pub fn check(input: &LooseEditInput) -> LooseEditCheck {
    let event = &input.event;
    let Some(today) = input.today else {
        return LooseEditCheck {
            hard_blocks: vec![no_timezone(input)],
            partner: None,
            changes: Vec::new(),
        };
    };
    let to = input.destination;
    let mut partner: Option<CalendarEvent> = None;
    let mut blocks: Vec<String> = Vec::new();
    if !CalendarWorkouts::is_loose(event, &input.planned) {
        blocks.push(NOT_LOOSE.to_string());
    }
    if is_race(event, &input.events) {
        blocks.push(move_check::RACE_FIXED.to_string());
    }
    if event.date < today || to.is_some_and(|t| t < today) {
        blocks.push(move_check::PAST.to_string());
    }
    if input.ran_today && (event.date == today || to == Some(today)) {
        blocks.push(move_check::RAN_TODAY.to_string());
    }
    if let Some(to) = to {
        if to == event.date {
            blocks.push(SAME_DAY.to_string());
        }
        let front = landing(input, to, &[event.id]);
        for name in &front.race_names {
            blocks.push(format!("Race day ({name})"));
        }
        let single = match front.holders.len() {
            1 => Some(front.holders[0]),
            _ => None,
        };
        if !(front.holders.is_empty() || front.races) {
            if let Some(single) = single {
                if CalendarWorkouts::is_loose(single, &input.planned) {
                    partner = Some(single.clone());
                } else if is_planned(single, &input.planned) {
                    blocks.push(PLAN_SWAP.to_string());
                } else {
                    blocks.push(OCCUPIED.to_string());
                }
            } else {
                blocks.push(OCCUPIED.to_string());
            }
        }
        // The partner lands on the workout's own day, which must take it as a destination would,
        // with only the two moving; its refusals name that day, not the one chosen (review RR-1).
        if let Some(p) = &partner {
            let back = landing(input, event.date, &[event.id, p.id]);
            for name in &back.race_names {
                blocks.push(swap_onto_race(p, event.date, name));
            }
            if !(back.holders.is_empty() || back.races) {
                if back.holders.iter().any(|it| is_planned(it, &input.planned)) {
                    blocks.push(swap_onto(p, event.date, "a plan workout"));
                } else {
                    blocks.push(swap_onto(p, event.date, "another workout"));
                }
            }
        }
    }
    // Kotlin's `.distinct()` keeps the first occurrence of each block.
    let mut seen_blocks: BTreeSet<String> = BTreeSet::new();
    blocks.retain(|b| seen_blocks.insert(b.clone()));
    let changes = to
        .map(|destination| {
            let mut changes = vec![MoveChange {
                workout_id: event.id,
                receiving_workout_id: event.id,
                title: event.name.clone(),
                from: event.date,
                to: destination,
            }];
            if let Some(p) = &partner {
                changes.push(MoveChange {
                    workout_id: p.id,
                    receiving_workout_id: p.id,
                    title: p.name.clone(),
                    from: destination,
                    to: event.date,
                });
            }
            changes
        })
        .unwrap_or_default();
    LooseEditCheck {
        hard_blocks: blocks,
        partner,
        changes,
    }
}

/// Why a swap is refused when its `partner` would land on `day`, the workout's own, which holds
/// `what`.
pub fn swap_onto(partner: &CalendarEvent, day: NaiveDate, what: &str) -> String {
    format!(
        "Swapping would put {} on {}, which holds {what}; move this workout to a free day instead.",
        partner.name,
        format_short_date(day)
    )
}

/// Why a swap is refused when its `partner` would land on `day`, the workout's own, a race day of
/// `race`.
pub fn swap_onto_race(partner: &CalendarEvent, day: NaiveDate, race: &str) -> String {
    format!(
        "Swapping would put {} on a race day ({race}, {}); move this workout to a free day instead.",
        partner.name,
        format_short_date(day)
    )
}

/// What `day` holds for a workout landing on it, the events in `moving` left out.
fn landing<'a>(input: &'a LooseEditInput, day: NaiveDate, moving: &[i64]) -> Landing<'a> {
    let race_events: Vec<&CalendarEvent> = input
        .events
        .iter()
        .filter(|it| {
            RACE_CATEGORIES.contains(&it.category.as_str()) && it.date <= day && day <= it.last_date
        })
        .collect();
    let holders: Vec<&CalendarEvent> = input
        .events
        .iter()
        .filter(|it| {
            it.category == CalendarEvent::WORKOUT && it.date == day && !moving.contains(&it.id)
        })
        .collect();
    let races: Vec<&CalendarEvent> = holders
        .iter()
        .copied()
        .filter(|it| {
            it.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
                && is_race(it, &input.events)
        })
        .collect();
    let mut race_names: Vec<String> = Vec::new();
    for it in race_events.iter().chain(races.iter()) {
        race_names.push(it.name.clone());
    }
    Landing {
        race_names,
        races: !races.is_empty(),
        holders,
    }
}

struct Landing<'a> {
    race_names: Vec<String>,
    races: bool,
    holders: Vec<&'a CalendarEvent>,
}

/// Whether `event` is a plan's: linked to one, or mapped by its record to a moved workout
/// (`planned`).
fn is_planned(event: &CalendarEvent, planned: &BTreeSet<i64>) -> bool {
    event.plan_folder_id.is_some() || event.plan_workout_id.is_some() || planned.contains(&event.id)
}

fn no_timezone(input: &LooseEditInput) -> String {
    if input.destination.is_none() {
        NO_TIME_ZONE_DELETE.to_string()
    } else {
        move_check::NO_TIME_ZONE.to_string()
    }
}

/// The calendar-workout findings ([`crate::rules_engine`]'s calendar analysis) the edit would bring
/// that the calendar as read does not have: each suggestion of `after` whose finding is not among
/// `before`'s, one row per finding.
pub fn new_findings(before: &[Suggestion], after: &[Suggestion]) -> Vec<move_check::MoveViolation> {
    let seen: BTreeSet<Finding> = before.iter().filter_map(finding).collect();
    let filtered: Vec<(Finding, &Suggestion)> = after
        .iter()
        .filter_map(|s| finding(s).map(|f| (f, s)))
        .filter(|(f, _)| !seen.contains(f))
        .collect();
    // Kotlin's `groupBy` is a LinkedHashMap: groups in first-encounter order, suggestions in
    // encounter order within each.
    let mut groups: Vec<(Finding, Vec<&Suggestion>)> = Vec::new();
    for (f, s) in filtered {
        if let Some(group) = groups.iter_mut().find(|(gf, _)| *gf == f) {
            group.1.push(s);
        } else {
            groups.push((f, vec![s]));
        }
    }
    groups
        .iter()
        .map(|(f, suggestions)| {
            let first = suggestions[0];
            let mut violation = move_check::MoveViolation::new(
                &f.label,
                first
                    .finding_text
                    .as_deref()
                    .unwrap_or(first.reason.as_str()),
            );
            violation.week_monday = f.week;
            violation.workout_ids = suggestions
                .iter()
                .filter_map(|s| s.subject_workout_id.or(s.target_workout_id))
                .collect();
            violation.problem = first.problem.clone().unwrap_or_else(|| f.label.clone());
            violation
        })
        .collect()
}

/// What a suggestion finds, as [`new_findings`] compares them: its label and what it is about.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
struct Finding {
    label: String,
    workout_id: Option<i64>,
    date: Option<NaiveDate>,
    week: Option<NaiveDate>,
}

fn finding(s: &Suggestion) -> Option<Finding> {
    // An advisory names no target, so a finding is read by what it is about.
    let date = s.subject_date.or(s.target_date);
    let week = date.map(monday_on_or_before);
    let id = s.subject_workout_id.or(s.target_workout_id);
    if s.rule_id == RuleIds::HARD_DAYS {
        Some(Finding {
            label: BACK_TO_BACK.to_string(),
            workout_id: id,
            date,
            week: None,
        })
    } else if s.rule_id == RuleIds::AWAY {
        Some(Finding {
            label: move_check::UNAVAILABLE_DAY.to_string(),
            workout_id: id,
            date,
            week: None,
        })
    } else if s.rule_id == RuleIds::LIMITED {
        Some(Finding {
            label: move_check::LIMITED_DAY.to_string(),
            workout_id: id,
            date,
            week: None,
        })
    } else if s.rule_id == Rule::R1.id()
        && s.problem.as_deref() == Some(volume_rules::RUN_ABOVE_RISE)
    {
        Some(Finding {
            label: volume_rules::RUN_ABOVE_RISE.to_string(),
            workout_id: id,
            date: None,
            week: None,
        })
    } else if s.rule_id == Rule::R1.id() {
        Some(Finding {
            label: Rule::R1
                .violation()
                .expect("rule 1 has a violation")
                .to_string(),
            workout_id: None,
            date: None,
            week,
        })
    } else if s.rule_id == Rule::R2.id() {
        Some(Finding {
            label: Rule::R2
                .violation()
                .expect("rule 2 has a violation")
                .to_string(),
            workout_id: None,
            date: None,
            week,
        })
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Duration;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// `PlanFixtures.TODAY`.
    fn today() -> NaiveDate {
        d(2027, 3, 3)
    }

    fn friday() -> NaiveDate {
        today() + Duration::days(2)
    }

    /// The synthetic loose workout every check starts from: `run(1, friday, "Easy Run")`.
    fn loose() -> CalendarEvent {
        run(1, friday(), "Easy Run")
    }

    /// The Kotlin `run` test helper: a WORKOUT event of a run type, 8 km, optionally linked to a plan.
    fn run(id: i64, date: NaiveDate, name: &str) -> CalendarEvent {
        CalendarEvent {
            r#type: Some("Run".to_string()),
            distance_m: Some(8000.0),
            ..CalendarEvent::new(id, CalendarEvent::WORKOUT, date, name, None, None)
        }
    }

    fn run_linked(
        id: i64,
        date: NaiveDate,
        name: &str,
        folder: i64,
        workout: i64,
    ) -> CalendarEvent {
        CalendarEvent {
            r#type: Some("Run".to_string()),
            distance_m: Some(8000.0),
            ..CalendarEvent::new(
                id,
                CalendarEvent::WORKOUT,
                date,
                name,
                Some(folder),
                Some(workout),
            )
        }
    }

    /// The Kotlin `check` test helper: `LooseEdits.check` with `event` first among `events`.
    fn check(
        destination: Option<NaiveDate>,
        others: &[CalendarEvent],
        event: &CalendarEvent,
        today: Option<NaiveDate>,
        ran_today: bool,
        planned: &BTreeSet<i64>,
    ) -> LooseEditCheck {
        let mut events = vec![event.clone()];
        events.extend_from_slice(others);
        // `super::check` is the module's function; this test helper shadows the bare name.
        super::check(&LooseEditInput {
            event: event.clone(),
            destination,
            events,
            planned: planned.clone(),
            today,
            ran_today,
        })
    }

    fn planned(ids: &[i64]) -> BTreeSet<i64> {
        ids.iter().copied().collect()
    }

    /// A violation's workout ids, in the order listed.
    fn listed(ids: &[i64]) -> indexmap::IndexSet<i64> {
        ids.iter().copied().collect()
    }

    /// The Kotlin `syntheticSuggestion` test helper: every field it does not set is empty.
    fn synthetic(
        rule_id: &str,
        reason: &str,
        target_workout_id: Option<i64>,
        target_date: Option<NaiveDate>,
    ) -> Suggestion {
        Suggestion::new(
            rule_id,
            reason,
            "Synthetic citation",
            target_workout_id,
            target_date,
            None,
            true,
            None,
            None,
            None,
            None,
            "fp",
        )
    }

    /// Mirrors `CalendarWorkoutEditsTest.kt`.
    #[test]
    fn a_move_into_a_free_future_day_has_no_block_and_moves_the_one_event() {
        let dest = friday() + Duration::days(1);
        let result = check(
            Some(dest),
            &[],
            &loose(),
            Some(today()),
            false,
            &BTreeSet::new(),
        );
        assert_eq!(Vec::<String>::new(), result.hard_blocks);
        assert!(result.partner.is_none());
        assert_eq!(
            vec![MoveChange {
                workout_id: 1,
                receiving_workout_id: 1,
                title: "Easy Run".to_string(),
                from: friday(),
                to: dest,
            }],
            result.changes
        );
    }

    #[test]
    fn every_hard_block_of_a_move() {
        let today = today();
        let friday = friday();
        let loose = loose();
        let past = today - Duration::days(1);
        assert_eq!(
            vec![move_check::PAST.to_string()],
            check(
                Some(past),
                &[],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::PAST.to_string()],
            check(
                Some(friday),
                &[],
                &run(1, past, "Easy Run"),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::RAN_TODAY.to_string()],
            check(
                Some(today),
                &[],
                &loose,
                Some(today),
                true,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::RAN_TODAY.to_string()],
            check(
                Some(friday),
                &[],
                &run(1, today, "Easy Run"),
                Some(today),
                true,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::NO_TIME_ZONE.to_string()],
            check(
                Some(friday + Duration::days(1)),
                &[],
                &loose,
                None,
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![SAME_DAY.to_string()],
            check(
                Some(friday),
                &[],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        let race_day = friday + Duration::days(2);
        let race = CalendarEvent {
            r#type: Some("Run".to_string()),
            ..CalendarEvent::new(5, CalendarEvent::RACE_B, race_day, "Spring 10K", None, None)
        };
        assert_eq!(
            vec!["Race day (Spring 10K)".to_string()],
            check(
                Some(race_day),
                &[race],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // A multi-day race that began before the destination still covers it (LEC-2).
        let weekend = CalendarEvent {
            last_date: race_day + Duration::days(1),
            ..CalendarEvent::new(
                8,
                CalendarEvent::RACE_A,
                race_day - Duration::days(1),
                "Trail weekend",
                None,
                None,
            )
        };
        assert_eq!(
            vec!["Race day (Trail weekend)".to_string()],
            check(
                Some(race_day + Duration::days(1)),
                &[weekend],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // A run named a race is that race: its day is blocked, and it is fixed itself.
        let race_run = run(6, race_day, "Parkrun race");
        assert_eq!(
            vec!["Race day (Parkrun race)".to_string()],
            check(
                Some(race_day),
                &[race_run],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::RACE_FIXED.to_string()],
            check(
                Some(race_day + Duration::days(1)),
                &[],
                &run(1, friday, "Race: 5K"),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // A loose workout on a race event's day is that race (RR-2).
        let on_race_day =
            CalendarEvent::new(7, CalendarEvent::RACE_C, friday, "Club 5K", None, None);
        assert_eq!(
            vec![move_check::RACE_FIXED.to_string()],
            check(
                Some(friday + Duration::days(1)),
                &[on_race_day],
                &loose,
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // No longer loose: linked to a plan, or mapped by its record to a moved plan workout.
        assert_eq!(
            vec![NOT_LOOSE.to_string()],
            check(
                Some(friday + Duration::days(1)),
                &[],
                &loose,
                Some(today),
                false,
                &planned(&[1])
            )
            .hard_blocks
        );
    }

    #[test]
    fn a_day_holding_a_workout_blocks_the_move_unless_it_is_one_loose_workout_which_it_swaps_with()
    {
        let today = today();
        let day = friday() + Duration::days(1);
        let other = run(2, day, "Tempo Run");
        let swap = check(
            Some(day),
            std::slice::from_ref(&other),
            &loose(),
            Some(today),
            false,
            &BTreeSet::new(),
        );
        assert_eq!(Vec::<String>::new(), swap.hard_blocks);
        assert_eq!(Some(other.clone()), swap.partner);
        assert_eq!(
            vec![
                MoveChange {
                    workout_id: 1,
                    receiving_workout_id: 1,
                    title: "Easy Run".to_string(),
                    from: friday(),
                    to: day,
                },
                MoveChange {
                    workout_id: 2,
                    receiving_workout_id: 2,
                    title: "Tempo Run".to_string(),
                    from: day,
                    to: friday(),
                },
            ],
            swap.changes
        );

        let plan = run_linked(3, day, "Long Run", 40, 400);
        assert_eq!(
            vec![PLAN_SWAP.to_string()],
            check(
                Some(day),
                &[plan],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![PLAN_SWAP.to_string()],
            check(
                Some(day),
                std::slice::from_ref(&other),
                &loose(),
                Some(today),
                false,
                &planned(&[2])
            )
            .hard_blocks
        );
        let ride = CalendarEvent {
            r#type: Some("Ride".to_string()),
            ..other.clone()
        };
        assert_eq!(
            vec![OCCUPIED.to_string()],
            check(
                Some(day),
                &[ride],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![OCCUPIED.to_string()],
            check(
                Some(day),
                &[other.clone(), run(4, day, "Strides")],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
    }

    #[test]
    fn a_swaps_partner_is_held_to_the_blocks_of_the_day_it_lands_on_the_workouts_own_day() {
        let today = today();
        let day = friday() + Duration::days(1);
        let partner = run(2, day, "Tempo Run");
        // A race workout, a plan workout or another workout beside the moved one on its own day, each
        // refusal naming that day (RR-1): the chosen day holds only the partner.
        assert_eq!(
            vec!["Swapping would put Tempo Run on a race day (Parkrun race, Fri 5 Mar); move this workout to a free day instead.".to_string()],
            check(
                Some(day),
                &[partner.clone(), run(3, friday(), "Parkrun race")],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        let on_plan = "Swapping would put Tempo Run on Fri 5 Mar, which holds a plan workout; move this workout to a free day instead.";
        assert_eq!(
            vec![on_plan.to_string()],
            check(
                Some(day),
                &[
                    partner.clone(),
                    run_linked(3, friday(), "Long Run", 40, 400)
                ],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![on_plan.to_string()],
            check(
                Some(day),
                &[partner.clone(), run(3, friday(), "Long Run")],
                &loose(),
                Some(today),
                false,
                &planned(&[3])
            )
            .hard_blocks
        );
        assert_eq!(
            vec!["Swapping would put Tempo Run on Fri 5 Mar, which holds another workout; move this workout to a free day instead.".to_string()],
            check(
                Some(day),
                &[partner.clone(), run(3, friday(), "Strides")],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // A race event of any type covering the workout's day, one that began earlier included.
        let ride = CalendarEvent {
            r#type: Some("Ride".to_string()),
            last_date: friday(),
            ..CalendarEvent::new(
                4,
                CalendarEvent::RACE_B,
                friday() - Duration::days(1),
                "Gran fondo",
                None,
                None,
            )
        };
        assert_eq!(
            vec![swap_onto_race(&partner, friday(), "Gran fondo")],
            check(
                Some(day),
                &[partner.clone(), ride],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        // A plain move leaves the workout's day as it is.
        assert_eq!(
            Vec::<String>::new(),
            check(
                Some(day + Duration::days(1)),
                &[run(3, friday(), "Parkrun race")],
                &loose(),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
    }

    #[test]
    fn a_deletion_is_blocked_only_for_the_past_today_once_run_a_race_no_time_zone_or_a_plan_workout(
    ) {
        let today = today();
        assert_eq!(
            Vec::<String>::new(),
            check(None, &[], &loose(), Some(today), false, &BTreeSet::new()).hard_blocks
        );
        assert_eq!(
            Vec::<MoveChange>::new(),
            check(None, &[], &loose(), Some(today), false, &BTreeSet::new()).changes
        );
        assert_eq!(
            vec![move_check::PAST.to_string()],
            check(
                None,
                &[],
                &run(1, today - Duration::days(1), "Easy Run"),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::RAN_TODAY.to_string()],
            check(
                None,
                &[],
                &run(1, today, "Easy Run"),
                Some(today),
                true,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            Vec::<String>::new(),
            check(
                None,
                &[],
                &run(1, today, "Easy Run"),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![move_check::RACE_FIXED.to_string()],
            check(
                None,
                &[],
                &run(1, friday(), "Race"),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
        assert_eq!(
            vec![NO_TIME_ZONE_DELETE.to_string()],
            check(None, &[], &loose(), None, false, &BTreeSet::new()).hard_blocks
        );
        assert_eq!(
            vec![NOT_LOOSE.to_string()],
            check(None, &[], &loose(), Some(today), false, &planned(&[1])).hard_blocks
        );
        assert_eq!(
            vec![NOT_LOOSE.to_string()],
            check(
                None,
                &[],
                &run_linked(1, friday(), "Long Run", 40, 400),
                Some(today),
                false,
                &BTreeSet::new()
            )
            .hard_blocks
        );
    }

    #[test]
    fn only_findings_the_edit_brought_are_listed_one_per_week_or_per_workout_and_day_paces_left_out(
    ) {
        let monday = monday_on_or_before(friday());
        let week = synthetic(&RuleIds::rule(1), "Week over.", Some(9), Some(friday()));
        let before = vec![
            week.clone(),
            synthetic(
                RuleIds::PACE,
                "Synthetic reason. More.",
                Some(1),
                Some(friday()),
            ),
            synthetic(
                RuleIds::AWAY,
                "Synthetic reason. More.",
                Some(1),
                Some(friday()),
            ),
        ];
        let after = vec![
            // The same week over, by another run: not new.
            Suggestion {
                target_workout_id: Some(8),
                ..week.clone()
            },
            // The next week over now, two trims of it one row.
            Suggestion {
                target_date: Some(friday() + Duration::days(7)),
                target_workout_id: Some(1),
                problem: Some("Weekly volume above the safe build rate".to_string()),
                ..week.clone()
            },
            Suggestion {
                target_date: Some(friday() + Duration::days(8)),
                target_workout_id: Some(2),
                ..week.clone()
            },
            synthetic(
                RuleIds::PACE,
                "Synthetic reason. More.",
                Some(1),
                Some(friday() + Duration::days(7)),
            ),
            synthetic(
                RuleIds::AWAY,
                "Away.",
                Some(1),
                Some(friday() + Duration::days(7)),
            ),
            synthetic(
                RuleIds::HARD_DAYS,
                "Back to back.",
                Some(1),
                Some(friday() + Duration::days(7)),
            ),
            synthetic(&RuleIds::rule(2), "Share.", Some(5), Some(friday())),
            synthetic(
                &RuleIds::rule(0),
                "Synthetic reason. More.",
                Some(1),
                Some(friday() + Duration::days(7)),
            ),
        ];

        let found = new_findings(&before, &after);

        assert_eq!(
            vec![
                (
                    "Weekly volume above the safe build rate".to_string(),
                    listed(&[1, 2])
                ),
                (move_check::UNAVAILABLE_DAY.to_string(), listed(&[1])),
                ("Back-to-back hard days".to_string(), listed(&[1])),
                (
                    "Long run over its share of the week".to_string(),
                    listed(&[5])
                ),
            ],
            found
                .iter()
                .map(|v| (v.problem.clone(), v.workout_ids.clone()))
                .collect::<Vec<_>>()
        );
        assert_eq!(
            Some(monday + Duration::weeks(1)),
            found.first().and_then(|v| v.week_monday)
        );
        assert!(found.iter().all(|v| !v.reason.trim().is_empty()));
    }

    #[test]
    fn an_advisory_with_no_target_is_read_by_the_workout_and_day_it_is_about() {
        let away = |id: i64, date: NaiveDate| Suggestion {
            subject_workout_id: Some(id),
            subject_date: Some(date),
            ..synthetic(RuleIds::AWAY, "Synthetic reason. More.", None, None)
        };

        let found = new_findings(
            &[away(2, friday())],
            &[away(2, friday()), away(1, friday() + Duration::days(1))],
        );

        assert_eq!(
            vec![listed(&[1])],
            found
                .iter()
                .map(|v| v.workout_ids.clone())
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn a_run_over_the_per_run_step_is_judged_by_its_workout_whatever_its_date() {
        let step = synthetic(
            &RuleIds::rule(1),
            "Synthetic reason. More.",
            Some(1),
            Some(friday()),
        );
        let flagged = Suggestion {
            problem: Some("Run above the safe build rate".to_string()),
            ..step.clone()
        };

        assert_eq!(
            Vec::<move_check::MoveViolation>::new(),
            new_findings(
                std::slice::from_ref(&flagged),
                &[Suggestion {
                    target_date: Some(friday() + Duration::days(1)),
                    ..flagged.clone()
                }]
            )
        );
        assert_eq!(
            vec!["Run above the safe build rate".to_string()],
            new_findings(&[], &[flagged])
                .iter()
                .map(|v| v.problem.clone())
                .collect::<Vec<_>>()
        );
    }
}
