//! Mirrors `CalendarWorkoutsTest.kt`.
//!
//! Calendar workouts that are not part of a plan, as an outside AI tool puts a week of them on the
//! calendar, read as an ad-hoc schedule and checked against the athlete's recent running (DOMAIN
//! "Calendar workouts"). Synthetic athlete only.
//!
//! The Kotlin reads each event's text into its steps through the app's `IcuText.docDto(bothAmounts =
//! true)` and `DtoMapping.doc(singlePaces = true)`, which this crate cannot reach; [`read_doc`] is
//! the two composed, step for step, as a test-only helper.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::LazyLock;

use chrono::{Duration, NaiveDate, NaiveTime, Weekday};
use fancy_regex::Regex;

use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::availability::Availability;
use crate::calendar_event::CalendarEvent;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_rules::PACE_TOLERANCE_SEC_PER_MI;
use crate::calendar_span::CalendarSpan;
use crate::calendar_workouts::{CalendarSchedule, CalendarWorkouts};
use crate::constants::{METERS_PER_MILE, SECONDS_PER_MINUTE};
use crate::date_format::format_short_date;
use crate::date_stretch::DateStretch;
use crate::decimal_format::format_decimal;
use crate::hard_days::WorkoutKind;
use crate::injury_report::InjuryReport;
use crate::num::kotlin_round;
use crate::plan_fixtures;
use crate::plan_intent::PlanIntent;
use crate::progression_rule::rounding_tolerance;
use crate::revisable::Revisable;
use crate::rule::ProposedChange;
use crate::rule_ids::RuleIds;
use crate::rules_engine::{self, CALENDAR_UNWRITABLE};
use crate::run_activity::RunActivity;
use crate::run_spike_guard::RunVolume;
use crate::span_kind::SpanKind;
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::training_method::{DanielsMethod, MethodBands, TrainingMethod};
use crate::week_cards::{week_cards, week_edit_after_leaves, week_edit_ids, week_edits};
use crate::workout_model::{
    DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, VolumeUnit, WorkoutDoc,
};

const VDOT: f64 = 45.0;
const HISTORY_WEEKS: i64 = 6;
const HISTORY_KM: i32 = 40;
const RECENT_LONGEST_KM: i32 = 12;
const EASY_SEC_PER_KM: i32 = 340;
const PLAN_FOLDER: i64 = 7;
/// A tenth of a kilometre: what a shortened run is rounded down to.
const ROUNDING_M: f64 = 100.0;
/// `DtoMapping.SINGLE_PACE_SPREAD`: a single pace read back widens into a band this far either side.
const SINGLE_PACE_SPREAD: f64 = 0.01;

fn today() -> NaiveDate {
    plan_fixtures::today()
}

fn method() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn bands() -> MethodBands {
    method().bands(VDOT).expect("VDOT 45 derives Daniels bands")
}

fn next_monday() -> NaiveDate {
    monday_on_or_before(today()) + Duration::weeks(1)
}

fn weeks(n: i64) -> Duration {
    Duration::weeks(n)
}

fn days(n: i64) -> Duration {
    Duration::days(n)
}

// ---- The app's text read-back (`IcuText.docDto(bothAmounts = true)` then `DtoMapping.doc(singlePaces = true)`).

static AMOUNT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+(?:\.\d+)?)(mi|km|m|s)$").expect("a valid pattern"));
static PACE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$").expect("a valid pattern")
});
static SINGLE_PACE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+):(\d{2})/(mi|km)$").expect("a valid pattern"));
static REPEAT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+)x$").expect("a valid pattern"));

fn caps<'t>(re: &Regex, text: &'t str) -> Option<fancy_regex::Captures<'t>> {
    re.captures(text).expect("the pattern runs")
}

fn group(c: &fancy_regex::Captures<'_>, i: usize) -> f64 {
    c.get(i)
        .expect("a group")
        .as_str()
        .parse()
        .expect("a number")
}

fn unit_metres(label: &str) -> f64 {
    [DistanceUnit::MI, DistanceUnit::KM]
        .into_iter()
        .find(|it| it.label() == label)
        .expect("a known unit")
        .metres()
}

/// `description`'s steps as the app reads a calendar workout's `workout_doc` back.
fn read_doc(description: &str) -> WorkoutDoc {
    let mut top: Vec<StepNode> = Vec::new();
    let mut block: Option<RepeatBlock> = None;
    fn close(block: &mut Option<RepeatBlock>, top: &mut Vec<StepNode>) {
        if let Some(b) = block.take() {
            top.push(StepNode::Repeat(b));
        }
    }
    for line in description.lines().map(str::trim) {
        if let Some(reps) = caps(&REPEAT, line) {
            close(&mut block, &mut top);
            block = Some(RepeatBlock {
                reps: group(&reps, 1) as i32,
                steps: Vec::new(),
            });
        } else if line.is_empty() {
            close(&mut block, &mut top);
        } else if let Some(rest) = line.strip_prefix("- ") {
            if let Some(step) = read_leaf(rest) {
                match &mut block {
                    Some(b) => b.steps.push(step),
                    None => top.push(StepNode::Leaf(step)),
                }
            }
        }
    }
    close(&mut block, &mut top);
    WorkoutDoc { steps: top }
}

/// One `- ` line as a step; None when it names no amount.
fn read_leaf(text: &str) -> Option<LeafStep> {
    let tokens: Vec<&str> = text.split_whitespace().collect();
    let at = tokens
        .iter()
        .position(|t| AMOUNT.is_match(t).expect("the pattern runs"))?;
    let amount = caps(&AMOUNT, tokens[at]).expect("an amount");
    let number = group(&amount, 1);
    let unit = amount.get(2).expect("a unit").as_str();
    let mut distance = [DistanceUnit::MI, DistanceUnit::KM]
        .into_iter()
        .find(|it| it.label() == unit)
        .map(|it| number * it.metres());
    let mut duration = match unit {
        "m" => Some(number * SECONDS_PER_MINUTE as f64),
        "s" => Some(number),
        _ => None,
    };
    let label = {
        let joined = tokens[..at].join(" ");
        (!joined.trim().is_empty()).then_some(joined)
    };
    let wire = tokens.iter().find_map(|t| t.strip_prefix("intensity="));
    let intensity = [
        StepIntensity::Warmup,
        StepIntensity::Active,
        StepIntensity::Interval,
        StepIntensity::Rest,
        StepIntensity::Cooldown,
    ]
    .into_iter()
    .find(|it| Some(it.wire()) == wire)
    .unwrap_or(StepIntensity::Active);
    let band = tokens.iter().find_map(|t| caps(&PACE, t));
    let mut pace = None;
    let mut stated_pace = None;
    if let Some(band) = band {
        let metres = unit_metres(band.get(3).expect("a unit").as_str());
        let start = group(&band, 1) * SECONDS_PER_MINUTE as f64 + group(&band, 2);
        let end = group(&band, 4) * SECONDS_PER_MINUTE as f64 + group(&band, 5);
        let middle = (start + end) / 2.0 / metres;
        distance = distance.or_else(|| Some(duration.expect("a duration") / middle));
        duration = duration.or_else(|| Some(distance.expect("a distance") * middle));
        let per_mile = METERS_PER_MILE / metres;
        pace = Some(PaceBand::new(
            (start * per_mile).min(end * per_mile),
            (start * per_mile).max(end * per_mile),
        ));
    } else if let Some(single) = tokens.iter().find_map(|t| caps(&SINGLE_PACE, t)) {
        let metres = unit_metres(single.get(3).expect("a unit").as_str());
        let secs = group(&single, 1) * SECONDS_PER_MINUTE as f64 + group(&single, 2);
        distance = distance.or_else(|| Some(duration.expect("a duration") / (secs / metres)));
        duration = duration.or_else(|| Some(distance.expect("a distance") * (secs / metres)));
        let s = secs * (METERS_PER_MILE / metres);
        pace = Some(PaceBand::new(
            s * (1.0 - SINGLE_PACE_SPREAD),
            s * (1.0 + SINGLE_PACE_SPREAD),
        ));
        stated_pace = Some(s);
    }
    let distance_unit = distance.filter(|_| duration.is_none()).map(|d| {
        if (d - kotlin_round(d / 100.0) * 100.0).abs() <= 0.5 {
            DistanceUnit::KM
        } else {
            DistanceUnit::MI
        }
    });
    Some(LeafStep {
        label,
        duration_sec: duration.map(|d| kotlin_round(d) as i32),
        distance_m: distance,
        distance_unit,
        pace,
        intensity,
        unread_pace_units: None,
        stated_pace,
    })
}

// ---- The Kotlin test's helpers.

/// Each long run rule 1 shortens, by its own per-run card or by its week's card, by id, with its
/// volume after: a week over its limit cuts its runs past the per-run limit to it on its card.
fn long_run_cuts(suggestions: &[Suggestion]) -> BTreeMap<i64, f64> {
    let mut cuts: BTreeMap<i64, f64> = suggestions
        .iter()
        .filter(|s| s.rule_id == RuleIds::rule(1) && s.change == Some(ProposedChange::Shorten))
        .map(|s| {
            (
                s.target_workout_id.expect("a target"),
                s.after_volume.expect("a volume after"),
            )
        })
        .collect();
    for edit in week_edits(suggestions)
        .into_iter()
        .filter(|e| e.kind == WorkoutKind::Long)
    {
        cuts.insert(edit.workout_id, edit.volume_after);
    }
    cuts
}

/// An AI tool's week: easy runs, a tempo session on Wednesday and a 13 km long run on Sunday, 44 km
/// in all.
fn reasonable_week() -> Vec<CalendarEvent> {
    vec![
        event(
            1,
            day(Weekday::Tue),
            "Easy Run",
            Some(&format!("Easy, conversational.\n\n{}", easy(8.0))),
        ),
        event(2, day(Weekday::Wed), "Tempo Run", Some(&session(5.0))),
        event(3, day(Weekday::Thu), "Easy Run", Some(&easy(6.0))),
        event(4, day(Weekday::Sat), "Easy Run", Some(&easy(8.0))),
        event(
            5,
            day(Weekday::Sun),
            "Long Run",
            Some(&easy_as(13.0, "Long")),
        ),
    ]
}

fn without(events: Vec<CalendarEvent>, id: i64) -> Vec<CalendarEvent> {
    events.into_iter().filter(|e| e.id != id).collect()
}

fn easy(km: f64) -> String {
    easy_as(km, "Easy")
}

fn easy_as(km: f64, label: &str) -> String {
    format!(
        "- {label} {}km {} Pace",
        format_decimal(km).expect("a decimal"),
        bands().e.wire_text(DistanceUnit::KM)
    )
}

/// A warm-up, `km` of tempo at the T band, and a cool-down, as an outside tool labels them.
fn session(km: f64) -> String {
    let b = bands();
    format!(
        "- Warm up 2km {} Pace\n- Tempo {}km {} Pace\n- Cool down 2km {} Pace",
        b.e.wire_text(DistanceUnit::KM),
        format_decimal(km).expect("a decimal"),
        b.t.expect("a T band").wire_text(DistanceUnit::KM),
        b.e.wire_text(DistanceUnit::KM)
    )
}

fn day(weekday: Weekday) -> NaiveDate {
    next_monday() + days(weekday.num_days_from_monday() as i64)
}

fn event(id: i64, date: NaiveDate, name: &str, text: Option<&str>) -> CalendarEvent {
    event_of_type(id, date, name, text, "Run")
}

fn event_of_type(
    id: i64,
    date: NaiveDate,
    name: &str,
    text: Option<&str>,
    r#type: &str,
) -> CalendarEvent {
    CalendarEvent {
        description: text.map(str::to_string),
        r#type: Some(r#type.to_string()),
        doc: text.map(read_doc),
        ..CalendarEvent::new(id, CalendarEvent::WORKOUT, date, name, None, None)
    }
}

fn in_plan(event: CalendarEvent, folder: i64, workout: i64) -> CalendarEvent {
    CalendarEvent {
        plan_folder_id: Some(folder),
        plan_workout_id: Some(workout),
        ..event
    }
}

/// Six weeks of [`HISTORY_KM`] km: 6, 8, 6 and 8 km easy and a `long_km` km long run on Sunday,
/// from the week before `until`'s. The Kotlin defaults are `long_km = RECENT_LONGEST_KM` and
/// `until = today`.
fn history(long_km: i32, until: NaiveDate) -> Vec<RunActivity> {
    (1..=HISTORY_WEEKS)
        .flat_map(|w| {
            let monday = monday_on_or_before(until) - weeks(w);
            [(1, 6.0), (2, 8.0), (3, 6.0), (5, 8.0), (6, long_km as f64)]
                .into_iter()
                .map(move |(d, km)| run(monday + days(d), km))
        })
        .collect()
}

fn default_history() -> Vec<RunActivity> {
    history(RECENT_LONGEST_KM, today())
}

fn run(date: NaiveDate, km: f64) -> RunActivity {
    let sec = (km * EASY_SEC_PER_KM as f64) as i32;
    RunActivity {
        id: format!("r{date}"),
        start_date_local: date.and_time(NaiveTime::from_hms_opt(7, 0, 0).expect("a time")),
        r#type: Some("Run".to_string()),
        distance_m: Some(km * 1000.0),
        moving_time_sec: Some(sec),
        elapsed_time_sec: Some(sec),
        race: false,
        paired_event_id: None,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

/// The Kotlin `analyse` and its named defaults.
struct Analyse {
    today: NaiveDate,
    /// None takes the Kotlin default, `history(until = today)`.
    history: Option<Vec<RunActivity>>,
    spans: Vec<CalendarSpan>,
    reports: Vec<InjuryReport>,
    vdot: Option<f64>,
    with_plan: bool,
    plan_limits: BTreeMap<NaiveDate, f64>,
    unit: DistanceUnit,
    spike_baseline_km: Option<f64>,
}

impl Default for Analyse {
    fn default() -> Self {
        Analyse {
            today: today(),
            history: None,
            spans: vec![],
            reports: vec![],
            vdot: Some(VDOT),
            with_plan: false,
            plan_limits: BTreeMap::new(),
            unit: DistanceUnit::KM,
            spike_baseline_km: Some(100.0),
        }
    }
}

fn analyse(events: &[CalendarEvent]) -> (CalendarSchedule, Vec<Suggestion>) {
    analyse_with(events, Analyse::default())
}

fn analyse_with(events: &[CalendarEvent], a: Analyse) -> (CalendarSchedule, Vec<Suggestion>) {
    let today = a.today;
    let history = a
        .history
        .unwrap_or_else(|| history(RECENT_LONGEST_KM, today));
    let method = method();
    let bands = a
        .vdot
        .map(|v| method.bands(v).expect("the VDOT derives bands"));
    let schedule = CalendarWorkouts::schedule(
        events,
        today,
        today + days(366),
        &BTreeSet::new(),
        &method,
        bands.as_ref(),
        a.unit,
    )
    .expect("a schedule");
    let activities_from = monday_on_or_before(today) - weeks(HISTORY_WEEKS);
    let basis = analytics::volume_basis(&history, today, VolumeUnit::DistanceM, &[], &[]);
    let spike_history: Vec<RunVolume> = a
        .spike_baseline_km
        .map(|km| RunVolume {
            date: today - days(1),
            volume: km * 1000.0,
        })
        .into_iter()
        .collect();
    let mut recent_runs = basis.recent_runs.clone();
    recent_runs.extend(spike_history);
    let history_input = AnalysisInput {
        today,
        plan: None,
        method_known: true,
        runs_per_week: 1,
        volume_ceiling: None,
        activities: history,
        activities_from,
        wellness: vec![],
        injury_reports: a.reports,
        anchor_vdot: a.vdot,
        threshold_pace_setting: None,
        race_date: None,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: a.spans,
        athlete_basis: crate::progression_rule::ProgressionBasis {
            recent_runs,
            ..basis
        },
        plan_basis: None,
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: None,
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: PlanIntent::NONE,
        revisable: Revisable::NotBuiltHere,
        realign_input: None,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    };
    let suggestions = rules_engine::analyse_calendar(
        &schedule.analysis_input(&history_input, None, &a.plan_limits),
        a.with_plan,
    );
    (schedule, suggestions)
}

fn single<T: std::fmt::Debug>(items: Vec<T>) -> T {
    assert_eq!(1, items.len(), "expected one: {items:?}");
    items.into_iter().next().expect("one")
}

fn single_of(s: &[Suggestion], f: impl Fn(&Suggestion) -> bool) -> &Suggestion {
    single(s.iter().filter(|x| f(x)).collect())
}

fn reasons(s: &[Suggestion]) -> String {
    s.iter()
        .map(|x| x.reason.as_str())
        .collect::<Vec<_>>()
        .join(", ")
}

fn rule(s: &Suggestion, n: i32) -> bool {
    s.rule_id == RuleIds::rule(n)
}

fn kind_of(schedule: &CalendarSchedule, id: i64) -> WorkoutKind {
    single(
        schedule
            .plan
            .workouts
            .iter()
            .filter(|w| w.workout.id == id)
            .collect(),
    )
    .kind
}

fn in_range(value: f64, low: f64, high: f64) -> bool {
    low <= value && value <= high
}

// ---- The cases.

#[test]
fn workouts_left_from_a_replaced_plan_remain_fixed_calendar_load() {
    let replaced_plan_workout = in_plan(
        event(302, day(Weekday::Thu), "Easy Run", Some(&easy(5.0))),
        77,
        1,
    );
    let loose = event(303, day(Weekday::Fri), "Easy Run", Some(&easy(5.0)));

    let schedule = CalendarWorkouts::schedule(
        &[replaced_plan_workout.clone(), loose.clone()],
        today(),
        today() + days(14),
        &BTreeSet::new(),
        &method(),
        Some(&bands()),
        DistanceUnit::KM,
    )
    .expect("a schedule");

    assert!(schedule.fixed().contains(&replaced_plan_workout.id));
    assert!(!schedule.loose.contains(&replaced_plan_workout.id));
    assert!(schedule.loose.contains(&loose.id));
}

#[test]
fn a_reasonable_ai_style_week_within_the_athletes_recent_running_gets_no_suggestions() {
    let (schedule, suggestions) = analyse(&reasonable_week());

    assert_eq!(5, schedule.upcoming);
    assert_eq!(Vec::<CalendarEvent>::new(), schedule.unreadable);
    assert_eq!(BTreeSet::from([0]), schedule.whole_weeks);
    assert_eq!(
        Vec::<String>::new(),
        suggestions
            .iter()
            .map(|s| s.reason.clone())
            .collect::<Vec<_>>()
    );
}

#[test]
fn t6_a_week_far_above_the_recent_40_km_has_every_loose_easy_run_trimmed_down_to_the_rule_1_limit()
{
    let mut week = reasonable_week();
    week.extend([
        event(20, day(Weekday::Mon), "Easy Run", Some(&easy(10.0))),
        event(21, day(Weekday::Fri), "Easy Run", Some(&easy(8.0))),
    ]);

    let (schedule, suggestions) = analyse(&week);
    let card = single(week_cards(&suggestions));
    let trims = card.week_edits.clone();

    assert_eq!(
        BTreeSet::from([1, 3, 4, 20, 21]),
        trims.iter().map(|t| t.workout_id).collect::<BTreeSet<_>>()
    );
    assert!(card.writable && card.calendar_workout, "{card:?}");
    assert_eq!(Some(SuggestionAction::TrimWeek), card.action);
    assert!(
        trims
            .iter()
            .all(|t| t.writable && t.kind == WorkoutKind::Easy),
        "{trims:?}"
    );
    // The week with the card accepted: the trimmed runs as proposed, the session and long run untouched.
    let untouched: f64 = schedule
        .plan
        .workouts
        .iter()
        .filter(|w| [2, 5].contains(&w.workout.id))
        .map(|w| w.volume)
        .sum();
    let after = trims.iter().map(|t| t.volume_after).sum::<f64>() + untouched;
    // 40 km held, then one rise: a step of one mile per weekly run, 7 runs.
    let limit = HISTORY_KM as f64 * 1000.0 + 7.0 * METERS_PER_MILE;
    assert!(
        after <= limit + rounding_tolerance(VolumeUnit::DistanceM),
        "{after} over {limit}"
    );
    assert!(
        after >= limit - trims.len() as f64 * ROUNDING_M,
        "{after} cut too far below {limit}"
    );
}

#[test]
fn t7_a_long_run_past_the_recent_longest_run_plus_one_step_is_shortened_to_that_limit_once() {
    let mut week = without(reasonable_week(), 5);
    week.push(event(
        5,
        day(Weekday::Sun),
        "Long Run",
        Some(&easy_as(20.0, "Long")),
    ));

    let suggestions = analyse(&week).1;

    // The week is over its limit too: its card cuts the run to the per-run limit first, and no card of
    // its own, or rule 2's, edits it again.
    assert_eq!(
        Vec::<&Suggestion>::new(),
        suggestions
            .iter()
            .filter(|s| s.target_workout_id == Some(5))
            .collect::<Vec<_>>()
    );
    let card = single(week_cards(&suggestions));
    let cut = single(
        card.week_edits
            .iter()
            .filter(|e| e.workout_id == 5)
            .collect(),
    );
    assert!(cut.writable && card.writable, "{}", card.reason);
    assert!(
        card.reason
            .contains("First runs over the single-run limit are cut to it."),
        "{}",
        card.reason
    );
    // The 12 km recent longest run plus one mile, rounded down to a tenth of a kilometre.
    let limit = RECENT_LONGEST_KM as f64 * 1000.0 + METERS_PER_MILE;
    assert!(
        in_range(cut.volume_after, limit - ROUNDING_M, limit),
        "{}",
        cut.volume_after
    );
}

#[test]
fn t7_a_run_past_the_per_run_limit_whose_easy_running_cannot_take_the_cut_gets_rule_1s_advisory() {
    let b = bands();
    let progression = format!(
        "- Long 3km {} Pace\n- T 14km {} Pace",
        b.e.wire_text(DistanceUnit::KM),
        b.t.expect("a T band").wire_text(DistanceUnit::KM)
    );
    let mut week = without(reasonable_week(), 5);
    week.push(event(
        5,
        day(Weekday::Sun),
        "Progression Run",
        Some(&progression),
    ));

    let suggestions = analyse(&week).1;
    let advisory = single_of(&suggestions, |s| {
        rule(s, 1) && s.reason.contains("longer than")
    });

    assert_eq!(None, advisory.target_workout_id);
    assert!(!advisory.writable && advisory.calendar_workout);
}

/// Three weeks of easy runs from the next Monday with each long run in `longs`, as the LC-2 and
/// RR-5 cases build them.
fn rising_weeks(longs: &[Option<f64>]) -> Vec<CalendarEvent> {
    longs
        .iter()
        .enumerate()
        .flat_map(|(w, long)| {
            let w = w as i64;
            let monday = next_monday() + weeks(w);
            let mut events: Vec<CalendarEvent> = [(1, 8.0), (2, 8.0), (3, 6.0), (5, 8.0)]
                .into_iter()
                .map(|(d, km)| {
                    event(
                        100 + 10 * w + d,
                        monday + days(d),
                        "Easy Run",
                        Some(&easy(km)),
                    )
                })
                .collect();
            if let Some(long) = long {
                events.push(event(
                    200 + w,
                    monday + days(6),
                    "Long Run",
                    Some(&easy_as(*long, "Long")),
                ));
            }
            events
        })
        .collect()
}

#[test]
fn lc_2_three_rising_long_runs_are_each_shortened_to_one_step_above_the_run_before_as_shortened() {
    // A recent longest run of 10 km, then long runs of 14, 16 and 17 km in three weeks.
    let weeks = rising_weeks(&[Some(14.0), Some(16.0), Some(17.0)]);

    let cuts = long_run_cuts(
        &analyse_with(
            &weeks,
            Analyse {
                history: Some(history(10, today())),
                ..Analyse::default()
            },
        )
        .1,
    );

    assert_eq!(
        vec![200, 201, 202],
        cuts.keys().copied().collect::<Vec<_>>()
    );
    for (w, after) in cuts.values().enumerate() {
        let limit = 10_000.0 + (w + 1) as f64 * METERS_PER_MILE;
        assert!(
            in_range(*after, limit - ROUNDING_M, limit),
            "week {w}: {after} vs {limit}"
        );
    }
}

#[test]
fn rr_5_a_week_with_no_long_run_banks_no_step_so_the_next_long_run_steps_up_from_the_last_one_as_shortened(
) {
    // Long runs of 14 km, none, then 17 km: chained from the 11.6 km cut, not 10 km plus three steps.
    let weeks = rising_weeks(&[Some(14.0), None, Some(17.0)]);

    let cuts = long_run_cuts(
        &analyse_with(
            &weeks,
            Analyse {
                history: Some(history(10, today())),
                ..Analyse::default()
            },
        )
        .1,
    );

    assert_eq!(vec![200, 202], cuts.keys().copied().collect::<Vec<_>>());
    let limit = 10_000.0 + 2.0 * METERS_PER_MILE;
    assert!(
        in_range(cuts[&202], limit - ROUNDING_M, limit),
        "{} vs {limit}",
        cuts[&202]
    );
}

#[test]
fn rr_3_a_10_day_list_from_a_monday_covers_two_whole_weeks_its_sparse_second_one_judged_with_its_empty_days_as_rest(
) {
    let mut list = reasonable_week();
    // The second week's Monday holds two runs, so its four runs are held to the long-run share.
    let second: Vec<CalendarEvent> = [
        (0, easy(3.0)),
        (0, easy(3.0)),
        (1, easy(3.0)),
        (2, easy_as(12.0, "Long")),
    ]
    .into_iter()
    .enumerate()
    .map(|(n, (d, text))| {
        event(
            60 + n as i64,
            next_monday() + weeks(1) + days(d),
            "Run",
            Some(&text),
        )
    })
    .collect();
    list.extend(second);

    let (schedule, suggestions) = analyse(&list);

    assert_eq!(
        DateStretch::new(next_monday(), next_monday() + days(13)),
        CalendarWorkouts::span(day(Weekday::Tue), next_monday() + days(9), today())
    );
    assert_eq!(BTreeSet::from([0, 1]), schedule.whole_weeks);
    assert_eq!(
        Some(63),
        single_of(&suggestions, |s| rule(s, 2)).target_workout_id
    );
}

#[test]
fn lc_1_a_list_starting_on_a_thursday_leaves_its_partial_first_week_unjudged_for_volume_and_share_and_unused_as_a_baseline(
) {
    let thursday = today() + days(1);
    let mut list = vec![
        event(1, thursday, "Easy Run", Some(&easy(6.0))),
        event(6, thursday + days(1), "Easy Run", Some(&easy(4.0))),
        event(2, thursday + days(2), "Easy Run", Some(&easy(5.0))),
        event(
            3,
            thursday + days(3),
            "Long Run",
            Some(&easy_as(14.0, "Long")),
        ),
    ];
    list.extend(reasonable_week());

    // A 29 km partial week of four runs whose long run is half of it; with no runs on record the first
    // whole week sets the level, not that partial one.
    let (schedule, suggestions) = analyse_with(
        &list,
        Analyse {
            today: thursday,
            history: Some(vec![]),
            ..Analyse::default()
        },
    );

    assert_eq!(BTreeSet::from([1]), schedule.whole_weeks);
    assert!(
        suggestions.iter().all(|s| !(rule(s, 2) || rule(s, 1))),
        "{}",
        reasons(&suggestions)
    );
}

#[test]
fn lc_1_a_next_7_days_list_from_thursday_to_wednesday_judges_neither_of_its_partial_weeks() {
    let thursday = today() + days(1);
    let list: Vec<CalendarEvent> = [
        (0, easy(6.0)),
        (1, easy(8.0)),
        (2, easy(5.0)),
        (3, easy_as(14.0, "Long")),
        (5, easy(6.0)),
        (6, session(5.0)),
    ]
    .into_iter()
    .map(|(d, text)| event(10 + d, thursday + days(d), "Run", Some(&text)))
    .collect();

    let (schedule, suggestions) = analyse_with(
        &list,
        Analyse {
            today: thursday,
            ..Analyse::default()
        },
    );

    assert_eq!(BTreeSet::<i32>::new(), schedule.whole_weeks);
    assert_eq!(
        CalendarWorkouts::span(thursday, thursday + days(6), thursday),
        DateStretch::new(thursday, thursday + days(6))
    );
    assert!(
        suggestions.iter().all(|s| !rule(s, 2)),
        "{}",
        reasons(&suggestions)
    );
}

#[test]
fn lc_1_a_week_holding_a_workout_that_could_not_be_read_is_not_judged_for_volume_or_share() {
    let mut week = reasonable_week();
    week.extend([
        event(20, day(Weekday::Mon), "Easy Run", Some(&easy(15.0))),
        event(30, day(Weekday::Fri), "Fartlek", Some("By feel.")),
    ]);

    let (schedule, suggestions) = analyse(&week);

    assert_eq!(BTreeSet::<i32>::new(), schedule.whole_weeks);
    assert!(
        suggestions
            .iter()
            .all(|s| s.change != Some(ProposedChange::Trim)),
        "{}",
        reasons(&suggestions)
    );
}

#[test]
fn lc_3_beside_a_plan_week_already_over_its_limit_a_loose_run_is_cut_only_by_what_it_adds() {
    // The plan's own week holds 56 km against the 52 km its rule 1 allows; the loose Monday run adds 5 km.
    let mut list: Vec<CalendarEvent> = [
        (1, easy(10.0)),
        (2, session(6.0)),
        (3, easy(8.0)),
        (4, easy(4.0)),
        (5, easy(8.0)),
        (6, easy_as(16.0, "Long")),
    ]
    .into_iter()
    .map(|(d, text)| {
        in_plan(
            event(300 + d, next_monday() + days(d), "Plan run", Some(&text)),
            PLAN_FOLDER,
            d,
        )
    })
    .collect();
    list.push(event(40, next_monday(), "Easy Run", Some(&easy(5.0))));

    let suggestions = analyse_with(
        &list,
        Analyse {
            with_plan: true,
            plan_limits: BTreeMap::from([(next_monday(), 52_000.0)]),
            ..Analyse::default()
        },
    )
    .1;

    let trim = single_of(&suggestions, |s| rule(s, 1));
    // Only the loose run is cut, and only to the 3 km floor: the rest of what it adds is left for the
    // athlete.
    assert_eq!(
        vec![40],
        trim.week_edits
            .iter()
            .map(|e| e.workout_id)
            .collect::<Vec<_>>()
    );
    assert!((3_000.0 - single(trim.week_edits.clone()).volume_after).abs() <= 1e-6);
    assert!(
        trim.reason.contains(
            "61.0 km scheduled, 5.0 km over the 56.0 km your plan already holds that week"
        ),
        "{}",
        trim.reason
    );
    assert!(
        trim.reason.contains("That still leaves 3.0 km over"),
        "{}",
        trim.reason
    );
    assert!(suggestions
        .iter()
        .all(|s| s.target_workout_id.is_none() || s.target_workout_id == Some(40)));
}

#[test]
fn t4_rule_2_shortens_a_long_run_over_its_share_in_a_week_of_four_runs_and_leaves_a_week_of_three_alone(
) {
    let four: Vec<CalendarEvent> = [
        (1, easy(5.0)),
        (3, easy(5.0)),
        (5, easy(5.0)),
        (6, easy_as(13.0, "Long")),
    ]
    .into_iter()
    .map(|(d, text)| event(50 + d, next_monday() + days(d), "Run", Some(&text)))
    .collect();
    let three = without(four.clone(), 53);
    let share_met: Vec<CalendarEvent> = four
        .iter()
        .map(|e| {
            if e.id == 56 {
                event(56, e.date, "Run", Some(&easy_as(6.0, "Long")))
            } else {
                e.clone()
            }
        })
        .collect();

    let suggestions = analyse(&four).1;
    let share = single_of(&suggestions, |s| rule(s, 2));

    assert_eq!(Some(56), share.target_workout_id);
    assert_eq!(Some(ProposedChange::Shorten), share.change);
    assert!(share.writable, "{}", share.reason);
    assert!(analyse(&three).1.iter().all(|s| !rule(s, 2)));
    assert!(analyse(&share_met).1.iter().all(|s| !rule(s, 2)));
}

#[test]
fn t4_rule_0_eases_the_loose_runs_after_a_layoff_and_not_with_running_on_record() {
    // The runs on record stop 16 days before today.
    let gapped: Vec<RunActivity> = default_history()
        .into_iter()
        .filter(|r| r.start_date_local.date() < today() - days(16))
        .collect();

    let layoff: Vec<Suggestion> = analyse_with(
        &reasonable_week(),
        Analyse {
            history: Some(gapped),
            ..Analyse::default()
        },
    )
    .1
    .into_iter()
    .filter(|s| rule(s, 0))
    .collect();

    assert!(
        layoff
            .iter()
            .any(|s| s.target_workout_id.is_some() && s.calendar_workout),
        "{}",
        reasons(&layoff)
    );
    assert!(analyse(&reasonable_week()).1.iter().all(|s| !rule(s, 0)));
}

#[test]
fn t4_a_limited_day_gets_the_limited_card_an_unavailable_one_an_advisory_and_an_open_injury_silences_all_but_rule_8(
) {
    let saturday = day(Weekday::Sat);
    let limited = CalendarSpan {
        cap_sec: Some(1800),
        ..CalendarSpan::new(
            -1,
            SpanKind::Away,
            saturday,
            saturday,
            "",
            Some("Trip".to_string()),
            Availability::Limited,
        )
    };
    let away = CalendarSpan {
        availability: Availability::Unavailable,
        cap_sec: None,
        ..limited.clone()
    };
    let injury = InjuryReport::new(today() - days(1), "Sore calf", None);

    let capped = analyse_with(
        &reasonable_week(),
        Analyse {
            spans: vec![limited],
            ..Analyse::default()
        },
    )
    .1;
    let away_suggestions = analyse_with(
        &reasonable_week(),
        Analyse {
            spans: vec![away],
            ..Analyse::default()
        },
    )
    .1;
    let advisory = single_of(&away_suggestions, |s| s.rule_id == RuleIds::AWAY);
    let injured = analyse_with(
        &reasonable_week(),
        Analyse {
            reports: vec![injury],
            ..Analyse::default()
        },
    )
    .1;

    assert_eq!(
        Some(4),
        single_of(&capped, |s| s.rule_id == RuleIds::LIMITED).target_workout_id
    );
    assert!(capped.iter().all(|s| s.rule_id != RuleIds::AWAY));
    assert!(
        !advisory.writable && advisory.reason.contains(&format_short_date(saturday)),
        "{}",
        advisory.reason
    );
    assert!(
        !injured.is_empty() && injured.iter().all(|s| rule(s, 8)),
        "{}",
        injured
            .iter()
            .map(|s| s.rule_id.as_str())
            .collect::<Vec<_>>()
            .join(", ")
    );
}

#[test]
fn t5_back_to_back_sessions_turn_the_later_one_into_easy_running_of_the_same_duration_at_the_easy_band(
) {
    let mut week = without(reasonable_week(), 3);
    week.push(event(
        3,
        day(Weekday::Thu),
        "Threshold Run",
        Some(&session(4.0)),
    ));

    let (schedule, suggestions) = analyse(&week);
    let hard = single_of(&suggestions, |s| s.rule_id == RuleIds::HARD_DAYS);

    assert_eq!(Some(3), hard.target_workout_id);
    assert_eq!(Some(ProposedChange::RunEasy), hard.change);
    assert!(hard.writable, "{}", hard.reason);
    let steps = hard
        .after
        .as_ref()
        .and_then(|a| a.steps.clone())
        .expect("steps");
    let StepNode::Leaf(leaf) = single(steps) else {
        panic!("a single step")
    };
    assert_eq!(Some(bands().e), leaf.pace);
    let planned: f64 = single(
        schedule
            .plan
            .workouts
            .iter()
            .filter(|w| w.workout.id == 3)
            .collect(),
    )
    .zone_time_sec
    .values()
    .sum();
    assert!((planned - leaf.volume(VolumeUnit::TimeSec, false)).abs() <= 1.0);
}

#[test]
fn t5_a_loose_session_before_a_plans_session_is_the_one_eased_and_across_a_week_boundary_too() {
    let plan_wed = in_plan(
        event(300, day(Weekday::Wed), "Plan tempo", Some(&session(5.0))),
        PLAN_FOLDER,
        1,
    );
    let loose_tue = event(41, day(Weekday::Tue), "Hills", Some(&session(3.0)));
    let sunday_long = event(
        42,
        day(Weekday::Sun),
        "Long Run",
        Some(&easy_as(12.0, "Long")),
    );
    let monday_session = event(
        43,
        day(Weekday::Mon) + weeks(1),
        "Tempo",
        Some(&session(4.0)),
    );
    let hard_targets = |s: Vec<Suggestion>| -> Vec<Option<i64>> {
        s.iter()
            .filter(|s| s.rule_id == RuleIds::HARD_DAYS)
            .map(|s| s.target_workout_id)
            .collect()
    };

    assert_eq!(
        vec![Some(41)],
        hard_targets(
            analyse_with(
                &[plan_wed, loose_tue],
                Analyse {
                    with_plan: true,
                    ..Analyse::default()
                }
            )
            .1
        )
    );
    assert_eq!(
        vec![Some(43)],
        hard_targets(analyse(&[sunday_long, monday_session]).1)
    );
}

#[test]
fn races_are_hard_days_never_load_a_session_after_one_is_eased_and_a_long_run_beside_one_gets_an_advisory(
) {
    let saturday = day(Weekday::Sat);
    let race = CalendarEvent {
        r#type: Some("Run".to_string()),
        ..CalendarEvent::new(60, CalendarEvent::RACE_A, saturday, "Club 10K", None, None)
    };
    let sunday_session = event(61, saturday + days(1), "Tempo", Some(&session(4.0)));
    let sunday_long = event(
        62,
        saturday + days(1),
        "Long Run",
        Some(&easy_as(12.0, "Long")),
    );

    let (schedule, eased) = analyse(&[race.clone(), sunday_session]);
    let moved_suggestions = analyse(&[race, sunday_long]).1;
    let moved = single_of(&moved_suggestions, |s| s.rule_id == RuleIds::HARD_DAYS);

    assert_eq!(
        BTreeMap::from([(saturday, "Club 10K".to_string())]),
        schedule.races
    );
    assert!(schedule.plan.workouts.iter().all(|w| w.date != saturday));
    assert_eq!(
        Some(61),
        single_of(&eased, |s| s.rule_id == RuleIds::HARD_DAYS).target_workout_id
    );
    assert!(
        moved.reason.contains("the race Club 10K") && !moved.writable,
        "{}",
        moved.reason
    );
}

#[test]
fn t12_a_loose_workout_named_a_race_counts_as_load_and_as_a_hard_day_but_is_never_edited() {
    let race = event(
        70,
        day(Weekday::Sat),
        "Parkrun Race",
        Some("- Race 5km 3:30/km-3:40/km Pace"),
    );
    let friday = event(71, day(Weekday::Fri), "Tempo", Some(&session(4.0)));
    let mut list = without(reasonable_week(), 4);
    list.extend([race, friday]);

    let (schedule, suggestions) = analyse(&list);

    assert!(!schedule.loose.contains(&70) && schedule.fixed().contains(&70));
    assert_eq!(WorkoutKind::Race, kind_of(&schedule, 70));
    assert!(
        suggestions.iter().all(|s| s.target_workout_id != Some(70)),
        "{}",
        reasons(&suggestions)
    );
    // The Friday session before the race eases; the Sunday long run after it is asked to move.
    assert_eq!(
        vec![71],
        suggestions
            .iter()
            .filter(|s| s.rule_id == RuleIds::HARD_DAYS)
            .filter_map(|s| s.target_workout_id)
            .collect::<Vec<_>>()
    );
    let mv = single_of(&suggestions, |s| {
        s.rule_id == RuleIds::HARD_DAYS && s.target_workout_id.is_none()
    });
    assert!(
        mv.reason.contains("Long Run")
            && mv.reason.contains("the race Parkrun Race")
            && !mv.writable,
        "{}",
        mv.reason
    );
}

#[test]
fn rr_2_a_workout_on_a_race_events_day_is_the_race_whatever_its_name_counted_as_a_race_and_never_edited(
) {
    let sunday = day(Weekday::Sun);
    let race = CalendarEvent {
        r#type: Some("Run".to_string()),
        ..CalendarEvent::new(
            90,
            CalendarEvent::RACE_A,
            sunday,
            "Chicago Marathon",
            None,
            None,
        )
    };
    let marathon = event(
        91,
        sunday,
        "Chicago Marathon",
        Some("- 42.2km 4:45/km Pace"),
    );
    let mut week = without(reasonable_week(), 5);
    week.extend([race, marathon]);

    let (schedule, suggestions) = analyse_with(
        &week,
        Analyse {
            vdot: None,
            history: Some(history(32, today())),
            ..Analyse::default()
        },
    );

    assert_eq!(WorkoutKind::Race, kind_of(&schedule, 91));
    assert!(!schedule.loose.contains(&91) && schedule.fixed().contains(&91));
    assert!(
        suggestions.iter().all(|s| !(s.target_workout_id == Some(91)
            || s.reason.contains("Chicago Marathon is"))),
        "{}",
        reasons(&suggestions)
    );
}

/// The reasonable week with its Tuesday easy run written as `text`.
fn tuesday_as(text: &str) -> Vec<CalendarEvent> {
    let mut week = without(reasonable_week(), 1);
    week.push(event(1, day(Weekday::Tue), "Easy Run", Some(text)));
    week
}

#[test]
fn t8_a_step_faster_than_its_band_beyond_the_tolerance_is_re_paced_and_one_within_it_is_not() {
    let e = kotlin_round(bands().e.fast_sec_per_mi);
    let inside = format!(
        "- Easy 5mi {}/mi-{}/mi Pace",
        crate::time_format::format_pace(e - 3.0),
        crate::time_format::format_pace(e + 40.0)
    );
    let outside = format!(
        "- Easy 5mi {}/mi-{}/mi Pace",
        crate::time_format::format_pace(e - 8.0),
        crate::time_format::format_pace(e + 40.0)
    );

    assert!(analyse(&tuesday_as(&inside))
        .1
        .iter()
        .all(|s| s.rule_id != RuleIds::PACE));
    assert_eq!(
        Some(1),
        single_of(&analyse(&tuesday_as(&outside)).1, |s| s.rule_id
            == RuleIds::PACE)
        .target_workout_id
    );
    // Without a current fitness the paces are not judged.
    assert!(analyse_with(
        &tuesday_as(&outside),
        Analyse {
            vdot: None,
            ..Analyse::default()
        }
    )
    .1
    .iter()
    .all(|s| s.rule_id != RuleIds::PACE));
}

#[test]
fn rr_1_a_single_pace_is_judged_and_quoted_as_stated_so_one_at_the_easy_bands_edge_is_not_flagged()
{
    // The easy band's fast edge, slower than 8:20/mi, where 1% of the pace is more than the 5 s/mi
    // tolerance.
    let fast_edge = bands().e.fast_sec_per_mi;
    let edge = format!(
        "- Easy 10km {}/km Pace",
        crate::time_format::format_pace(fast_edge * 1000.0 / METERS_PER_MILE)
    );

    assert!(fast_edge * SINGLE_PACE_SPREAD > PACE_TOLERANCE_SEC_PER_MI);
    assert!(
        analyse(&tuesday_as(&edge))
            .1
            .iter()
            .all(|s| s.rule_id != RuleIds::PACE),
        "{edge}"
    );
    let suggestions = analyse(&tuesday_as("- Easy 10km 4:30/km Pace")).1;
    let fast = single_of(&suggestions, |s| s.rule_id == RuleIds::PACE);
    assert!(fast.reason.contains("asks for 4:30/km,"), "{}", fast.reason);
}

#[test]
fn t8_an_unlabelled_step_is_judged_against_the_fastest_band_a_repeats_leaf_is_re_paced_in_place_and_the_reason_gives_the_unit(
) {
    let b = bands();
    let t = b.t.expect("a T band").wire_text(DistanceUnit::KM);
    let i = b.i.expect("an I band");
    let too_fast_i = PaceBand::new(i.fast_sec_per_mi - 15.0, i.slow_sec_per_mi - 15.0)
        .wire_text(DistanceUnit::KM);
    let unlabelled = event(
        2,
        day(Weekday::Wed),
        "Tempo Run",
        Some(&format!("- 5km {t} Pace")),
    );
    let repeats = event(
        2,
        day(Weekday::Wed),
        "Intervals",
        Some(&format!(
            "5x\n- I 1km {too_fast_i} Pace\n- Jog 3m 15:00/mi-20:00/mi Pace intensity=rest"
        )),
    );
    let week = |w: CalendarEvent| {
        let mut week = without(reasonable_week(), 2);
        week.push(w);
        week
    };

    assert!(analyse(&week(unlabelled))
        .1
        .iter()
        .all(|s| s.rule_id != RuleIds::PACE));
    let suggestions = analyse(&week(repeats.clone())).1;
    let repaced = single_of(&suggestions, |s| s.rule_id == RuleIds::PACE);
    let steps = repaced
        .after
        .as_ref()
        .and_then(|a| a.steps.clone())
        .expect("steps");
    let StepNode::Repeat(block) = single(steps) else {
        panic!("a repeat block")
    };
    assert_eq!(5, block.reps);
    assert_eq!(Some(i), block.steps.first().expect("a step").pace);
    assert!(
        repaced.reason.contains(&format!(
            "faster than your current interval pace of {} (VDOT 45.0)",
            i.wire_text(DistanceUnit::KM)
        )),
        "{}",
        repaced.reason
    );

    let mile_suggestions = analyse_with(
        &week(repeats),
        Analyse {
            unit: DistanceUnit::MI,
            ..Analyse::default()
        },
    )
    .1;
    let miles = single_of(&mile_suggestions, |s| s.rule_id == RuleIds::PACE);
    assert!(
        miles.reason.contains(&format!(
            "faster than your current interval pace of {}",
            i.wire_text(DistanceUnit::MI)
        )),
        "{}",
        miles.reason
    );
}

#[test]
fn t9_a_run_written_in_miles_keeps_its_miles_when_re_paced() {
    let week = tuesday_as("- Easy 5mi 7:00/mi-7:20/mi Pace");

    let suggestions = analyse_with(
        &week,
        Analyse {
            unit: DistanceUnit::MI,
            ..Analyse::default()
        },
    )
    .1;
    let pace = single_of(&suggestions, |s| s.rule_id == RuleIds::PACE);

    assert_eq!(
        Some(format!(
            "- Easy 5mi {} Pace intensity=active",
            bands().e.wire_text(DistanceUnit::MI)
        )),
        pace.after.as_ref().map(|a| a.text.clone())
    );
    assert!(pace.reason.contains("asks for 7:00/mi"), "{}", pace.reason);
}

#[test]
fn a_single_pace_target_reads_as_a_band_either_side_of_it_and_a_trim_keeps_it_as_written() {
    let mut week = reasonable_week();
    week.push(event(
        20,
        day(Weekday::Mon),
        "Easy Run",
        Some("- Easy 10km 6:00/km Pace"),
    ));
    week.push(event(21, day(Weekday::Fri), "Easy Run", Some(&easy(8.0))));

    let (schedule, suggestions) = analyse(&week);

    let workout = single(
        schedule
            .plan
            .workouts
            .iter()
            .filter(|w| w.workout.id == 20)
            .collect(),
    );
    let pace = single(workout.workout.doc.as_ref().expect("a doc").leaves())
        .pace
        .expect("a pace");
    let per_mi = 360.0 * METERS_PER_MILE / 1000.0;
    assert!((per_mi * (1.0 - SINGLE_PACE_SPREAD) - pace.fast_sec_per_mi).abs() <= 1e-9);
    assert!((per_mi * (1.0 + SINGLE_PACE_SPREAD) - pace.slow_sec_per_mi).abs() <= 1e-9);
    let trim = single(
        week_edits(&suggestions)
            .into_iter()
            .filter(|e| e.workout_id == 20)
            .collect(),
    );
    assert!(trim.writable, "{trim:?}");
    assert!(
        Regex::new(r"^- Easy \d+(\.\d+)?km 6:00/km Pace intensity=active$")
            .expect("a valid pattern")
            .is_match(&trim.after.text)
            .expect("the pattern runs"),
        "{}",
        trim.after.text
    );
}

#[test]
fn t10_with_no_runs_on_record_there_is_no_rule_1_level_or_per_run_limit_to_judge_a_single_week_by()
{
    let mut week = without(reasonable_week(), 5);
    week.push(event(
        5,
        day(Weekday::Sun),
        "Long Run",
        Some(&easy_as(20.0, "Long")),
    ));

    let suggestions = analyse_with(
        &week,
        Analyse {
            history: Some(vec![]),
            ..Analyse::default()
        },
    )
    .1;

    assert!(
        suggestions.iter().all(|s| !rule(s, 1)),
        "{}",
        reasons(&suggestions)
    );
}

#[test]
fn t10_over_two_weeks_only_the_week_that_jumps_is_trimmed() {
    let mut list = reasonable_week();
    list.extend(reasonable_week().into_iter().map(|e| CalendarEvent {
        id: e.id + 10,
        date: e.date + weeks(1),
        ..e
    }));
    list.extend([
        event(
            30,
            day(Weekday::Mon) + weeks(1),
            "Easy Run",
            Some(&easy(10.0)),
        ),
        event(
            31,
            day(Weekday::Fri) + weeks(1),
            "Easy Run",
            Some(&easy(8.0)),
        ),
    ]);

    let cards = week_cards(&analyse(&list).1);

    assert_eq!(
        vec![format!("{}|{}", RuleIds::rule(1), next_monday() + weeks(1))],
        cards
            .iter()
            .map(|c| c.group_id.clone().unwrap_or_else(|| "null".to_string()))
            .collect::<Vec<_>>()
    );
    let trims = single(cards).week_edits;
    assert!(!trims.is_empty());
    assert!(
        trims.iter().all(|t| t.date >= next_monday() + weeks(1)),
        "{}",
        trims
            .iter()
            .map(|t| t.date.to_string())
            .collect::<Vec<_>>()
            .join(", ")
    );
}

#[test]
fn t10_a_loose_run_earlier_this_week_counts_as_a_hard_day_but_is_never_targeted() {
    let yesterday_long = event(
        80,
        today() - days(1),
        "Long Run",
        Some(&easy_as(12.0, "Long")),
    );
    let today_session = event(81, today(), "Tempo", Some(&session(4.0)));

    let (schedule, suggestions) = analyse(&[yesterday_long, today_session]);

    assert_eq!(
        Some(monday_on_or_before(today())),
        schedule.plan.folder.start_date
    );
    assert_eq!(
        vec![Some(81)],
        suggestions
            .iter()
            .filter(|s| s.rule_id == RuleIds::HARD_DAYS)
            .map(|s| s.target_workout_id)
            .collect::<Vec<_>>()
    );
    assert!(suggestions.iter().all(|s| s.target_workout_id != Some(80)));
}

#[test]
fn t10_a_list_starting_two_weeks_out_is_dated_from_its_own_monday() {
    let later: Vec<CalendarEvent> = reasonable_week()
        .into_iter()
        .map(|e| CalendarEvent {
            date: e.date + weeks(1),
            ..e
        })
        .collect();

    let (schedule, suggestions) = analyse(&later);

    assert_eq!(
        Some(next_monday() + weeks(1)),
        schedule.plan.folder.start_date
    );
    assert_eq!(
        Vec::<String>::new(),
        suggestions
            .iter()
            .map(|s| s.reason.clone())
            .collect::<Vec<_>>()
    );
}

#[test]
fn an_easy_run_with_no_pace_target_as_by_heart_rate_is_never_rewritten_so_its_trim_is_advisory() {
    let mut week = reasonable_week();
    week.extend([
        event(20, day(Weekday::Mon), "Easy Run", Some("- Easy 10km")),
        event(21, day(Weekday::Fri), "Easy Run", Some(&easy(8.0))),
    ]);

    let card = single(week_cards(&analyse(&week).1));
    let trims = &card.week_edits;

    assert!(
        trims.iter().any(|t| t.workout_id == 20 && !t.writable),
        "{trims:?}"
    );
    assert!(
        trims.iter().any(|t| t.workout_id == 21 && t.writable),
        "{trims:?}"
    );
    // The card still writes the runs it can, and lists the other for the athlete to make.
    assert!(card.writable, "{card:?}");
    assert!(
        card.plan_diff.iter().any(|l| l
            .proposed
            .as_ref()
            .is_some_and(|p| p.ends_with(", yourself)"))),
        "{:?}",
        card.plan_diff
    );
}

#[test]
fn a_workout_whose_steps_cannot_be_read_is_reported_and_skipped_never_guessed_at_and_notes_races_and_rides_are_not_read(
) {
    let unread = event(
        30,
        day(Weekday::Fri),
        "Fartlek",
        Some("Run by feel for 40 minutes with surges."),
    );
    let no_amount = CalendarEvent {
        doc: Some(WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some("strides"),
                None,
                None,
                None,
                None,
                StepIntensity::Active,
            ))],
        }),
        ..event(31, day(Weekday::Mon), "Strides", None)
    };
    let others = [
        event_of_type(32, day(Weekday::Fri), "Bike", Some(&easy(30.0)), "Ride"),
        CalendarEvent {
            category: CalendarEvent::RACE_A.to_string(),
            ..event(33, day(Weekday::Sat), "Club 10K", None)
        },
        CalendarEvent {
            category: "NOTE".to_string(),
            ..event(34, day(Weekday::Mon), "Stretch", Some("Mobility"))
        },
    ];
    let mut list = reasonable_week();
    list.extend([unread, no_amount]);
    list.extend(others);

    let (schedule, suggestions) = analyse(&list);

    let mut unreadable: Vec<i64> = schedule.unreadable.iter().map(|e| e.id).collect();
    unreadable.sort();
    assert_eq!(vec![30, 31], unreadable);
    assert_eq!(7, schedule.upcoming);
    assert!(schedule
        .plan
        .workouts
        .iter()
        .all(|w| ![30, 31, 32, 33, 34].contains(&w.workout.id)));
    // The race is a hard day next to the Sunday long run, which it asks to move; nothing else is
    // suggested.
    assert_eq!(
        vec![RuleIds::HARD_DAYS.to_string()],
        suggestions
            .iter()
            .map(|s| s.rule_id.clone())
            .collect::<Vec<_>>()
    );
}

#[test]
fn beside_an_applied_plan_its_workouts_count_as_load_and_only_the_loose_ones_are_ever_edited() {
    let plan: Vec<CalendarEvent> = reasonable_week()
        .into_iter()
        .map(|e| {
            let id = e.id;
            in_plan(CalendarEvent { id: id + 100, ..e }, PLAN_FOLDER, id)
        })
        .collect();
    let mut list = plan.clone();
    list.extend([
        event(40, day(Weekday::Mon), "Easy Run", Some(&easy(10.0))),
        event(41, day(Weekday::Thu), "Track Session", Some(&session(5.0))),
    ]);

    let (schedule, suggestions) = analyse_with(
        &list,
        Analyse {
            with_plan: true,
            ..Analyse::default()
        },
    );

    assert_eq!(BTreeSet::from([40, 41]), schedule.loose);
    assert_eq!(
        plan.iter().map(|e| e.id).collect::<BTreeSet<_>>(),
        schedule.fixed()
    );
    for s in &suggestions {
        assert!(
            s.calendar_workout
                && s.target_workout_id
                    .is_none_or(|id| schedule.loose.contains(&id)),
            "{s:?}"
        );
    }
    assert_eq!(
        Some(41),
        single_of(&suggestions, |s| s.rule_id == RuleIds::HARD_DAYS).target_workout_id
    );
    assert_eq!(vec![40, 41], week_edit_ids(&suggestions));
    let by_id: BTreeMap<i64, _> = week_edits(&suggestions)
        .into_iter()
        .map(|e| (e.workout_id, e))
        .collect();
    // The loose easy run goes to its 3 km floor first; the session gives the rest, keeping its 5 km of
    // tempo and at least a mile of warm-up and cool-down.
    assert!((3000.0 - by_id[&40].volume_after).abs() <= 1e-6);
    let session = &by_id[&41];
    assert!((6700.0 - session.volume_after).abs() <= 1e-6);
    let leaves = week_edit_after_leaves(session);
    assert!(
        leaves
            .iter()
            .filter(|l| l.label.as_deref() != Some("Tempo"))
            .map(|l| l.distance_m.expect("a distance"))
            .sum::<f64>()
            >= METERS_PER_MILE
    );
    assert_eq!(
        Some(5000.0),
        single(
            leaves
                .iter()
                .filter(|l| l.label.as_deref() == Some("Tempo"))
                .collect()
        )
        .distance_m
    );
}

#[test]
fn a_calendar_event_with_steps_alone_has_no_text_to_rewrite_exactly_so_its_edit_is_advisory() {
    let mut week = without(reasonable_week(), 1);
    week.push(CalendarEvent {
        description: None,
        ..event(
            1,
            day(Weekday::Tue),
            "Easy Run",
            Some("- Easy 8km 4:30/km-4:40/km Pace"),
        )
    });

    let suggestions = analyse(&week).1;
    let pace = single_of(&suggestions, |s| s.rule_id == RuleIds::PACE);

    assert!(!pace.writable, "{}", pace.reason);
    assert_eq!(Some(CALENDAR_UNWRITABLE), pace.advisory_reason.as_deref());
}

#[test]
fn no_loose_workout_from_today_means_no_schedule() {
    let past = event(50, today() - days(1), "Easy Run", Some(&easy(8.0)));
    let linked = in_plan(
        event(51, today() + days(1), "Easy Run", Some(&easy(8.0))),
        PLAN_FOLDER,
        9,
    );
    let moved = event(52, today() + days(2), "Easy Run", Some(&easy(8.0)));

    assert!(CalendarWorkouts::schedule(
        &[past, linked, moved.clone()],
        today(),
        today() + days(366),
        &BTreeSet::from([52]),
        &method(),
        Some(&bands()),
        DistanceUnit::KM,
    )
    .is_none());
    assert!(CalendarWorkouts::schedule(
        &[moved],
        today(),
        today() + days(366),
        &BTreeSet::new(),
        &method(),
        Some(&bands()),
        DistanceUnit::KM,
    )
    .is_some());
}
