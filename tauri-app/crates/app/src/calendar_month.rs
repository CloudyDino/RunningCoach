//! Pure, read-only projections for the Calendar month grid — `ui/CalendarMonth.kt`.

use std::collections::{HashMap, HashSet};
use std::fmt;

use chrono::{Datelike, Days, Months, NaiveDate, Weekday};
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::calendar_span::{CalendarSpan, EventSpans};
use runningcoach_domain::constants::{METERS_PER_MILE, RUN_TYPES};
use runningcoach_domain::date_format::format_short_date;
use runningcoach_domain::english_date_format::format_english_day_month;
use runningcoach_domain::event_status::{event_statuses, EventState};
use runningcoach_domain::num::KotlinSum;
use runningcoach_domain::plan_generator::volume_of;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::span_kind::SpanKind;
use runningcoach_domain::time_format::format_minutes;
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::{VolumeUnit, WorkoutDoc, Zone};

/// How far either side of the visible grid activities and events are read for pairing.
pub const PAIRING_MARGIN_DAYS: u64 = 7;

/// A read-only chip on the month grid.
#[derive(Debug, Clone, PartialEq)]
pub struct DayEntry {
    pub date: NaiveDate,
    pub title: String,
    pub state: EntryState,
    pub zone: Option<Zone>,
    pub race: bool,
    pub planned_distance_m: Option<f64>,
    pub planned_time_sec: Option<f64>,
    pub event: Option<CalendarEvent>,
    pub workout: Option<PlanWorkout>,
    pub activity: Option<RunActivity>,
    pub de_emphasised: bool,
    pub not_applied: bool,
    pub from_applied_plan: bool,
}

impl DayEntry {
    /// Whether a rebuilt chip represents the same upstream event, preview workout or run.
    pub fn same_as(&self, other: &DayEntry) -> bool {
        match (&self.event, self.not_applied, &self.activity) {
            (Some(event), _, _) => other.event.as_ref().is_some_and(|e| e.id == event.id),
            (None, true, _) => {
                other.not_applied
                    && other
                        .workout
                        .as_ref()
                        .zip(self.workout.as_ref())
                        .is_some_and(|(a, b)| a.id == b.id)
            }
            (None, false, Some(activity)) => {
                other.event.is_none()
                    && other.activity.as_ref().is_some_and(|a| a.id == activity.id)
            }
            _ => false,
        }
    }

    /// The stable identity a selector may round-trip without using caller metadata.
    pub fn key(&self) -> Option<SelectionKey> {
        if let Some(event) = &self.event {
            Some(SelectionKey::Event(event.id))
        } else if self.not_applied {
            self.workout.as_ref().map(|workout| SelectionKey::Workout {
                workout_id: workout.id,
                date: self.date,
            })
        } else {
            self.activity
                .as_ref()
                .map(|activity| SelectionKey::Activity(activity.id.clone()))
        }
    }

    /// How far a completed hard-session work interval ran outside its planned pace band.
    pub fn pace_miss_sec_per_mi(&self) -> Option<f64> {
        if self.state != EntryState::Completed
            || !matches!(
                self.zone,
                Some(Zone::M | Zone::SubT | Zone::T | Zone::I | Zone::R)
            )
        {
            return None;
        }
        let bands: Vec<_> = self
            .workout
            .as_ref()
            .and_then(|workout| workout.doc.as_ref())
            .map(|doc| doc.leaves())
            .unwrap_or_default()
            .into_iter()
            .filter(|step| workout_classifier::leaf_zone(step) == self.zone.unwrap())
            .filter_map(|step| step.pace)
            .collect();
        let work: Vec<_> = self
            .activity
            .iter()
            .flat_map(|activity| &activity.intervals)
            .filter(|interval| interval.r#type == "WORK" && interval.distance_m > 0.0)
            .collect();
        let miles = work.iter().map(|interval| interval.distance_m).kotlin_sum() / METERS_PER_MILE;
        if bands.is_empty() || miles <= 0.0 {
            return None;
        }
        let pace = work
            .iter()
            .map(|interval| interval.elapsed_time_sec as f64)
            .kotlin_sum()
            / miles;
        let fast = bands
            .iter()
            .map(|band| band.fast_sec_per_mi)
            .fold(f64::INFINITY, f64::min);
        let slow = bands
            .iter()
            .map(|band| band.slow_sec_per_mi)
            .fold(f64::NEG_INFINITY, f64::max);
        let miss = if pace < fast {
            pace - fast
        } else if pace > slow {
            pace - slow
        } else {
            0.0
        };
        (miss.abs() > PACE_MISS_TOLERANCE_SEC).then_some(miss)
    }
}

/// The display/outcome state of one Calendar chip.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum EntryState {
    Planned,
    Completed,
    Missed,
    Excused,
    Unplanned,
    Note,
    Unshared,
}

impl EntryState {
    pub fn planned(self) -> bool {
        matches!(self, Self::Planned | Self::Completed | Self::Missed)
    }
}

impl fmt::Display for EntryState {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(match self {
            Self::Planned => "PLANNED",
            Self::Completed => "COMPLETED",
            Self::Missed => "MISSED",
            Self::Excused => "EXCUSED",
            Self::Unplanned => "UNPLANNED",
            Self::Note => "NOTE",
            Self::Unshared => "UNSHARED",
        })
    }
}

const UNSHARED_TITLE: &str = "Strava activity";
pub const PACE_MISS_TOLERANCE_SEC: f64 = 5.0;

/// Opaque, tagged identity used by month/grid selection and by later Calendar writes.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum SelectionKey {
    Event(i64),
    Workout { workout_id: i64, date: NaiveDate },
    Activity(String),
    Span(i64),
}

impl fmt::Display for SelectionKey {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Event(id) => write!(f, "event:{id}"),
            Self::Workout { workout_id, date } => write!(f, "workout:{workout_id}:{date}"),
            Self::Activity(id) => write!(f, "activity:{id}"),
            Self::Span(id) => write!(f, "span:{id}"),
        }
    }
}

impl SelectionKey {
    /// The string crossing the JS boundary. Callers treat it as opaque and return it unchanged.
    pub fn opaque(&self) -> String {
        self.to_string()
    }

    /// Parse only the exact canonical forms emitted by [`SelectionKey::opaque`].
    pub fn parse_opaque(value: &str) -> Option<Self> {
        let key = if let Some(id) = value.strip_prefix("event:") {
            Self::Event(positive_id(id)?)
        } else if let Some(value) = value.strip_prefix("workout:") {
            let (workout_id, date) = value.split_once(':')?;
            Self::Workout {
                workout_id: positive_id(workout_id)?,
                date: NaiveDate::parse_from_str(date, "%Y-%m-%d").ok()?,
            }
        } else if let Some(id) = value.strip_prefix("activity:") {
            if id.is_empty() {
                return None;
            }
            Self::Activity(id.to_string())
        } else {
            let id = value.strip_prefix("span:")?;
            Self::Span(positive_id(id)?)
        };
        (key.opaque() == value).then_some(key)
    }
}

fn positive_id(value: &str) -> Option<i64> {
    value.parse().ok().filter(|id: &i64| *id > 0)
}

/// Dated workouts from the selected unapplied plan.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct UnappliedPlan {
    pub folder_id: i64,
    pub dated: Vec<(PlanWorkout, NaiveDate)>,
    pub applied_folder_id: Option<i64>,
    pub applied_moved: HashSet<i64>,
}

/// Inputs needed by `entries`, all already normalized into domain values.
#[derive(Debug, Clone, Default)]
pub struct EntryContext {
    pub today: NaiveDate,
    pub moved: HashMap<i64, i64>,
    pub walks_counted: bool,
    pub applied_folder_id: Option<i64>,
    pub prior_plan_names: HashMap<i64, String>,
    pub prior_plan_cutoff: Option<NaiveDate>,
}

/// One day's piece of an upstream availability span.
#[derive(Debug, Clone, PartialEq)]
pub struct SpanEntry {
    pub span: CalendarSpan,
    pub date: NaiveDate,
}

impl SpanEntry {
    pub fn label(&self) -> String {
        let availability = self.span.effective_availability();
        let limit = (availability == Availability::Limited)
            .then(|| availability_label(availability, self.span.cap_sec, " "));
        let name = self
            .span
            .label_name()
            .map(|name| name.trim().to_string())
            .filter(|name| !name.is_empty())
            .filter(|name| !name.eq_ignore_ascii_case(span_display_name(self.span.kind)));
        [
            Some(span_display_name(self.span.kind).to_string()),
            name,
            limit,
        ]
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join(" · ")
    }

    pub fn availability(&self) -> String {
        availability_label(self.span.effective_availability(), self.span.cap_sec, " · ")
    }

    pub fn light(&self) -> bool {
        !self.span.restricts()
    }

    pub fn hatched(&self) -> bool {
        self.span.kind == SpanKind::Away
    }

    pub fn starts(&self) -> bool {
        self.date == self.span.first
    }

    pub fn ends(&self) -> bool {
        self.date == self.span.last
    }

    pub fn shows_label(&self) -> bool {
        self.starts() || self.date.weekday() == Weekday::Mon
    }

    pub fn title(&self) -> String {
        if self.span.name.trim().is_empty() {
            span_display_name(self.span.kind).to_string()
        } else {
            self.span.name.clone()
        }
    }

    pub fn note(&self) -> Option<String> {
        self.span
            .note
            .as_ref()
            .map(|note| note.trim().to_string())
            .filter(|note| !note.is_empty())
    }

    pub fn dates(&self) -> String {
        if self.span.first == self.span.last {
            format_short_date(self.span.first)
        } else {
            format!(
                "{} – {}",
                format_short_date(self.span.first),
                format_short_date(self.span.last)
            )
        }
    }

    pub fn key(&self) -> SelectionKey {
        SelectionKey::Span(self.span.event_id)
    }
}

/// A grid day and all read-only content on it.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarDay {
    pub date: NaiveDate,
    pub in_month: bool,
    pub is_today: bool,
    pub entries: Vec<DayEntry>,
    pub spans: Vec<SpanEntry>,
}

/// One Monday-first grid row and its weekly figures.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarWeek {
    pub monday: NaiveDate,
    pub days: Vec<CalendarDay>,
    pub planned_distance_m: f64,
    pub done_distance_m: f64,
    pub planned: usize,
    pub done: usize,
    pub missed: usize,
}

/// The chip-or-span object whose detail is open.
#[derive(Debug, Clone, PartialEq)]
pub enum CalendarSelection {
    Entry(Box<DayEntry>),
    Span(SpanEntry),
}

impl CalendarSelection {
    pub fn key(&self) -> Option<SelectionKey> {
        match self {
            Self::Entry(entry) => entry.key(),
            Self::Span(span) => Some(span.key()),
        }
    }

    /// Rebuild a retained selection from the latest projection, matching stable identity.
    pub fn reproject(&self, weeks: &[CalendarWeek]) -> Self {
        match self {
            Self::Entry(selected) => weeks
                .iter()
                .flat_map(|week| &week.days)
                .flat_map(|day| &day.entries)
                .find(|entry| selected.same_as(entry))
                .cloned()
                .map(Box::new)
                .map(Self::Entry)
                .unwrap_or_else(|| self.clone()),
            Self::Span(selected) => weeks
                .iter()
                .flat_map(|week| &week.days)
                .flat_map(|day| &day.spans)
                .find(|span| span.span.event_id == selected.span.event_id)
                .cloned()
                .map(Self::Span)
                .unwrap_or_else(|| self.clone()),
        }
    }
}

/// Revisions carried from a holder's committed request snapshot into later stale-write checks.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub struct CalendarRevision {
    pub selection_epoch: u64,
    pub month_request: u64,
    pub folder_request: u64,
    pub source_revision: u64,
}

/// The visible and read ranges a holder needs to request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MonthReadWindows {
    pub grid_first: NaiveDate,
    pub grid_last: NaiveDate,
    pub paired_first: NaiveDate,
    pub paired_last: NaiveDate,
    pub earlier_span_first: NaiveDate,
    pub earlier_span_last: Option<NaiveDate>,
}

impl MonthReadWindows {
    pub fn for_month(month: NaiveDate) -> Self {
        let month = month.with_day(1).expect("a valid month start");
        let next = month
            .checked_add_months(Months::new(1))
            .expect("a calendar month with a successor");
        let last = next - Days::new(1);
        let grid_first = monday_on_or_before(month);
        let grid_last = sunday_on_or_after(last);
        let paired_first = grid_first - Days::new(PAIRING_MARGIN_DAYS);
        Self {
            grid_first,
            grid_last,
            paired_first,
            paired_last: grid_last + Days::new(PAIRING_MARGIN_DAYS),
            earlier_span_first: grid_first
                - Days::new(runningcoach_domain::calendar_span::READ_LOOKBACK_DAYS as u64),
            earlier_span_last: paired_first.pred_opt().filter(|last| {
                *last
                    >= grid_first
                        - Days::new(runningcoach_domain::calendar_span::READ_LOOKBACK_DAYS as u64)
            }),
        }
    }
}

/// All normalized read inputs for a month projection.
#[derive(Debug, Clone)]
pub struct MonthInput {
    pub month: NaiveDate,
    pub events: Vec<CalendarEvent>,
    pub activities: Vec<RunActivity>,
    pub matched_workouts: HashMap<i64, PlanWorkout>,
    pub context: EntryContext,
    pub unapplied: Option<UnappliedPlan>,
    pub revision: CalendarRevision,
}

/// A month projection and the exact revision/scope later consumers may round-trip.
#[derive(Debug, Clone, PartialEq)]
pub struct MonthProjection {
    pub month: NaiveDate,
    pub windows: MonthReadWindows,
    pub weeks: Vec<CalendarWeek>,
    pub revision: CalendarRevision,
}

/// Build the normalized month projection used by Calendar and shared read consumers.
pub fn build_month(input: MonthInput) -> MonthProjection {
    let month = input.month.with_day(1).expect("a valid month start");
    let windows = MonthReadWindows::for_month(month);
    let events = normalize_events(&input.events, windows.paired_first, windows.paired_last);
    let activities: Vec<_> = input
        .activities
        .iter()
        .filter(|activity| {
            let date = activity.start_date_local.date();
            windows.paired_first <= date
                && date <= windows.paired_last
                && date <= input.context.today
        })
        .cloned()
        .collect();
    let weeks = build_weeks(
        month,
        &events,
        &activities,
        &input.matched_workouts,
        &input.context,
        input.unapplied.as_ref(),
    );
    MonthProjection {
        month,
        windows,
        weeks,
        revision: input.revision,
    }
}

/// One chip per event/run, using the Kotlin oracle's stable ordering and pairing semantics.
pub fn entries(
    events: &[CalendarEvent],
    activities: &[RunActivity],
    matched_workouts: &HashMap<i64, PlanWorkout>,
    context: &EntryContext,
) -> Vec<DayEntry> {
    let paired_ids: HashSet<i64> = events.iter().map(|event| event.id).collect();
    let spans = EventSpans::spans(events);
    let span_ids: HashSet<i64> = spans.iter().map(|span| span.event_id).collect();
    let mut planned = event_statuses(
        &events
            .iter()
            .filter(|event| !span_ids.contains(&event.id))
            .cloned()
            .collect::<Vec<_>>(),
        activities,
        context.today,
    )
    .into_iter()
    .map(|status| {
        let event = status.event;
        let workout = event
            .plan_workout_id
            .or_else(|| context.moved.get(&event.id).copied())
            .and_then(|id| matched_workouts.get(&id))
            .cloned();
        let title = if event.name.trim().is_empty() {
            workout.as_ref().map_or_else(
                || {
                    if event.category == CalendarEvent::WORKOUT {
                        "Workout"
                    } else {
                        "Note"
                    }
                    .to_string()
                },
                |workout| workout.name.clone(),
            )
        } else {
            event.name.clone()
        };
        let prior_plan_name = event
            .plan_folder_id
            .filter(|folder_id| {
                Some(*folder_id) != context.applied_folder_id
                    && context
                        .prior_plan_cutoff
                        .is_some_and(|cutoff| event.date < cutoff)
            })
            .and_then(|folder_id| context.prior_plan_names.get(&folder_id));
        let from_applied_plan = event.plan_folder_id == context.applied_folder_id
            || context.moved.contains_key(&event.id);
        DayEntry {
            from_applied_plan,
            ..workout_entry(
                event.date,
                prior_plan_name
                    .map_or_else(|| title.clone(), |name| format!("From {name} · {title}")),
                if event.category != CalendarEvent::WORKOUT {
                    EntryState::Note
                } else {
                    match status.state {
                        EventState::Completed => EntryState::Completed,
                        EventState::Missed => EntryState::Missed,
                        EventState::Planned => EntryState::Planned,
                    }
                },
                workout,
                Some(event),
                status
                    .activity_id
                    .and_then(|id| activities.iter().find(|activity| activity.id == id))
                    .cloned(),
                context.walks_counted,
            )
        }
    })
    .collect::<Vec<_>>();
    planned.extend(
        activities
            .iter()
            .filter(|activity| {
                activity
                    .r#type
                    .as_deref()
                    .is_some_and(|kind| RUN_TYPES.contains(&kind))
                    && activity
                        .paired_event_id
                        .is_none_or(|id| !paired_ids.contains(&id))
            })
            .map(|activity| DayEntry {
                date: activity.start_date_local.date(),
                title: activity
                    .name
                    .as_deref()
                    .filter(|name| !name.trim().is_empty())
                    .unwrap_or("Run")
                    .to_string(),
                state: EntryState::Unplanned,
                zone: None,
                race: activity.race,
                planned_distance_m: None,
                planned_time_sec: None,
                event: None,
                workout: None,
                activity: Some(activity.clone()),
                de_emphasised: false,
                not_applied: false,
                from_applied_plan: false,
            }),
    );
    planned.extend(
        activities
            .iter()
            .filter(|activity| activity.r#type.is_none())
            .map(|activity| DayEntry {
                date: activity.start_date_local.date(),
                title: UNSHARED_TITLE.to_string(),
                state: EntryState::Unshared,
                zone: None,
                race: false,
                planned_distance_m: None,
                planned_time_sec: None,
                event: None,
                workout: None,
                activity: Some(activity.clone()),
                de_emphasised: false,
                not_applied: false,
                from_applied_plan: false,
            }),
    );
    let mut out = excused(planned, &spans, context);
    out.sort_by_key(|entry| entry.date);
    out
}

fn build_weeks(
    month: NaiveDate,
    events: &[CalendarEvent],
    activities: &[RunActivity],
    workouts: &HashMap<i64, PlanWorkout>,
    context: &EntryContext,
    unapplied: Option<&UnappliedPlan>,
) -> Vec<CalendarWeek> {
    let windows = MonthReadWindows::for_month(month);
    let hidden: HashMap<i64, &CalendarEvent> = unapplied
        .map(|preview| {
            events
                .iter()
                .filter(|event| {
                    event.category == CalendarEvent::WORKOUT
                        && (event.plan_folder_id.is_some()
                            || context.moved.contains_key(&event.id)
                            || preview.applied_moved.contains(&event.id))
                })
                .map(|event| (event.id, event))
                .collect()
        })
        .unwrap_or_default();
    let shown: Vec<_> = events
        .iter()
        .filter(|event| !hidden.contains_key(&event.id))
        .cloned()
        .collect();
    let not_applied = unapplied
        .into_iter()
        .flat_map(|preview| &preview.dated)
        .map(|(workout, date)| DayEntry {
            not_applied: true,
            ..workout_entry(
                *date,
                workout.name.clone(),
                EntryState::Planned,
                Some(workout.clone()),
                None,
                None,
                context.walks_counted,
            )
        })
        .collect::<Vec<_>>();
    let runs = entries(&shown, activities, workouts, context)
        .into_iter()
        .map(|entry| {
            let event = entry
                .activity
                .as_ref()
                .and_then(|activity| activity.paired_event_id)
                .and_then(|id| hidden.get(&id).copied());
            if entry.state != EntryState::Unplanned {
                entry
            } else if let Some(event) = event {
                DayEntry {
                    title: if event.name.trim().is_empty() {
                        entry.title
                    } else {
                        event.name.clone()
                    },
                    state: EntryState::Completed,
                    from_applied_plan: unapplied.is_some_and(|preview| {
                        event.plan_folder_id == preview.applied_folder_id
                            || preview.applied_moved.contains(&event.id)
                    }),
                    ..entry
                }
            } else {
                entry
            }
        });
    let mut by_date: HashMap<NaiveDate, Vec<DayEntry>> = HashMap::new();
    for entry in runs.chain(not_applied) {
        by_date.entry(entry.date).or_default().push(entry);
    }
    let spans = EventSpans::spans(events);
    let mut run_distance: HashMap<NaiveDate, Vec<f64>> = HashMap::new();
    for activity in activities.iter().filter(|activity| {
        activity
            .r#type
            .as_deref()
            .is_some_and(|kind| RUN_TYPES.contains(&kind))
    }) {
        run_distance
            .entry(activity.start_date_local.date())
            .or_default()
            .push(activity.distance_m.unwrap_or(0.0));
    }

    let mut weeks = Vec::new();
    let mut monday = windows.grid_first;
    while monday <= windows.grid_last {
        let days = (0..7)
            .map(|offset| {
                let date = monday + Days::new(offset);
                let covering: Vec<_> = EventSpans::covering(&spans, date)
                    .into_iter()
                    .cloned()
                    .map(|span| SpanEntry { span, date })
                    .collect();
                let ill = covering.iter().any(|entry| entry.span.dims_planned_work());
                let entries = by_date
                    .get(&date)
                    .into_iter()
                    .flatten()
                    .cloned()
                    .map(|mut entry| {
                        if ill && (entry.state.planned() || entry.state == EntryState::Excused) {
                            entry.de_emphasised = true;
                        }
                        entry
                    })
                    .collect();
                CalendarDay {
                    date,
                    in_month: date.year() == month.year() && date.month() == month.month(),
                    is_today: date == context.today,
                    entries,
                    spans: covering,
                }
            })
            .collect::<Vec<_>>();
        let scheduled: Vec<_> = days
            .iter()
            .flat_map(|day| &day.entries)
            .filter(|entry| entry.state.planned())
            .collect();
        weeks.push(CalendarWeek {
            monday,
            planned_distance_m: scheduled
                .iter()
                .map(|entry| entry.planned_distance_m.unwrap_or(0.0))
                .kotlin_sum(),
            done_distance_m: days
                .iter()
                .map(|day| {
                    run_distance
                        .get(&day.date)
                        .map(|values| values.iter().copied().kotlin_sum())
                        .unwrap_or(0.0)
                })
                .kotlin_sum(),
            planned: scheduled.len(),
            done: scheduled
                .iter()
                .filter(|entry| entry.state == EntryState::Completed)
                .count(),
            missed: scheduled
                .iter()
                .filter(|entry| entry.state == EntryState::Missed)
                .count(),
            days,
        });
        monday += chrono::Duration::days(7);
    }
    weeks
}

fn excused(
    entries: Vec<DayEntry>,
    spans: &[CalendarSpan],
    context: &EntryContext,
) -> Vec<DayEntry> {
    entries
        .into_iter()
        .map(|entry| {
            let ill = EventSpans::covering(spans, entry.date)
                .iter()
                .any(|span| span.dims_planned_work());
            if ill
                && entry.state == EntryState::Missed
                && of_replaced_plan(&entry, &context.moved, context.applied_folder_id)
            {
                DayEntry {
                    state: EntryState::Excused,
                    ..entry
                }
            } else {
                entry
            }
        })
        .collect()
}

fn of_replaced_plan(
    entry: &DayEntry,
    moved: &HashMap<i64, i64>,
    applied_folder_id: Option<i64>,
) -> bool {
    let Some(event) = &entry.event else {
        return false;
    };
    let Some(folder) = event.plan_folder_id else {
        return false;
    };
    let other = applied_folder_id
        .map(|applied| folder != applied)
        .unwrap_or(entry.workout.is_none());
    event.category == CalendarEvent::WORKOUT && other && !moved.contains_key(&event.id)
}

fn workout_entry(
    date: NaiveDate,
    title: String,
    state: EntryState,
    workout: Option<PlanWorkout>,
    event: Option<CalendarEvent>,
    activity: Option<RunActivity>,
    walks_counted: bool,
) -> DayEntry {
    let leaves = workout
        .as_ref()
        .and_then(|workout| workout.doc.as_ref())
        .map(|doc| doc.leaves())
        .unwrap_or_default();
    let planned_distance_m = if let Some(workout) = &workout {
        volume_from_workout(
            workout,
            &leaves,
            VolumeUnit::DistanceM,
            walks_counted,
            |step| step.distance_m,
        )
    } else {
        event
            .as_ref()
            .filter(|event| event.category == CalendarEvent::WORKOUT)
            .and_then(|event| event.distance_m.or(event.distance_target_m))
    };
    let planned_time_sec = if let Some(workout) = &workout {
        volume_from_workout(
            workout,
            &leaves,
            VolumeUnit::TimeSec,
            walks_counted,
            |step| step.duration_sec.map(f64::from),
        )
    } else {
        event
            .as_ref()
            .filter(|event| is_non_run_workout(event))
            .and_then(|event| event_duration(event, walks_counted))
    };
    DayEntry {
        date,
        title,
        state,
        zone: workout.as_ref().and_then(|workout| {
            workout
                .doc
                .as_ref()
                .map(|doc| workout_classifier::main_zone(&doc.steps))
        }),
        race: workout
            .as_ref()
            .is_some_and(workout_classifier::is_labelled_race)
            || event
                .as_ref()
                .is_some_and(|event| event.category.starts_with("RACE")),
        planned_distance_m,
        planned_time_sec,
        event,
        workout,
        activity,
        de_emphasised: false,
        not_applied: false,
        from_applied_plan: false,
    }
}

fn volume_from_workout(
    workout: &PlanWorkout,
    leaves: &[runningcoach_domain::workout_model::LeafStep],
    unit: VolumeUnit,
    walks_counted: bool,
    stated: impl Fn(&runningcoach_domain::workout_model::LeafStep) -> Option<f64>,
) -> Option<f64> {
    if leaves.iter().all(|step| stated(step).is_none()) {
        None
    } else {
        let volume = workout
            .doc
            .as_ref()
            .map(|doc| volume_of(&doc.steps, unit, walks_counted))
            .unwrap_or(0.0);
        (volume > 0.0).then_some(volume)
    }
}

fn event_duration(event: &CalendarEvent, walks_counted: bool) -> Option<f64> {
    let leaves = event
        .doc
        .as_ref()
        .map(|doc| doc.leaves())
        .unwrap_or_default();
    if leaves.iter().all(|step| step.duration_sec.is_none()) {
        return None;
    }
    let volume = event
        .doc
        .as_ref()
        .map(|doc| volume_of(&doc.steps, VolumeUnit::TimeSec, walks_counted))
        .unwrap_or(0.0);
    (volume > 0.0).then_some(volume)
}

fn is_non_run_workout(event: &CalendarEvent) -> bool {
    event.category == CalendarEvent::WORKOUT
        && event
            .r#type
            .as_deref()
            .is_some_and(|kind| !RUN_TYPES.contains(&kind))
}

fn normalize_events(
    events: &[CalendarEvent],
    from: NaiveDate,
    to: NaiveDate,
) -> Vec<CalendarEvent> {
    let mut seen = HashSet::new();
    calendar_event_ranges::overlapping(events, from, to)
        .into_iter()
        .filter(|event| seen.insert(event.id))
        .cloned()
        .collect()
}

fn sunday_on_or_after(date: NaiveDate) -> NaiveDate {
    monday_on_or_before(date) + Days::new(6)
}

fn span_display_name(kind: SpanKind) -> &'static str {
    match kind {
        SpanKind::Sick => "Sick",
        SpanKind::Injured => "Injured",
        SpanKind::Holiday => "Holiday",
        SpanKind::Away => "Away",
    }
}

fn availability_label(availability: Availability, cap_sec: Option<i32>, separator: &str) -> String {
    match (availability, cap_sec) {
        (Availability::Limited, Some(cap)) => {
            format!("Limited{separator}≤ {}", format_minutes(f64::from(cap)))
        }
        (Availability::Limited, None) => "Limited".to_string(),
        (Availability::Normal, _) => "Available".to_string(),
        (Availability::Unavailable, _) => "Unavailable".to_string(),
    }
}

/// Profile blocks as the workout detail draws them, in workout order.
pub fn profile_bars(doc: Option<&WorkoutDoc>) -> Vec<(Zone, f64)> {
    doc.map(|doc| doc.leaves())
        .unwrap_or_default()
        .into_iter()
        .map(|step| {
            (
                workout_classifier::leaf_zone(&step),
                step.volume(VolumeUnit::TimeSec, false),
            )
        })
        .filter(|(_, seconds)| *seconds > 0.0)
        .collect()
}

/// The docked drawer's initial planned entry on or after today, only in a grid holding today.
pub fn default_entry(weeks: &[CalendarWeek], today: NaiveDate) -> Option<&DayEntry> {
    let days: Vec<_> = weeks.iter().flat_map(|week| &week.days).collect();
    if !days.iter().any(|day| day.is_today) {
        return None;
    }
    days.into_iter()
        .filter(|day| day.date >= today)
        .flat_map(|day| &day.entries)
        .find(|entry| entry.state.planned())
}

/// A compact day-month label used by the agenda's range projection.
pub fn agenda_day_month(date: NaiveDate) -> String {
    format_english_day_month(date)
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDateTime;
    use runningcoach_domain::run_activity::ActivityInterval;
    use runningcoach_domain::workout_model::{
        DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
    };

    fn d(y: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, month, day).unwrap()
    }

    fn workout(id: i64, day: i32, name: &str) -> PlanWorkout {
        PlanWorkout {
            id,
            folder_id: 7,
            day,
            name: name.to_string(),
            description: None,
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some("easy"),
                    None,
                    Some(8_000.0),
                    Some(DistanceUnit::MI),
                    Some(PaceBand::new(480.0, 500.0)),
                    StepIntensity::Active,
                ))],
            }),
        }
    }

    fn event(id: i64, date: NaiveDate, workout_id: Option<i64>) -> CalendarEvent {
        CalendarEvent::new(
            id,
            CalendarEvent::WORKOUT,
            date,
            &format!("Event {id}"),
            Some(7),
            workout_id,
        )
    }

    fn run(
        id: &str,
        date: NaiveDate,
        paired_event_id: Option<i64>,
        distance_m: f64,
    ) -> RunActivity {
        RunActivity {
            id: id.to_string(),
            start_date_local: NaiveDateTime::new(
                date,
                chrono::NaiveTime::from_hms_opt(7, 0, 0).unwrap(),
            ),
            r#type: Some("Run".to_string()),
            distance_m: Some(distance_m),
            moving_time_sec: Some(2400),
            elapsed_time_sec: Some(2460),
            race: false,
            paired_event_id,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }

    fn projection(
        month: NaiveDate,
        events: Vec<CalendarEvent>,
        activities: Vec<RunActivity>,
        workouts: impl IntoIterator<Item = PlanWorkout>,
        today: NaiveDate,
    ) -> MonthProjection {
        build_month(MonthInput {
            month,
            events,
            activities,
            matched_workouts: workouts.into_iter().map(|w| (w.id, w)).collect(),
            context: EntryContext {
                today,
                ..Default::default()
            },
            unapplied: None,
            revision: CalendarRevision::default(),
        })
    }

    #[test]
    fn grid_and_read_windows_cover_four_five_and_six_week_months() {
        for (month, first, last, rows) in [
            (d(2027, 2, 1), d(2027, 2, 1), d(2027, 2, 28), 4),
            (d(2026, 12, 1), d(2026, 11, 30), d(2027, 1, 3), 5),
            (d(2026, 8, 1), d(2026, 7, 27), d(2026, 9, 6), 6),
        ] {
            let windows = MonthReadWindows::for_month(month);
            assert_eq!((windows.grid_first, windows.grid_last), (first, last));
            assert_eq!(windows.paired_first, first - Days::new(7));
            assert_eq!(windows.paired_last, last + Days::new(7));
            assert_eq!(
                projection(month, vec![], vec![], [], d(2026, 12, 9))
                    .weeks
                    .len(),
                rows
            );
        }
    }

    #[test]
    fn week_totals_follow_status_and_planned_workouts() {
        let easy = workout(1, 0, "Easy");
        let tempo = PlanWorkout {
            id: 2,
            name: "Tempo".to_string(),
            doc: Some(WorkoutDoc {
                steps: vec![
                    StepNode::Leaf(LeafStep::new(
                        Some("warm up"),
                        None,
                        Some(3_000.0),
                        Some(DistanceUnit::MI),
                        Some(PaceBand::new(400.0, 410.0)),
                        StepIntensity::Active,
                    )),
                    StepNode::Repeat(RepeatBlock {
                        reps: 2,
                        steps: vec![LeafStep::new(
                            Some("T"),
                            Some(900),
                            None,
                            None,
                            Some(PaceBand::new(400.0, 410.0)),
                            StepIntensity::Interval,
                        )],
                    }),
                ],
            }),
            ..easy.clone()
        };
        let events = vec![
            event(10, d(2026, 12, 1), Some(easy.id)),
            event(11, d(2026, 12, 2), Some(tempo.id)),
            event(12, d(2026, 12, 10), Some(tempo.id)),
        ];
        let result = projection(
            d(2026, 12, 1),
            events,
            vec![run("a1", d(2026, 12, 1), Some(10), 8_100.0)],
            [easy, tempo],
            d(2026, 12, 9),
        );
        let entries: HashMap<_, _> = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .filter_map(|entry| entry.event.as_ref().map(|event| (event.id, entry)))
            .collect();
        assert_eq!(entries[&10].state, EntryState::Completed);
        assert_eq!(entries[&11].state, EntryState::Missed);
        assert_eq!(entries[&12].state, EntryState::Planned);
        assert_eq!(entries[&10].zone, Some(Zone::E));
        assert_eq!(entries[&11].zone, Some(Zone::T));
        let first = &result.weeks[0];
        assert_eq!((first.planned, first.done, first.missed), (2, 1, 1));
        assert_eq!(first.done_distance_m, 8_100.0);
        assert!(
            (first.planned_distance_m - (8_000.0 + 3_000.0 + 1_800.0 / 405.0 * METERS_PER_MILE))
                .abs()
                < 1e-9
        );
    }

    #[test]
    fn explicit_non_run_workouts_use_parsed_duration_only() {
        let event = CalendarEvent {
            r#type: Some("WeightTraining".to_string()),
            distance_m: Some(0.0),
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some("strength"),
                    Some(2_100),
                    None,
                    None,
                    None,
                    StepIntensity::Active,
                ))],
            }),
            ..CalendarEvent::new(
                40,
                CalendarEvent::WORKOUT,
                d(2026, 12, 9),
                "Strength",
                None,
                None,
            )
        };
        let result = projection(d(2026, 12, 1), vec![event], vec![], [], d(2026, 12, 9));
        let entry = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .next()
            .unwrap();
        assert_eq!(entry.planned_time_sec, Some(2_100.0));
        assert_eq!(entry.planned_distance_m, Some(0.0));
    }

    #[test]
    fn replaced_ill_workout_is_excused_but_ordinary_miss_remains_missed() {
        let easy = workout(1, 0, "Easy");
        let events = vec![
            CalendarEvent::new(30, "SICK", d(2026, 12, 3), "Flu", None, None),
            CalendarEvent {
                distance_m: Some(6_100.0),
                ..CalendarEvent::new(
                    31,
                    CalendarEvent::WORKOUT,
                    d(2026, 12, 3),
                    "Old easy",
                    Some(99),
                    Some(555),
                )
            },
            CalendarEvent {
                distance_m: Some(6_000.0),
                ..CalendarEvent::new(
                    32,
                    CalendarEvent::WORKOUT,
                    d(2026, 12, 4),
                    "Old easy",
                    Some(99),
                    Some(556),
                )
            },
            event(33, d(2026, 12, 8), Some(easy.id)),
        ];
        let result = projection(d(2026, 12, 1), events, vec![], [easy], d(2026, 12, 9));
        let entries: HashMap<_, _> = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .filter_map(|entry| entry.event.as_ref().map(|event| (event.id, entry)))
            .collect();
        assert_eq!(entries[&31].state, EntryState::Excused);
        assert_eq!(entries[&32].state, EntryState::Missed);
        assert_eq!(result.weeks[0].missed, 1);
        assert_eq!(result.weeks[0].planned_distance_m, 6_000.0);
    }

    #[test]
    fn runs_pair_across_grid_edges_but_only_grid_dates_are_chips() {
        let easy = workout(1, 0, "Easy");
        let result = projection(
            d(2027, 2, 1),
            vec![event(30, d(2027, 2, 28), Some(easy.id))],
            vec![run("a30", d(2027, 3, 1), Some(30), 8_100.0)],
            [easy.clone()],
            d(2027, 3, 3),
        );
        let chip = &result.weeks.last().unwrap().days.last().unwrap().entries[0];
        assert_eq!(chip.state, EntryState::Completed);
        assert_eq!(chip.activity.as_ref().unwrap().id, "a30");

        let next = projection(
            d(2027, 3, 1),
            vec![event(30, d(2027, 2, 28), Some(easy.id))],
            vec![run("a30", d(2027, 3, 1), Some(30), 8_100.0)],
            [easy],
            d(2027, 3, 3),
        );
        assert!(next
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .all(|entry| entry.event.is_none()));
        assert_eq!(next.weeks[0].done_distance_m, 8_100.0);
    }

    #[test]
    fn unplanned_and_unshared_runs_never_change_planned_counts() {
        let mut stub = run("stub", d(2026, 12, 3), None, 0.0);
        stub.r#type = None;
        let result = projection(
            d(2026, 12, 1),
            vec![event(10, d(2026, 12, 1), None)],
            vec![run("loose", d(2026, 12, 2), None, 5_000.0), stub],
            [],
            d(2026, 12, 9),
        );
        let day_entries: HashMap<_, _> = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .filter(|day| !day.entries.is_empty())
            .map(|day| (day.date, &day.entries))
            .collect();
        assert_eq!(day_entries[&d(2026, 12, 2)][0].state, EntryState::Unplanned);
        assert_eq!(day_entries[&d(2026, 12, 3)][0].state, EntryState::Unshared);
        assert_eq!(day_entries[&d(2026, 12, 3)][0].title, "Strava activity");
        assert_eq!(
            (
                result.weeks[0].planned,
                result.weeks[0].done,
                result.weeks[0].missed,
                result.weeks[0].done_distance_m
            ),
            (1, 0, 1, 5_000.0)
        );
    }

    #[test]
    fn upstream_spans_cover_long_ranges_and_only_illness_dims_workouts() {
        let holiday = CalendarEvent {
            last_date: d(2027, 1, 2),
            description: Some("trip".to_string()),
            ..CalendarEvent::new(1, "HOLIDAY", d(2026, 11, 26), "Holiday", None, None)
        };
        let injury = CalendarEvent {
            last_date: d(2026, 12, 15),
            training_availability: Some("LIMITED".to_string()),
            max_training_time_sec: Some(2_700),
            ..CalendarEvent::new(2, "INJURED", d(2026, 12, 12), "Calf", None, None)
        };
        let result = projection(
            d(2026, 12, 1),
            vec![
                holiday,
                injury,
                event(3, d(2026, 12, 12), None),
                event(4, d(2026, 12, 24), None),
            ],
            vec![],
            [],
            d(2026, 12, 9),
        );
        let december_12 = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .find(|day| day.date == d(2026, 12, 12))
            .unwrap();
        assert_eq!(
            december_12
                .spans
                .iter()
                .map(|entry| entry.label())
                .collect::<Vec<_>>(),
            vec!["Injured · Calf · Limited ≤ 45 min", "Holiday"]
        );
        assert!(december_12.entries[0].de_emphasised);
        assert!(december_12
            .spans
            .iter()
            .any(|entry| entry.starts() && entry.shows_label()));
        let holiday_days: Vec<_> = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .filter(|day| day.spans.iter().any(|span| span.span.event_id == 1))
            .map(|day| day.date)
            .collect();
        assert_eq!(holiday_days.first(), Some(&d(2026, 11, 30)));
        assert_eq!(holiday_days.last(), Some(&d(2027, 1, 2)));
    }

    #[test]
    fn unapplied_preview_replaces_linked_events_and_keeps_applied_run_completed() {
        let applied = event(40, d(2026, 12, 8), Some(1));
        let easy = workout(1, 0, "Applied easy");
        let preview = PlanWorkout {
            id: 2,
            folder_id: 8,
            day: 3,
            name: "Preview tempo".to_string(),
            doc: easy.doc.clone(),
            description: None,
        };
        let mut input = MonthInput {
            month: d(2026, 12, 1),
            events: vec![applied.clone(), event(41, d(2026, 12, 10), Some(1))],
            activities: vec![run("r1", d(2026, 12, 8), Some(40), 8_100.0)],
            matched_workouts: HashMap::new(),
            context: EntryContext {
                today: d(2026, 12, 9),
                ..Default::default()
            },
            unapplied: Some(UnappliedPlan {
                folder_id: 8,
                dated: vec![(preview.clone(), d(2026, 12, 12))],
                applied_folder_id: Some(7),
                applied_moved: HashSet::new(),
            }),
            revision: CalendarRevision::default(),
        };
        input.context.applied_folder_id = Some(7);
        let result = build_month(input);
        let entries: Vec<_> = result
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .flat_map(|day| &day.entries)
            .collect();
        assert!(entries.iter().all(|entry| entry.event.is_none()));
        let done = entries
            .iter()
            .find(|entry| entry.activity.as_ref().is_some())
            .unwrap();
        assert_eq!(done.state, EntryState::Completed);
        assert!(done.from_applied_plan);
        let shown = entries.iter().find(|entry| entry.not_applied).unwrap();
        assert_eq!(shown.workout.as_ref().unwrap().id, preview.id);
        assert_eq!(shown.key().unwrap().opaque(), "workout:2:2026-12-12");
    }

    #[test]
    fn selection_keys_reproject_rebuilt_entries_and_preserve_span_identity() {
        let entry = workout_entry(
            d(2026, 12, 8),
            "Easy".to_string(),
            EntryState::Planned,
            Some(workout(1, 0, "Easy")),
            Some(event(10, d(2026, 12, 8), Some(1))),
            None,
            false,
        );
        assert_eq!(entry.key().unwrap(), SelectionKey::Event(10));
        let result = projection(
            d(2026, 12, 1),
            vec![event(10, d(2026, 12, 8), Some(1))],
            vec![],
            [workout(1, 0, "Renamed")],
            d(2026, 12, 9),
        );
        let reprojected = CalendarSelection::Entry(Box::new(entry)).reproject(&result.weeks);
        let CalendarSelection::Entry(rebuilt) = reprojected else {
            panic!("entry selection changed kind")
        };
        assert_eq!(rebuilt.workout.as_ref().unwrap().name, "Renamed");
        assert_eq!(SelectionKey::Span(4).opaque(), "span:4");
    }

    #[test]
    fn profile_default_entry_and_pace_miss_are_pure_read_projections() {
        let tempo = PlanWorkout {
            id: 2,
            name: "Tempo".to_string(),
            doc: Some(WorkoutDoc {
                steps: vec![
                    StepNode::Leaf(LeafStep::new(
                        Some("warm up"),
                        Some(600),
                        Some(1_500.0),
                        None,
                        Some(PaceBand::new(500.0, 520.0)),
                        StepIntensity::Warmup,
                    )),
                    StepNode::Leaf(LeafStep::new(
                        Some("T"),
                        Some(900),
                        None,
                        None,
                        Some(PaceBand::new(425.0, 435.0)),
                        StepIntensity::Interval,
                    )),
                ],
            }),
            ..workout(1, 0, "Easy")
        };
        assert_eq!(
            profile_bars(tempo.doc.as_ref())
                .iter()
                .map(|(zone, _)| *zone)
                .collect::<Vec<_>>(),
            vec![Zone::E, Zone::T]
        );
        let result = projection(
            d(2026, 12, 1),
            vec![event(3, d(2026, 12, 9), Some(tempo.id))],
            vec![],
            [tempo.clone()],
            d(2026, 12, 9),
        );
        assert_eq!(
            default_entry(&result.weeks, d(2026, 12, 9))
                .unwrap()
                .event
                .as_ref()
                .unwrap()
                .id,
            3
        );
        let mut activity = run("a3", d(2026, 12, 9), Some(3), 5_000.0);
        activity.intervals = vec![ActivityInterval {
            r#type: "WORK".to_string(),
            elapsed_time_sec: 413,
            distance_m: METERS_PER_MILE,
        }];
        let done = DayEntry {
            state: EntryState::Completed,
            zone: Some(Zone::T),
            workout: Some(tempo),
            activity: Some(activity),
            ..default_entry(&result.weeks, d(2026, 12, 9))
                .unwrap()
                .clone()
        };
        assert_eq!(done.pace_miss_sec_per_mi(), Some(-12.0));
    }

    #[test]
    fn normalized_projection_deduplicates_and_preserves_request_revision() {
        let one = event(1, d(2026, 12, 5), None);
        let duplicate = CalendarEvent::new(
            1,
            CalendarEvent::WORKOUT,
            d(2026, 12, 6),
            "Duplicate",
            None,
            None,
        );
        let revision = CalendarRevision {
            selection_epoch: 2,
            month_request: 3,
            folder_request: 5,
            source_revision: 7,
        };
        let result = build_month(MonthInput {
            month: d(2026, 12, 1),
            events: vec![one, duplicate],
            activities: vec![],
            matched_workouts: HashMap::new(),
            context: EntryContext {
                today: d(2026, 12, 9),
                ..Default::default()
            },
            unapplied: None,
            revision,
        });
        assert_eq!(
            result
                .weeks
                .iter()
                .flat_map(|week| &week.days)
                .flat_map(|day| &day.entries)
                .filter(|entry| entry.event.as_ref().is_some_and(|event| event.id == 1))
                .count(),
            1
        );
        assert_eq!(result.revision, revision);
    }

    #[test]
    fn selection_keys_only_parse_their_exact_opaque_forms() {
        let keys = [
            SelectionKey::Event(42),
            SelectionKey::Workout {
                workout_id: 7,
                date: d(2027, 3, 4),
            },
            SelectionKey::Activity("activity:with-separators".to_string()),
            SelectionKey::Span(9),
        ];
        for key in keys {
            assert_eq!(SelectionKey::parse_opaque(&key.opaque()), Some(key));
        }
        for invalid in [
            "",
            "event:1:extra",
            "event:+1",
            "workout:7:2027-03-4",
            "workout:7:2027-03-04:extra",
            "activity:",
            "span:-1",
        ] {
            assert!(SelectionKey::parse_opaque(invalid).is_none(), "{invalid}");
        }
    }
}
