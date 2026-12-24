//! Immutable Dashboard state and its canonical bridge DTOs.

use std::collections::HashMap;

use chrono::{DateTime, NaiveDate, Utc};
use runningcoach_data::preference_records::PlanRecord;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::constants::{METERS_PER_MILE, RUN_TYPES};
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::training_method::{method_implied_by, MethodBands, MethodId};
use runningcoach_domain::week_volume::WeekVolume;
use runningcoach_domain::wellness::WellnessSeries;
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_kind_classifier;
use runningcoach_domain::workout_model::{PaceBand, StepNode, Zone};
use serde::{Deserialize, Serialize};

use crate::calendar_month::DayEntry;
use crate::dashboard_figures::WeekSplit;
use crate::suggestions_summary::SuggestionsSummarySnapshot;

use super::dashboard_fitness::{FitnessView, FitnessViewV1};
use super::dashboard_readiness::{ReadinessView, ReadinessViewV1};
use super::effective_form::{
    EffectiveFormV1, EffectiveFormView, FormDisplay, EFFECTIVE_FORM_SCHEMA,
};
use super::season::{Season, SeasonV1};

pub const DASHBOARD_STATE_SCHEMA: u32 = 1;
pub const RECENT_RUNS: usize = 10;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum DashboardAnalysisStatus {
    Idle,
    Loading,
    Ready,
    Error,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardAnalysisRowV1 {
    pub title: String,
    pub detail: String,
}

/// The shared, versioned analysis slice consumed by the Dashboard card.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardAnalysisV1 {
    pub state: DashboardAnalysisStatus,
    pub loading: bool,
    pub error: Option<String>,
    pub rows: Vec<DashboardAnalysisRowV1>,
    pub count: usize,
    pub writable_count: usize,
}

pub fn dashboard_analysis(
    snapshot: &SuggestionsSummarySnapshot,
    athlete_id: &str,
) -> DashboardAnalysisV1 {
    let selected = snapshot
        .state
        .athlete_id
        .as_deref()
        .is_some_and(|selected| selected == athlete_id)
        .then_some(&snapshot.state.card);
    let loading = selected.is_some_and(|card| card.loading);
    let error = selected.and_then(|card| card.error.clone());
    let rows = selected.map_or(&[][..], |card| card.rows.as_slice());
    let count = selected.map_or(0, |card| card.actionable_count);
    let state = if loading {
        DashboardAnalysisStatus::Loading
    } else if error.is_some() {
        DashboardAnalysisStatus::Error
    } else if snapshot.has_completed_analysis(athlete_id) {
        DashboardAnalysisStatus::Ready
    } else {
        DashboardAnalysisStatus::Idle
    };
    DashboardAnalysisV1 {
        state,
        loading,
        error,
        rows: rows
            .iter()
            .map(|row| DashboardAnalysisRowV1 {
                title: row.title.clone(),
                detail: row.detail.clone(),
            })
            .collect(),
        count,
        writable_count: snapshot.writable_count(athlete_id),
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct PlanContext {
    pub plan_id: Option<i64>,
    pub plan_name: Option<String>,
    pub this_week: Vec<DayEntry>,
    pub upcoming: Vec<DayEntry>,
    pub planned_weeks: Vec<(NaiveDate, f64)>,
    pub paces: HashMap<Zone, PaceBand>,
    pub active_span: Option<CalendarSpan>,
    pub plan_week: Option<String>,
    pub season: Option<Season>,
    pub week_splits: HashMap<NaiveDate, WeekSplit>,
    pub split_coverage_start: NaiveDate,
    pub paces_estimated: bool,
    pub paces_projected: bool,
    pub paces_start_date: Option<NaiveDate>,
    pub paces_before_start: bool,
}

impl PlanContext {
    pub fn planned_distance_this_week_m(&self) -> f64 {
        self.this_week
            .iter()
            .map(|entry| entry.planned_distance_m.unwrap_or(0.0))
            .fold(0.0, |sum, value| sum + value)
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct DashboardState {
    pub athlete_id: String,
    pub loading: bool,
    pub error: Option<String>,
    pub today: Option<NaiveDate>,
    pub recent: Vec<RunActivity>,
    pub weeks: Vec<WeekVolume>,
    pub wellness: Vec<WellnessSeries>,
    pub readiness: Option<ReadinessView>,
    pub fitness: Option<FitnessView>,
    pub plan: Option<PlanContext>,
    pub plan_unavailable: bool,
    pub no_plan_applied: bool,
    pub ceiling_m: Option<f64>,
    pub loaded_at: Option<DateTime<Utc>>,
    pub local_record_missing: bool,
    pub effective_form: EffectiveFormView,
}

impl DashboardState {
    pub fn today_workouts(&self) -> Vec<&DayEntry> {
        let Some(today) = self.today else {
            return Vec::new();
        };
        self.plan
            .as_ref()
            .into_iter()
            .flat_map(|plan| &plan.upcoming)
            .filter(|entry| entry.date == today)
            .collect()
    }

    pub fn recent_projection(&self) -> Vec<RecentRun> {
        self.recent
            .iter()
            .take(RECENT_RUNS)
            .map(RecentRun::from)
            .collect()
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct RecentRun {
    pub id: String,
    pub date: NaiveDate,
    pub name: String,
    pub distance_m: Option<f64>,
    pub elapsed_time_sec: Option<i32>,
    pub moving_time_sec: Option<i32>,
    pub moving_pace_sec_per_km: Option<f64>,
    pub moving_pace_sec_per_mi: Option<f64>,
    pub average_heartrate: Option<f64>,
}

impl From<&RunActivity> for RecentRun {
    fn from(run: &RunActivity) -> Self {
        let moving_pace_sec_per_km = moving_pace(run, 1_000.0);
        let moving_pace_sec_per_mi = moving_pace(run, METERS_PER_MILE);
        Self {
            id: run.id.clone(),
            date: run.start_date_local.date(),
            name: run
                .name
                .clone()
                .filter(|name| !name.trim().is_empty())
                .unwrap_or_else(|| "Run".to_string()),
            distance_m: run
                .distance_m
                .filter(|value| value.is_finite() && *value > 0.0),
            elapsed_time_sec: run.elapsed_time_sec.filter(|value| *value >= 0),
            moving_time_sec: run.moving_time_sec.filter(|value| *value >= 0),
            moving_pace_sec_per_km,
            moving_pace_sec_per_mi,
            average_heartrate: run.average_heartrate.filter(|value| value.is_finite()),
        }
    }
}

fn moving_pace(run: &RunActivity, unit_m: f64) -> Option<f64> {
    let distance = run
        .distance_m
        .filter(|distance| distance.is_finite() && *distance > 0.0)?;
    let seconds = run.moving_time_sec.filter(|seconds| *seconds > 0)? as f64;
    let value = seconds * unit_m / distance;
    value.is_finite().then_some(value)
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PaceRowV1 {
    pub zone: String,
    pub label: String,
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PaceCardV1 {
    pub vdot: Option<f64>,
    pub rows: Vec<PaceRowV1>,
}

pub fn pace_card(paces: &HashMap<Zone, PaceBand>) -> PaceCardV1 {
    let method = method_implied_by(paces);
    let vdot = method.vdot_from_paces(paces);
    let bands = vdot.and_then(|value| method.bands(value).ok());
    if method.id() == MethodId::Singles {
        let mut rows = Vec::new();
        if let Some(band) = paces
            .get(&Zone::E)
            .or_else(|| bands.as_ref().map(|bands| &bands.e))
        {
            rows.push(pace_row(Zone::E, zone_name_with_code(Zone::E), *band));
        }
        rows.extend(singles_rows(
            paces.get(&Zone::SubT).copied(),
            bands.as_ref(),
        ));
        return PaceCardV1 { vdot, rows };
    }
    let derived = bands
        .as_ref()
        .map(|bands| bands.by_zone().into_iter().collect::<HashMap<_, _>>())
        .unwrap_or_default();
    PaceCardV1 {
        vdot,
        rows: [Zone::E, Zone::M, Zone::T, Zone::I, Zone::R]
            .into_iter()
            .filter_map(|zone| {
                paces
                    .get(&zone)
                    .or_else(|| derived.get(&zone))
                    .copied()
                    .map(|band| pace_row(zone, zone_name_with_code(zone), band))
            })
            .collect(),
    }
}

fn singles_rows(own: Option<PaceBand>, bands: Option<&MethodBands>) -> Vec<PaceRowV1> {
    let Some(bands) = bands else {
        return own
            .map(|band| pace_row(Zone::SubT, "Sub-T".to_string(), band))
            .into_iter()
            .collect();
    };
    let repetitions = [
        (bands.sub_t3, "3 min"),
        (bands.sub_t6, "6 min"),
        (bands.sub_t10, "10 min"),
    ]
    .into_iter()
    .filter_map(|(band, label)| band.map(|band| (band, label)))
    .collect::<Vec<_>>();
    let replace = own.and_then(|own| {
        repetitions
            .iter()
            .enumerate()
            .min_by(|(_, (left, _)), (_, (right, _))| {
                (left.mid_sec_per_mi() - own.mid_sec_per_mi())
                    .abs()
                    .total_cmp(&(right.mid_sec_per_mi() - own.mid_sec_per_mi()).abs())
            })
            .map(|(index, _)| index)
    });
    repetitions
        .into_iter()
        .enumerate()
        .map(|(index, (band, length))| {
            pace_row(
                Zone::SubT,
                format!("Sub-T {length}"),
                if replace == Some(index) {
                    own.unwrap_or(band)
                } else {
                    band
                },
            )
        })
        .collect()
}

fn pace_row(zone: Zone, label: String, band: PaceBand) -> PaceRowV1 {
    PaceRowV1 {
        zone: format!("{zone:?}"),
        label,
        fast_sec_per_mi: band.fast_sec_per_mi,
        slow_sec_per_mi: band.slow_sec_per_mi,
    }
}

fn zone_name_with_code(zone: Zone) -> String {
    let (name, code) = match zone {
        Zone::E => ("Easy", Some("E")),
        Zone::M => ("Marathon", Some("M")),
        Zone::SubT => ("Sub-threshold", None),
        Zone::T => ("Threshold", Some("T")),
        Zone::I => ("Interval", Some("I")),
        Zone::R => ("Repetition", Some("R")),
        Zone::Stride => ("Strides", None),
        Zone::Hill => ("Hills", None),
        Zone::Rest => ("Rest", None),
    };
    code.map_or_else(|| name.to_string(), |code| format!("{name} ({code})"))
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardEntryV1 {
    pub date: String,
    pub title: String,
    pub status: String,
    pub kind: String,
    pub zone: Option<String>,
    pub race: bool,
    pub planned_distance_m: Option<f64>,
    pub planned_time_sec: Option<f64>,
    pub elapsed_time_sec: Option<i32>,
    pub moving_time_sec: Option<i32>,
    pub pace_sec_per_km: Option<f64>,
    pub pace_sec_per_mi: Option<f64>,
    pub workout_id: Option<String>,
    pub event_id: Option<String>,
    pub activity_id: Option<String>,
    pub from_applied_plan: bool,
    pub steps: Vec<DashboardWorkoutStepV1>,
}

impl From<&DayEntry> for DashboardEntryV1 {
    fn from(entry: &DayEntry) -> Self {
        let recent = entry.activity.as_ref().map(RecentRun::from);
        let kind = entry
            .workout
            .as_ref()
            .map(|workout| {
                let zones = workout
                    .doc
                    .as_ref()
                    .map(|doc| {
                        doc.leaves()
                            .iter()
                            .map(workout_classifier::leaf_zone)
                            .collect::<Vec<_>>()
                    })
                    .unwrap_or_default();
                format!(
                    "{:?}",
                    workout_kind_classifier::classify(workout, &zones, entry.race,)
                )
                .to_uppercase()
            })
            .unwrap_or_else(|| if entry.race { "RACE" } else { "EASY" }.to_string());
        Self {
            date: entry.date.to_string(),
            title: entry.title.clone(),
            status: entry.state.to_string(),
            kind,
            zone: entry.zone.map(|zone| format!("{zone:?}")),
            race: entry.race,
            planned_distance_m: entry.planned_distance_m,
            planned_time_sec: entry.planned_time_sec,
            elapsed_time_sec: recent.as_ref().and_then(|run| run.elapsed_time_sec),
            moving_time_sec: recent.as_ref().and_then(|run| run.moving_time_sec),
            pace_sec_per_km: recent.as_ref().and_then(|run| run.moving_pace_sec_per_km),
            pace_sec_per_mi: recent.as_ref().and_then(|run| run.moving_pace_sec_per_mi),
            workout_id: entry.workout.as_ref().map(|workout| workout.id.to_string()),
            event_id: entry.event.as_ref().map(|event| event.id.to_string()),
            activity_id: entry.activity.as_ref().map(|activity| activity.id.clone()),
            from_applied_plan: entry.from_applied_plan,
            steps: entry
                .workout
                .as_ref()
                .and_then(|workout| workout.doc.as_ref())
                .map(|doc| doc.steps.iter().map(DashboardWorkoutStepV1::from).collect())
                .unwrap_or_default(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardWorkoutStepV1 {
    pub label: String,
    pub zone: String,
    pub duration_sec: Option<i32>,
    pub distance_m: Option<f64>,
    pub distance_unit: Option<String>,
    pub pace_sec_per_mi: Option<[f64; 2]>,
    pub intensity: String,
    pub reps: Option<i32>,
    pub steps: Option<Vec<DashboardWorkoutStepV1>>,
}

impl From<&StepNode> for DashboardWorkoutStepV1 {
    fn from(node: &StepNode) -> Self {
        match node {
            StepNode::Leaf(step) => Self {
                label: step.label.clone().unwrap_or_default(),
                zone: format!("{:?}", workout_classifier::leaf_zone(step)),
                duration_sec: step.duration_sec,
                distance_m: step.distance_m,
                distance_unit: step.distance_unit.map(|unit| unit.label().to_string()),
                pace_sec_per_mi: step
                    .pace
                    .map(|pace| [pace.fast_sec_per_mi, pace.slow_sec_per_mi]),
                intensity: step.intensity.wire().to_string(),
                reps: None,
                steps: None,
            },
            StepNode::Repeat(block) => Self {
                label: block
                    .work()
                    .and_then(|step| step.label.clone())
                    .unwrap_or_default(),
                zone: block
                    .work()
                    .map(workout_classifier::leaf_zone)
                    .map_or_else(|| "E".to_string(), |zone| format!("{zone:?}")),
                duration_sec: None,
                distance_m: None,
                distance_unit: None,
                pace_sec_per_mi: None,
                intensity: "repeat".to_string(),
                reps: Some(block.reps),
                steps: Some(
                    block
                        .steps
                        .iter()
                        .map(|step| DashboardWorkoutStepV1::from(&StepNode::Leaf(step.clone())))
                        .collect(),
                ),
            },
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RecentRunV1 {
    pub id: String,
    pub date: String,
    pub name: String,
    pub distance_m: Option<f64>,
    pub elapsed_time_sec: Option<i32>,
    pub moving_time_sec: Option<i32>,
    pub moving_pace_sec_per_km: Option<f64>,
    pub moving_pace_sec_per_mi: Option<f64>,
    pub average_heartrate: Option<f64>,
}

impl From<RecentRun> for RecentRunV1 {
    fn from(run: RecentRun) -> Self {
        Self {
            id: run.id,
            date: run.date.to_string(),
            name: run.name,
            distance_m: run.distance_m,
            elapsed_time_sec: run.elapsed_time_sec,
            moving_time_sec: run.moving_time_sec,
            moving_pace_sec_per_km: run.moving_pace_sec_per_km,
            moving_pace_sec_per_mi: run.moving_pace_sec_per_mi,
            average_heartrate: run.average_heartrate,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WeekVolumeV1 {
    pub start: String,
    pub distance_m: f64,
    pub moving_time_sec: i64,
    pub run_count: usize,
    pub easy_distance_m: Option<f64>,
    pub hard_distance_m: Option<f64>,
    pub unplanned_distance_m: Option<f64>,
}

impl WeekVolumeV1 {
    fn from_week(week: &WeekVolume, split: Option<WeekSplit>) -> Self {
        let easy_distance_m = split.map(|split| split.easy_m);
        let hard_distance_m = split.map(|split| split.hard_m);
        Self {
            start: week.week_start.to_string(),
            distance_m: week.distance_m,
            moving_time_sec: week.moving_time_sec,
            run_count: week.run_count,
            easy_distance_m,
            hard_distance_m,
            unplanned_distance_m: easy_distance_m
                .zip(hard_distance_m)
                .map(|(easy, hard)| (week.distance_m - easy - hard).max(0.0)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlannedWeekV1 {
    pub start: String,
    pub distance_m: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanContextV1 {
    pub plan_id: Option<String>,
    pub plan_name: Option<String>,
    pub this_week: Vec<DashboardEntryV1>,
    pub today: Vec<DashboardEntryV1>,
    pub upcoming: Vec<DashboardEntryV1>,
    pub planned_weeks: Vec<PlannedWeekV1>,
    pub pace_card: PaceCardV1,
    pub active_span: Option<ActiveSpanV1>,
    pub plan_week: Option<String>,
    pub season: Option<SeasonV1>,
    pub paces_estimated: bool,
    pub paces_projected: bool,
    pub paces_start_date: Option<String>,
    pub paces_before_start: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveSpanV1 {
    pub kind: String,
    pub first: String,
    pub last: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DashboardStateV1 {
    pub schema_version: u32,
    pub athlete_id: String,
    pub loading: bool,
    pub error: Option<String>,
    pub today: Option<String>,
    pub recent: Vec<RecentRunV1>,
    pub weeks: Vec<WeekVolumeV1>,
    pub readiness: Option<ReadinessViewV1>,
    pub fitness: Option<FitnessViewV1>,
    pub plan: Option<PlanContextV1>,
    pub plan_unavailable: bool,
    pub no_plan_applied: bool,
    pub ceiling_m: Option<f64>,
    pub loaded_at: Option<String>,
    pub local_record_missing: bool,
    pub effective_form: EffectiveFormV1,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub analysis: Option<DashboardAnalysisV1>,
}

impl DashboardStateV1 {
    pub fn failed(athlete_id: String, error: String) -> Self {
        Self {
            schema_version: DASHBOARD_STATE_SCHEMA,
            athlete_id,
            loading: false,
            error: Some(error),
            today: None,
            recent: Vec::new(),
            weeks: Vec::new(),
            readiness: None,
            fitness: None,
            plan: None,
            plan_unavailable: true,
            no_plan_applied: false,
            ceiling_m: None,
            loaded_at: None,
            local_record_missing: false,
            effective_form: EffectiveFormV1 {
                schema_version: EFFECTIVE_FORM_SCHEMA,
                display: FormDisplay::FollowIntervals,
                form_as_percent: false,
                owner_read_failed: false,
            },
            analysis: None,
        }
    }
}

impl From<&DashboardState> for DashboardStateV1 {
    fn from(state: &DashboardState) -> Self {
        let today_entries = state
            .today
            .zip(state.plan.as_ref())
            .map(|(today, plan)| {
                plan.upcoming
                    .iter()
                    .filter(|entry| entry.date == today)
                    .map(DashboardEntryV1::from)
                    .collect()
            })
            .unwrap_or_default();
        Self {
            schema_version: DASHBOARD_STATE_SCHEMA,
            athlete_id: state.athlete_id.clone(),
            loading: state.loading,
            error: state.error.clone(),
            today: state.today.map(|date| date.to_string()),
            recent: state
                .recent
                .iter()
                .filter(|run| {
                    run.r#type
                        .as_deref()
                        .is_some_and(|kind| RUN_TYPES.contains(&kind))
                })
                .take(RECENT_RUNS)
                .map(RecentRun::from)
                .map(RecentRunV1::from)
                .collect(),
            weeks: state
                .weeks
                .iter()
                .map(|week| {
                    WeekVolumeV1::from_week(
                        week,
                        state.plan.as_ref().and_then(|plan| {
                            (week.week_start >= plan.split_coverage_start).then(|| {
                                plan.week_splits
                                    .get(&week.week_start)
                                    .copied()
                                    .unwrap_or_default()
                            })
                        }),
                    )
                })
                .collect(),
            readiness: state.readiness.clone().map(ReadinessViewV1::from),
            fitness: state.fitness.as_ref().map(FitnessViewV1::from),
            plan: state.plan.as_ref().map(|plan| PlanContextV1 {
                plan_id: plan.plan_id.map(|id| id.to_string()),
                plan_name: plan.plan_name.clone(),
                this_week: plan.this_week.iter().map(DashboardEntryV1::from).collect(),
                today: today_entries,
                upcoming: plan.upcoming.iter().map(DashboardEntryV1::from).collect(),
                planned_weeks: plan
                    .planned_weeks
                    .iter()
                    .map(|(start, distance_m)| PlannedWeekV1 {
                        start: start.to_string(),
                        distance_m: *distance_m,
                    })
                    .collect(),
                pace_card: pace_card(&plan.paces),
                active_span: plan.active_span.as_ref().map(|span| ActiveSpanV1 {
                    kind: format!("{:?}", span.kind).to_uppercase(),
                    first: span.first.to_string(),
                    last: span.last.to_string(),
                    name: span.name.clone(),
                }),
                plan_week: plan.plan_week.clone(),
                season: plan.season.as_ref().map(SeasonV1::from),
                paces_estimated: plan.paces_estimated,
                paces_projected: plan.paces_projected,
                paces_start_date: plan.paces_start_date.map(|date| date.to_string()),
                paces_before_start: plan.paces_before_start,
            }),
            plan_unavailable: state.plan_unavailable,
            no_plan_applied: state.no_plan_applied,
            ceiling_m: state.ceiling_m,
            loaded_at: state.loaded_at.map(|time| time.to_rfc3339()),
            local_record_missing: state.local_record_missing,
            effective_form: state.effective_form.into(),
            analysis: None,
        }
    }
}

pub fn filtered_recent_runs(activities: &[RunActivity]) -> Vec<RunActivity> {
    let mut recent = activities
        .iter()
        .filter(|activity| {
            activity
                .r#type
                .as_deref()
                .is_some_and(|kind| RUN_TYPES.contains(&kind))
        })
        .cloned()
        .collect::<Vec<_>>();
    recent.sort_by_key(|run| std::cmp::Reverse(run.start_date_local));
    recent
}

pub fn record_for_plan(
    preferences: Option<&runningcoach_data::preference_records::AppPreferences>,
    plan_id: i64,
) -> Option<PlanRecord> {
    preferences
        .and_then(|preferences| preferences.plans.get(&plan_id.to_string()))
        .cloned()
}

pub fn entries_on(entries: &[DayEntry], date: NaiveDate) -> Vec<&DayEntry> {
    entries
        .iter()
        .filter(|entry| entry.date == date && entry.state.planned())
        .collect()
}
