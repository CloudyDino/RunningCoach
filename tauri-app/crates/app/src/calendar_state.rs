//! Holder-owned Calendar read state and the versioned, platform-neutral bridge DTO.

use chrono::NaiveDate;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::{ActivityInterval, RunActivity};
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::{DistanceUnit, WorkoutDoc};
use serde::{Deserialize, Serialize};

use crate::calendar_edit_gate::CalendarEditCapabilityV1;
use crate::calendar_month::{
    CalendarDay, CalendarRevision, CalendarSelection, CalendarWeek, DayEntry, EntryState,
    MonthProjection, SelectionKey, SpanEntry,
};

pub const CALENDAR_STATE_SCHEMA: u32 = 1;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CalendarNotice {
    PlanSettingsUnknown,
    PreferencesUnreadable,
    ActivityDetailsUnavailable,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CalendarReadFailure {
    pub code: String,
    pub message: String,
}

impl CalendarReadFailure {
    pub fn generic() -> Self {
        Self {
            code: "LOAD_FAILED".to_string(),
            message: "Couldn't load this page. Check your connection and try Refresh.".to_string(),
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct CalendarFolder {
    pub id: i64,
    pub name: String,
    pub method: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub enum CalendarAlignment {
    #[default]
    Empty,
    Aligned,
    Misaligned(String),
}

/// The committed state used by the holder and the later read-only Calendar screen.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct CalendarState {
    pub athlete_id: Option<String>,
    pub today: Option<NaiveDate>,
    pub month: Option<NaiveDate>,
    pub folders: Vec<CalendarFolder>,
    pub applied_folder_id: Option<i64>,
    pub selected_folder_id: Option<i64>,
    pub selection_followed_applied: bool,
    pub alignment: CalendarAlignment,
    pub projection: Option<MonthProjection>,
    pub selection: Option<CalendarSelection>,
    pub dismissed: bool,
    pub loading: bool,
    pub error: Option<CalendarReadFailure>,
    pub notices: Vec<CalendarNotice>,
    pub revision: u64,
    pub read_revision: CalendarRevision,
    pub edit_capability: Option<CalendarEditCapabilityV1>,
}

impl CalendarState {
    pub fn select(&mut self, selection: Option<CalendarSelection>) {
        self.selection = selection;
        self.dismissed = self.selection.is_none();
    }

    pub fn default_selection(&self) -> Option<CalendarSelection> {
        if self.selection.is_some() || self.dismissed {
            return None;
        }
        let today = self.today?;
        let projection = self.projection.as_ref()?;
        projection
            .weeks
            .iter()
            .flat_map(|week| &week.days)
            .find(|day| day.date == today)
            .and(Some(()))
            .and_then(|_| {
                projection
                    .weeks
                    .iter()
                    .flat_map(|week| &week.days)
                    .flat_map(|day| &day.entries)
                    .find(|entry| {
                        entry.date >= today
                            && matches!(
                                entry.state,
                                EntryState::Planned | EntryState::Completed | EntryState::Missed
                            )
                    })
                    .cloned()
                    .map(Box::new)
                    .map(CalendarSelection::Entry)
            })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarStateRevisionV1 {
    pub generation: u64,
    pub revision: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarFolderV1 {
    pub id: String,
    pub name: String,
    pub method: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarFailureV1 {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarNoticeV1 {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarReadRevisionV1 {
    pub selection_epoch: u64,
    pub month_request: u64,
    pub folder_request: u64,
    pub source_revision: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarStateV1 {
    pub schema_version: u32,
    pub athlete_id: Option<String>,
    pub today: Option<String>,
    pub month: Option<String>,
    pub folders: Vec<CalendarFolderV1>,
    pub applied_folder_id: Option<String>,
    pub selected_folder_id: Option<String>,
    pub aligned: bool,
    pub alignment_error: Option<String>,
    pub weeks: Vec<CalendarWeekV1>,
    pub selection: Option<CalendarSelectionV1>,
    pub default_selection: Option<CalendarSelectionV1>,
    pub dismissed: bool,
    pub loading: bool,
    pub error: Option<CalendarFailureV1>,
    pub notices: Vec<CalendarNoticeV1>,
    pub revision: u64,
    pub read_revision: CalendarReadRevisionV1,
    pub edit_capability: Option<CalendarEditCapabilityV1>,
}

impl From<&CalendarState> for CalendarStateV1 {
    fn from(state: &CalendarState) -> Self {
        let weeks = state
            .projection
            .as_ref()
            .map(|projection| projection.weeks.iter().map(CalendarWeekV1::from).collect())
            .unwrap_or_default();
        let (aligned, alignment_error) = match &state.alignment {
            CalendarAlignment::Aligned => (true, None),
            CalendarAlignment::Misaligned(message) => (false, Some(message.clone())),
            CalendarAlignment::Empty => (false, None),
        };
        Self {
            schema_version: CALENDAR_STATE_SCHEMA,
            athlete_id: state.athlete_id.clone(),
            today: state.today.map(|day| day.to_string()),
            month: state.month.map(|day| day.to_string()),
            folders: state
                .folders
                .iter()
                .map(|folder| CalendarFolderV1 {
                    id: folder.id.to_string(),
                    name: folder.name.clone(),
                    method: folder.method.clone(),
                })
                .collect(),
            applied_folder_id: state.applied_folder_id.map(|id| id.to_string()),
            selected_folder_id: state.selected_folder_id.map(|id| id.to_string()),
            aligned,
            alignment_error,
            weeks,
            selection: state.selection.as_ref().map(CalendarSelectionV1::from),
            default_selection: state
                .default_selection()
                .as_ref()
                .map(CalendarSelectionV1::from),
            dismissed: state.dismissed,
            loading: state.loading,
            error: state.error.as_ref().map(|error| CalendarFailureV1 {
                code: error.code.clone(),
                message: error.message.clone(),
            }),
            notices: state
                .notices
                .iter()
                .map(|notice| {
                    let (code, message) = match notice {
                        CalendarNotice::PlanSettingsUnknown => (
                            "PLAN_SETTINGS_UNKNOWN",
                            "Plan settings are unavailable; live calendar entries are still shown.",
                        ),
                        CalendarNotice::PreferencesUnreadable => (
                            "PREFERENCES_UNREADABLE",
                            "Saved plan settings could not be read.",
                        ),
                        CalendarNotice::ActivityDetailsUnavailable => (
                            "ACTIVITY_DETAILS_UNAVAILABLE",
                            "Some workout details could not be read.",
                        ),
                    };
                    CalendarNoticeV1 {
                        code: code.to_string(),
                        message: message.to_string(),
                    }
                })
                .collect(),
            revision: state.revision,
            read_revision: CalendarReadRevisionV1 {
                selection_epoch: state.read_revision.selection_epoch,
                month_request: state.read_revision.month_request,
                folder_request: state.read_revision.folder_request,
                source_revision: state.read_revision.source_revision,
            },
            edit_capability: state.edit_capability.clone(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarWeekV1 {
    pub start: String,
    pub days: Vec<CalendarDayV1>,
    pub planned_distance_m: f64,
    pub done_distance_m: f64,
    pub planned: usize,
    pub done: usize,
    pub missed: usize,
}

impl From<&CalendarWeek> for CalendarWeekV1 {
    fn from(week: &CalendarWeek) -> Self {
        Self {
            start: week.monday.to_string(),
            days: week.days.iter().map(CalendarDayV1::from).collect(),
            planned_distance_m: week.planned_distance_m,
            done_distance_m: week.done_distance_m,
            planned: week.planned,
            done: week.done,
            missed: week.missed,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarDayV1 {
    pub day: String,
    pub in_month: bool,
    pub today: bool,
    pub entries: Vec<CalendarEntryV1>,
    pub spans: Vec<CalendarSpanV1>,
}

impl From<&CalendarDay> for CalendarDayV1 {
    fn from(day: &CalendarDay) -> Self {
        Self {
            day: day.date.to_string(),
            in_month: day.in_month,
            today: day.is_today,
            entries: day.entries.iter().map(CalendarEntryV1::from).collect(),
            spans: day.spans.iter().map(CalendarSpanV1::from).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarEntryV1 {
    pub key: Option<String>,
    pub day: String,
    pub title: String,
    pub status: String,
    pub zone: Option<String>,
    pub race: bool,
    pub planned_distance_m: Option<f64>,
    pub planned_time_sec: Option<f64>,
    pub de_emphasised: bool,
    pub not_applied: bool,
    pub from_applied_plan: bool,
    pub pace_miss_sec_per_mi: Option<f64>,
    pub event: Option<CalendarEventV1>,
    pub workout: Option<CalendarWorkoutV1>,
    pub activity: Option<CalendarActivityV1>,
}

impl From<&DayEntry> for CalendarEntryV1 {
    fn from(entry: &DayEntry) -> Self {
        Self {
            key: entry.key().map(|key| key.opaque()),
            day: entry.date.to_string(),
            title: entry.title.clone(),
            status: entry.state.to_string(),
            zone: entry.zone.map(|zone| format!("{zone:?}")),
            race: entry.race,
            planned_distance_m: entry.planned_distance_m,
            planned_time_sec: entry.planned_time_sec,
            de_emphasised: entry.de_emphasised,
            not_applied: entry.not_applied,
            from_applied_plan: entry.from_applied_plan,
            pace_miss_sec_per_mi: entry.pace_miss_sec_per_mi(),
            event: entry.event.as_ref().map(CalendarEventV1::from),
            workout: entry.workout.as_ref().map(CalendarWorkoutV1::from),
            activity: entry.activity.as_ref().map(CalendarActivityV1::from),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarEventV1 {
    pub id: String,
    pub category: String,
    pub day: String,
    pub last_day: String,
    pub name: String,
    pub plan_folder_id: Option<String>,
    pub plan_workout_id: Option<String>,
    pub description: Option<String>,
    pub distance_m: Option<f64>,
    pub distance_target_m: Option<f64>,
    pub workout_doc: Option<CalendarWorkoutDocV1>,
}

impl From<&CalendarEvent> for CalendarEventV1 {
    fn from(event: &CalendarEvent) -> Self {
        Self {
            id: event.id.to_string(),
            category: event.category.clone(),
            day: event.date.to_string(),
            last_day: event.last_date.to_string(),
            name: event.name.clone(),
            plan_folder_id: event.plan_folder_id.map(|id| id.to_string()),
            plan_workout_id: event.plan_workout_id.map(|id| id.to_string()),
            description: event.description.clone(),
            distance_m: event.distance_m,
            distance_target_m: event.distance_target_m,
            workout_doc: event.doc.as_ref().map(CalendarWorkoutDocV1::from),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarWorkoutV1 {
    pub id: String,
    pub folder_id: String,
    pub day: i32,
    pub name: String,
    pub description: Option<String>,
    pub workout_doc: Option<CalendarWorkoutDocV1>,
}

impl From<&PlanWorkout> for CalendarWorkoutV1 {
    fn from(workout: &PlanWorkout) -> Self {
        Self {
            id: workout.id.to_string(),
            folder_id: workout.folder_id.to_string(),
            day: workout.day,
            name: workout.name.clone(),
            description: workout.description.clone(),
            workout_doc: workout.doc.as_ref().map(CalendarWorkoutDocV1::from),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarWorkoutDocV1 {
    pub steps: Vec<CalendarWorkoutStepV1>,
}

impl From<&WorkoutDoc> for CalendarWorkoutDocV1 {
    fn from(doc: &WorkoutDoc) -> Self {
        Self {
            steps: doc
                .leaves()
                .into_iter()
                .map(|step| {
                    let zone = workout_classifier::leaf_zone(&step);
                    CalendarWorkoutStepV1 {
                        label: step.label,
                        zone: Some(format!("{zone:?}")),
                        duration_sec: step.duration_sec,
                        distance_m: step.distance_m,
                        distance_unit: step.distance_unit.map(|unit| {
                            match unit {
                                DistanceUnit::MI => "mi",
                                DistanceUnit::KM => "km",
                            }
                            .to_string()
                        }),
                        pace: step
                            .pace
                            .map(|pace| [pace.fast_sec_per_mi, pace.slow_sec_per_mi]),
                        intensity: step.intensity.wire().to_string(),
                    }
                })
                .collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarWorkoutStepV1 {
    pub label: Option<String>,
    pub zone: Option<String>,
    pub duration_sec: Option<i32>,
    pub distance_m: Option<f64>,
    pub distance_unit: Option<String>,
    pub pace: Option<[f64; 2]>,
    pub intensity: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarActivityV1 {
    pub id: String,
    pub day: String,
    pub name: Option<String>,
    pub activity_type: Option<String>,
    pub distance_m: Option<f64>,
    pub moving_time_sec: Option<i32>,
    pub elapsed_time_sec: Option<i32>,
    pub race: bool,
    pub paired_event_id: Option<String>,
    pub pace_sec_per_mi: Option<f64>,
    pub average_heartrate: Option<f64>,
    pub intervals: Vec<CalendarActivityIntervalV1>,
}

impl From<&RunActivity> for CalendarActivityV1 {
    fn from(activity: &RunActivity) -> Self {
        Self {
            id: activity.id.clone(),
            day: activity.start_date_local.to_string(),
            name: activity.name.clone(),
            activity_type: activity.r#type.clone(),
            distance_m: activity.distance_m,
            moving_time_sec: activity.moving_time_sec,
            elapsed_time_sec: activity.elapsed_time_sec,
            race: activity.race,
            paired_event_id: activity.paired_event_id.map(|id| id.to_string()),
            pace_sec_per_mi: activity.pace_sec_per_mi(),
            average_heartrate: activity.average_heartrate,
            intervals: activity
                .intervals
                .iter()
                .map(CalendarActivityIntervalV1::from)
                .collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarActivityIntervalV1 {
    pub kind: String,
    pub elapsed_time_sec: i32,
    pub distance_m: f64,
}

impl From<&ActivityInterval> for CalendarActivityIntervalV1 {
    fn from(interval: &ActivityInterval) -> Self {
        Self {
            kind: interval.r#type.clone(),
            elapsed_time_sec: interval.elapsed_time_sec,
            distance_m: interval.distance_m,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarSpanV1 {
    pub key: String,
    pub event_id: String,
    pub day: String,
    pub first: String,
    pub last: String,
    pub kind: String,
    pub name: String,
    pub note: Option<String>,
    pub availability: String,
    pub cap_sec: Option<i32>,
    pub can_train_sports: Option<Vec<String>>,
    pub external_id: Option<String>,
    pub injury_report: bool,
    pub injury_resolved_on: Option<String>,
    pub label: String,
    pub title: String,
    pub dates: String,
    pub starts: bool,
    pub ends: bool,
    pub shows_label: bool,
}

impl From<&SpanEntry> for CalendarSpanV1 {
    fn from(entry: &SpanEntry) -> Self {
        let span = &entry.span;
        Self {
            key: SelectionKey::Span(span.event_id).opaque(),
            event_id: span.event_id.to_string(),
            day: entry.date.to_string(),
            first: span.first.to_string(),
            last: span.last.to_string(),
            kind: span_kind(span),
            name: span.name.clone(),
            note: span.note.clone(),
            availability: format!("{:?}", span.effective_availability()),
            cap_sec: span.cap_sec,
            can_train_sports: span.can_train_sports.clone(),
            external_id: span.external_id.clone(),
            injury_report: span.injury_report_event(),
            injury_resolved_on: span.injury_resolved_on().map(|date| date.to_string()),
            label: entry.label(),
            title: entry.title(),
            dates: entry.dates(),
            starts: entry.starts(),
            ends: entry.ends(),
            shows_label: entry.shows_label(),
        }
    }
}

fn span_kind(span: &CalendarSpan) -> String {
    format!("{:?}", span.kind)
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum CalendarSelectionV1 {
    Entry { entry: Box<CalendarEntryV1> },
    Span { span: Box<CalendarSpanV1> },
}

impl From<&CalendarSelection> for CalendarSelectionV1 {
    fn from(selection: &CalendarSelection) -> Self {
        match selection {
            CalendarSelection::Entry(entry) => Self::Entry {
                entry: Box::new(CalendarEntryV1::from(entry.as_ref())),
            },
            CalendarSelection::Span(span) => Self::Span {
                span: Box::new(CalendarSpanV1::from(span)),
            },
        }
    }
}
