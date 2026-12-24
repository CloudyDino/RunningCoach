//! GET-only analysis assembly and immutable fingerprint review.

use std::collections::{BTreeMap, BTreeSet, HashSet};

use chrono::{Duration, NaiveDate};
use runningcoach_data::preference_records::{AppPreferences, AthleteSettings, PlanRecord};
use runningcoach_domain::analysis_input::AnalysisInput;
use runningcoach_domain::anchor;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::calendar_span::{EventSpans, MAX_REPORT_AGE_DAYS};
use runningcoach_domain::calendar_workouts::{CalendarSchedule, CalendarWorkouts};
use runningcoach_domain::constants::RUN_TYPES;
use runningcoach_domain::fingerprint::sha256_hex;
use runningcoach_domain::injury_report::{CompletedWorkout, InjuryReport};
use runningcoach_domain::plan_intent::PlanIntent;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::rules_engine;
use runningcoach_domain::suggestion::Suggestion;
use runningcoach_domain::training_method::method_for;
use runningcoach_domain::workout_classifier;
use runningcoach_domain::workout_model::DistanceUnit;
use serde::Serialize;

use crate::analysed_folder::{
    for_accept, method_name, AnalyseScope, AnalysedFolder, AnalysedFolderSummary, AnalysedWorkout,
    AnalysisReview,
};
use crate::analysis_session::AnalysisSession;
use crate::dto_mapping;
use crate::history_analysis;
use crate::moved_events;
use crate::plan_record_analysis;
use crate::preference_read_resources::{
    analysis_availability_reservation, preference_read_resources, ANALYSIS_EVENTS_AHEAD_DAYS,
    ANALYSIS_EVENTS_BACK_DAYS,
};
use crate::shared_plan_read::{self, SharedPlanRead, SharedPlanReadScope};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum ReadError {
    Read { message: String },
    Preferences { message: String, missing: bool },
    Mapping { message: String },
    StaleSelection,
    StaleFingerprint,
    ForeignScope { message: String },
    MissingFolder { folder_id: i64 },
    MalformedPlan { message: String },
}

impl ReadError {
    fn read(error: impl std::fmt::Display) -> Self {
        Self::Read {
            message: error.to_string(),
        }
    }

    fn mapping(error: impl std::fmt::Display) -> Self {
        Self::Mapping {
            message: error.to_string(),
        }
    }
}

impl std::fmt::Display for ReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Read { message }
            | Self::Preferences { message, .. }
            | Self::Mapping { message }
            | Self::ForeignScope { message }
            | Self::MalformedPlan { message } => f.write_str(message),
            Self::StaleSelection => f.write_str("The selected athlete changed while loading."),
            Self::StaleFingerprint => f.write_str("The analysed inputs changed before recheck."),
            Self::MissingFolder { folder_id } => {
                write!(f, "Folder {folder_id} is not in the owner's library.")
            }
        }
    }
}

impl std::error::Error for ReadError {}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysisSuggestion {
    pub rule_id: String,
    pub reason: String,
    pub citation: String,
    pub target_workout_id: Option<i64>,
    pub target_date: Option<NaiveDate>,
    pub group_id: Option<String>,
    pub writable: bool,
    pub current_value: Option<String>,
    pub proposed_value: Option<String>,
    pub fingerprint: String,
    pub notes: Vec<String>,
    pub advisory_reason: Option<String>,
    pub problem: Option<String>,
    pub calendar_workout: bool,
    pub title: Option<String>,
    pub subject_workout_id: Option<i64>,
    pub subject_date: Option<NaiveDate>,
    pub finding_text: Option<String>,
    #[serde(skip)]
    pub value: Suggestion,
}

impl From<Suggestion> for AnalysisSuggestion {
    fn from(value: Suggestion) -> Self {
        Self {
            rule_id: value.rule_id.clone(),
            reason: value.reason.clone(),
            citation: value.citation.clone(),
            target_workout_id: value.target_workout_id,
            target_date: value.target_date,
            group_id: value.group_id.clone(),
            writable: value.writable,
            current_value: value.current_value.clone(),
            proposed_value: value.proposed_value.clone(),
            fingerprint: value.fingerprint.clone(),
            notes: value.notes.clone(),
            advisory_reason: value.advisory_reason.clone(),
            problem: value.problem.clone(),
            calendar_workout: value.calendar_workout,
            title: value.title.clone(),
            subject_workout_id: value.subject_workout_id,
            subject_date: value.subject_date,
            finding_text: value.finding_text.clone(),
            value,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveInjury {
    pub start_date: NaiveDate,
    pub note: String,
    pub from_calendar: bool,
    pub calendar_event_id: Option<i64>,
}

impl From<&InjuryReport> for ActiveInjury {
    fn from(report: &InjuryReport) -> Self {
        Self {
            start_date: report.start_date,
            note: report.note.clone(),
            from_calendar: report.from_calendar,
            calendar_event_id: report.calendar_event_id,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarCheck {
    pub upcoming: i32,
    pub unreadable_event_ids: Vec<i64>,
    pub with_plan: bool,
    pub analysed_settings: AthleteSettings,
    pub applied_folder_id: Option<i64>,
    pub analysed_today: NaiveDate,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysisContext {
    pub selection: crate::analysis_session::CapturedAnalysisSelection,
    pub folders: Vec<AnalysedFolderSummary>,
    pub folder_id: Option<i64>,
    pub applied_folder_id: Option<i64>,
    pub method: Option<String>,
    pub method_known: bool,
    pub ownership_known: bool,
    pub fully_labelled: bool,
    pub today: NaiveDate,
    pub suggestions: Vec<AnalysisSuggestion>,
    pub calendar_suggestions: Vec<AnalysisSuggestion>,
    pub active_injury: Option<ActiveInjury>,
    pub record: Option<PlanRecord>,
    pub local_history_available: bool,
    pub realignable: bool,
    pub calendar: Option<CalendarCheck>,
    pub review: Option<AnalysisReview>,
    #[serde(skip)]
    pub realignable_input: Option<AnalysisInput>,
}

struct LoadedAnalysis {
    context: AnalysisContext,
    analysed_folder: Option<AnalysedFolder>,
    input: AnalysisInput,
    events: Vec<CalendarEvent>,
    schedule: Option<CalendarSchedule>,
    calendar_limits: BTreeMap<NaiveDate, f64>,
    planned_event_ids: BTreeSet<i64>,
    calendar_vdot: Option<f64>,
}

pub async fn analyse_read(
    ctx: &AnalysisSession,
    scope: AnalyseScope,
) -> Result<AnalysisContext, ReadError> {
    Ok(load(ctx, scope).await?.context)
}

pub async fn calendar_suggestions<F>(
    ctx: &AnalysisSession,
    edits: &[F],
) -> Result<Vec<Vec<Suggestion>>, ReadError>
where
    F: Fn(&[CalendarEvent]) -> Vec<CalendarEvent>,
{
    let loaded = load(ctx, AnalyseScope::applied()).await?;
    let Some(schedule) = loaded.schedule.as_ref() else {
        return Ok(std::iter::once(Vec::new())
            .chain(edits.iter().map(|_| Vec::new()))
            .collect());
    };
    // The baseline is unrejected, exactly as 05's counterfactual check requires.
    let mut input = loaded.input.clone();
    input.rejected_fingerprints.clear();
    let unrejected = |events: &[CalendarEvent]| {
        let bands = loaded
            .calendar_vdot
            .and_then(|vdot| schedule.plan.method.bands(vdot).ok());
        CalendarWorkouts::schedule(
            events,
            input.today,
            input.today + Duration::days(ANALYSIS_EVENTS_AHEAD_DAYS),
            &loaded.planned_event_ids,
            &schedule.plan.method,
            bands.as_ref(),
            input
                .plan
                .as_ref()
                .map_or(DistanceUnit::MI, |plan| plan.distance_unit),
        )
        .map(|schedule| {
            rules_engine::analyse_calendar(
                &schedule.analysis_input(&input, input.volume_ceiling, &loaded.calendar_limits),
                loaded.context.applied_folder_id.is_some(),
            )
        })
        .unwrap_or_default()
    };
    let mut result = vec![unrejected(&loaded.events)];
    result.extend(edits.iter().map(|edit| unrejected(&edit(&loaded.events))));
    Ok(result)
}

pub async fn recheck_fingerprint(
    ctx: &AnalysisSession,
    reviewed: &AnalysisReview,
) -> Result<AnalysedFolder, ReadError> {
    if &reviewed.selection != ctx.captured() || reviewed.folder_id <= 0 {
        return Err(ReadError::StaleSelection);
    }
    let loaded = load(ctx, reviewed.scope.clone()).await?;
    let folder = loaded.analysed_folder.ok_or(ReadError::StaleFingerprint)?;
    if folder.folder.id != reviewed.folder_id || folder.fingerprint != reviewed.fingerprint {
        return Err(ReadError::StaleFingerprint);
    }
    Ok(folder)
}

impl AnalysisSession {
    pub async fn analyse_read(&self, scope: AnalyseScope) -> Result<AnalysisContext, ReadError> {
        analyse_read(self, scope).await
    }

    pub async fn recheck_fingerprint(
        &self,
        reviewed: &AnalysisReview,
    ) -> Result<AnalysedFolder, ReadError> {
        recheck_fingerprint(self, reviewed).await
    }

    pub async fn calendar_suggestions<F>(
        &self,
        edits: &[F],
    ) -> Result<Vec<Vec<Suggestion>>, ReadError>
    where
        F: Fn(&[CalendarEvent]) -> Vec<CalendarEvent>,
    {
        calendar_suggestions(self, edits).await
    }
}

async fn load(ctx: &AnalysisSession, scope: AnalyseScope) -> Result<LoadedAnalysis, ReadError> {
    require_current(ctx)?;
    let source = ctx.source();
    let selection = ctx.captured().clone();
    let plan_dto = source
        .training_plan(&selection.athlete_id)
        .await
        .map_err(ReadError::read)?;
    let today = source.analysis_today(&plan_dto).map_err(ReadError::read)?;
    let mut folders = source.owner_folders().await.map_err(ReadError::read)?;
    folders.sort_by_key(|folder| folder.id);
    let applied_folder_id = plan_dto
        .training_plan_id
        .or_else(|| plan_dto.training_plan.as_ref().map(|folder| folder.id))
        .filter(|id| *id > 0);
    let target_folder_id = match &scope {
        AnalyseScope::Applied { .. } => applied_folder_id,
        AnalyseScope::Folder { folder_id, .. } => Some(*folder_id),
    };
    let target_matches = target_folder_id
        .map(|id| {
            folders
                .iter()
                .filter(|folder| folder.id == id)
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    if target_matches.len() > 1 {
        return Err(ReadError::Read {
            message: format!(
                "The owner library contains more than one folder with id {}.",
                target_folder_id.unwrap()
            ),
        });
    }
    let target = target_matches.first().copied();
    if matches!(&scope, AnalyseScope::Folder { .. }) && target.is_none() {
        return Err(ReadError::MissingFolder {
            folder_id: target_folder_id.expect("folder scope has an id"),
        });
    }
    if target
        .is_some_and(|folder| folder.athlete_id.as_deref() != Some(selection.owner_id.as_str()))
    {
        return Err(if matches!(&scope, AnalyseScope::Folder { .. }) {
            ReadError::ForeignScope {
                message: "The requested folder is not owned by the connected account.".into(),
            }
        } else {
            // An applied but foreign folder is absent for analysis, never inherited as plan metadata.
            ReadError::ForeignScope {
                message: "The applied folder is not owned by the connected account.".into(),
            }
        });
    }

    let mut resources = preference_read_resources(
        &selection.athlete_id,
        Some(&selection.owner_id),
        target_folder_id,
    )
    .iter()
    .cloned()
    .collect::<Vec<_>>();
    resources.push(analysis_availability_reservation(
        &selection.athlete_id,
        Some(today),
    ));
    let preferences = source
        .preferences(&runningcoach_data::reservation::ResourceSet::new(resources))
        .await
        .map_err(|error| ReadError::Preferences {
            message: error.message,
            missing: error.missing,
        })?;
    let settings = preferences.settings(&selection.athlete_id);
    let (record, shared_found) = read_record(
        &selection.owner_id,
        &selection.athlete_id,
        target,
        target_folder_id,
        applied_folder_id,
        &preferences,
    )?;
    let local_history_available = shared_found
        .as_ref()
        .is_some_and(|found| found.local_history_available);
    let recorded_method_id = record.as_ref().and_then(plan_record_analysis::method_id);
    let method_id = recorded_method_id.or_else(|| scope.method_hint());
    let method = method_id
        .map(method_for)
        .unwrap_or_else(|| plan_record_analysis::training_method(record.as_ref()));

    let mut workouts = if let Some(folder) = target {
        source
            .folder_workouts(folder.id)
            .await
            .map_err(ReadError::read)?
    } else {
        Vec::new()
    };
    workouts.sort_by_key(|workout| (workout.day, workout.id));
    let hard_ids = settings
        .hard_effort_activity_ids
        .iter()
        .cloned()
        .collect::<BTreeSet<_>>();
    let from = monday_on_or_before(today)
        - Duration::weeks(runningcoach_domain::constants::LOOKBACK_WEEKS as i64);
    let listed = source
        .activities(from, today, BTreeSet::new(), &selection.athlete_id)
        .await
        .map_err(ReadError::read)?;
    let detail_ids = listed
        .iter()
        .filter(|run| run.race || hard_ids.contains(&run.id))
        .map(|run| run.id.clone())
        .collect::<BTreeSet<_>>();
    let mut activities = if detail_ids.is_empty() {
        listed.clone()
    } else {
        source
            .activities(from, today, detail_ids, &selection.athlete_id)
            .await
            .map_err(ReadError::read)?
    };
    activities.sort_by_key(|activity| (activity.start_date_local, activity.id.clone()));
    let mut older = source
        .activities_before(from, today, &selection.athlete_id)
        .await
        .map_err(ReadError::read)?;
    older.sort_by_key(|activity| (activity.start_date_local, activity.id.clone()));
    let mut wellness = source
        .wellness(
            today - Duration::weeks(runningcoach_domain::constants::LOOKBACK_WEEKS as i64),
            today,
            &selection.athlete_id,
        )
        .await
        .map_err(ReadError::read)?;
    wellness.sort_by_key(|record| record.date);
    let events_from = today - Duration::days(ANALYSIS_EVENTS_BACK_DAYS);
    let events_to = today + Duration::days(ANALYSIS_EVENTS_AHEAD_DAYS);
    let ordinary = source
        .events_with_lookback(events_from, events_to, &selection.athlete_id)
        .await
        .map_err(ReadError::read)?;
    let reports = source
        .injury_events(
            today - Duration::days(MAX_REPORT_AGE_DAYS),
            today,
            &selection.athlete_id,
        )
        .await
        .map_err(ReadError::read)?;
    let mut all_events = BTreeMap::new();
    for event in ordinary.into_iter().chain(reports) {
        all_events.entry(event.id).or_insert(event);
    }
    let all_events = all_events.into_values().collect::<Vec<_>>();
    let events = calendar_event_ranges::overlapping(&all_events, events_from, events_to)
        .into_iter()
        .cloned()
        .collect::<Vec<_>>();
    let athlete = source
        .athlete(&selection.athlete_id)
        .await
        .map_err(ReadError::read)?;

    let unit = method.volume_unit();
    let runs = activities
        .iter()
        .filter(|activity| {
            activity
                .r#type
                .as_deref()
                .is_some_and(|kind| RUN_TYPES.contains(&kind))
        })
        .cloned()
        .collect::<Vec<_>>();
    let local_anchor =
        history_analysis::current_anchor(&runs, &settings, today).map_err(ReadError::mapping)?;
    let plan_anchor = record
        .as_ref()
        .and_then(|record| record.fitness_anchor.as_ref())
        .and_then(history_analysis::to_candidate_or_null);
    let plan_anchor_projected = record
        .as_ref()
        .and_then(|record| record.fitness_anchor.as_ref())
        .is_some_and(|anchor| anchor.projected);
    let newer_effort = if let (Some(plan_anchor), true) = (&plan_anchor, plan_anchor_projected) {
        history_analysis::anchor_candidates(&runs, &settings, today)
            .map_err(ReadError::mapping)?
            .into_iter()
            .filter(|candidate| candidate.date > plan_anchor.date)
            .collect::<Vec<_>>()
            .into_iter()
            .max_by_key(|candidate| candidate.date)
    } else {
        None
    };
    let plan = target
        .map(|folder| {
            plan_record_analysis::classify_plan(folder, &workouts, record.as_ref(), &method)
                .map_err(ReadError::mapping)
        })
        .transpose()?;
    let fully_labelled = workout_classifier::is_fully_labelled(&workouts);
    let current_vdot = local_anchor.as_ref().map(anchor::anchor_vdot);
    let threshold_floor =
        dto_mapping::athlete_run_sport_settings(&athlete).and_then(dto_mapping::threshold_hr_floor);
    let threshold_anchor = local_anchor.clone().or_else(|| {
        record
            .as_ref()
            .filter(|record| record.paces_estimated)
            .and_then(|_| {
                anchor::easy_run_estimate(
                    &runs,
                    &hard_ids.iter().cloned().collect::<HashSet<_>>(),
                    today,
                    threshold_floor,
                )
            })
    });
    let realign_anchor = if plan_anchor_projected {
        newer_effort.or_else(|| plan_anchor.clone())
    } else {
        threshold_anchor.clone()
    };
    let realign_anchor_projected =
        plan_anchor_projected && realign_anchor.as_ref() == plan_anchor.as_ref();
    let applied = target_folder_id.is_some_and(|id| applied_folder_id == Some(id));
    let ceiling = plan_record_analysis::plan_ceiling(
        &settings,
        unit,
        plan.as_ref(),
        applied,
        record.as_ref(),
        false,
    );
    let write_record = local_history_available.then_some(record.as_ref()).flatten();
    let moved = moved_events::of(
        write_record,
        target_folder_id,
        &selection.owner_id,
        &selection.athlete_id,
        &events,
    );
    let event_workout_ids = workout_ids_by_event(target_folder_id, &events, &moved);
    let completed = activities
        .iter()
        .filter_map(|activity| {
            activity
                .paired_event_id
                .and_then(|event| event_workout_ids.get(&event))
                .map(|workout_id| CompletedWorkout {
                    workout_id: *workout_id,
                    date: activity.start_date_local.date(),
                })
        })
        .collect();
    let injury_reports = history_analysis::shared_injury_reports(&all_events, today);
    let mut basis_activities = listed.clone();
    basis_activities.extend(older);
    let athlete_basis = history_analysis::history_basis(
        &basis_activities,
        today,
        unit,
        &all_events,
        &injury_reports,
    );
    let generated = record.as_ref().filter(|record| !record.external());
    let plan_basis = generated
        .and_then(|record| record.basis.as_ref())
        .map(dto_mapping::progression_basis);
    let plan_intent = generated
        .map(dto_mapping::plan_intent)
        .transpose()
        .map_err(ReadError::mapping)?
        .unwrap_or(PlanIntent::NONE);
    let revisable = plan_record_analysis::revisable(
        local_history_available.then_some(generated).flatten(),
        applied,
        &selection.athlete_id,
        &selection.owner_id,
    );
    let realign_input = plan_record_analysis::realign_input_for(
        local_history_available.then_some(generated).flatten(),
        applied,
        &selection.athlete_id,
        &selection.owner_id,
    )
    .map_err(ReadError::mapping)?;
    let race_date = record
        .as_ref()
        .and_then(PlanRecord::goal_race_date)
        .or_else(|| {
            plan.as_ref().and_then(|plan| {
                plan.workouts
                    .iter()
                    .filter(|workout| {
                        workout.kind == runningcoach_domain::hard_days::WorkoutKind::Race
                    })
                    .map(|workout| workout.date)
                    .min()
            })
        });
    let calendar_spans = EventSpans::spans(
        &calendar_event_ranges::overlapping(&all_events, from, events_to)
            .into_iter()
            .cloned()
            .collect::<Vec<_>>(),
    );
    let report_spans = EventSpans::spans(
        &all_events
            .iter()
            .filter(|event| {
                runningcoach_domain::calendar_span::InjuryReportMarker::parse(
                    event.external_id.as_deref().unwrap_or_default(),
                )
                .is_some()
            })
            .cloned()
            .collect::<Vec<_>>(),
    );
    let mut spans = calendar_spans;
    spans.extend(report_spans);
    spans.sort_by_key(|span| (span.first, span.event_id));
    spans.dedup_by_key(|span| span.event_id);
    let input = AnalysisInput {
        today,
        plan: plan.clone(),
        method_known: recorded_method_id.is_some(),
        runs_per_week: plan_record_analysis::runs_per_week(record.as_ref(), plan.as_ref()),
        volume_ceiling: ceiling,
        activities,
        activities_from: from,
        wellness,
        injury_reports,
        anchor_vdot: current_vdot,
        threshold_pace_setting: dto_mapping::athlete_threshold_pace_sec_per_mi(&athlete),
        race_date,
        completed_workouts: completed,
        rejected_fingerprints: settings.rejected_fingerprints.iter().cloned().collect(),
        fully_labelled,
        calendar_spans: spans,
        athlete_basis,
        plan_basis,
        goal_time_sec: record.as_ref().and_then(|record| record.goal_time_sec),
        goal_before_layoff: record
            .as_ref()
            .and_then(|record| record.goal_before_layoff.as_ref())
            .map(dto_mapping::goal_before_layoff)
            .transpose()
            .map_err(ReadError::mapping)?,
        anchor: threshold_anchor,
        anchor_projected: false,
        anchor_name: local_anchor.as_ref().and_then(|candidate| {
            candidate
                .activity_id
                .as_deref()
                .and_then(|id| runs.iter().find(|run| run.id == id))
                .and_then(|run| run.name.clone())
        }),
        realign_anchor,
        realign_anchor_projected,
        threshold_settings_id: dto_mapping::athlete_run_sport_settings(&athlete).and_then(|s| s.id),
        threshold_anchor_folder_id: None,
        plan_intent,
        revisable,
        realign_input: realign_input.clone(),
        accepted_deviations: write_record
            .map(dto_mapping::accepted_deviations)
            .unwrap_or_default(),
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    };
    let planned: BTreeSet<i64> = moved.keys().copied().collect();
    let judges_calendar = target.is_none() || applied;
    let calendar_vdot = if applied {
        plan_anchor
            .as_ref()
            .map(anchor::anchor_vdot)
            .or(current_vdot)
    } else {
        current_vdot
    };
    let bands = calendar_vdot.and_then(|vdot| method.bands(vdot).ok());
    let schedule = judges_calendar
        .then(|| {
            CalendarWorkouts::schedule(
                &events,
                today,
                events_to,
                &planned,
                &method,
                bands.as_ref(),
                record
                    .as_ref()
                    .map(|record| plan_record_analysis::plan_unit(Some(record)))
                    .unwrap_or_else(|| source.distance_unit().unwrap_or(DistanceUnit::MI)),
            )
        })
        .flatten();
    let with_plan = applied_folder_id.is_some();
    let calendar_limits = if applied && input.plan.is_some() {
        rules_engine::plan_week_limits(&input)
    } else {
        BTreeMap::new()
    };
    let calendar_ceiling = if applied {
        ceiling
    } else {
        plan_record_analysis::settings_ceiling(&settings, unit)
    };
    let calendar_findings = schedule
        .as_ref()
        .map(|schedule| {
            rules_engine::analyse_calendar(
                &schedule.analysis_input(&input, calendar_ceiling, &calendar_limits),
                with_plan,
            )
        })
        .unwrap_or_default();
    let mut plan_findings = rules_engine::analyse(&input);
    if !local_history_available {
        for suggestion in &mut plan_findings {
            suggestion.writable = false;
        }
    }
    let mut suggestions = plan_findings;
    suggestions.extend(calendar_findings.clone());
    suggestions.sort_by(rules_engine::display_order);
    let active_injury = rules_engine::active_injury(&input);
    let analysed_folder = target.map(|folder| {
        let fingerprint = fingerprint(
            &selection,
            folder,
            &workouts,
            record.as_ref(),
            &for_accept(settings.clone()),
            &input,
            &all_events,
            &athlete,
        );
        AnalysedFolder {
            selection: selection.clone(),
            folder: AnalysedFolderSummary::from(folder),
            workouts: workouts.iter().map(AnalysedWorkout::from).collect(),
            record: record.clone(),
            settings: for_accept(settings.clone()),
            today,
            fingerprint,
            raw_folder: folder.clone(),
        }
    });
    let review = if recorded_method_id.is_some() && local_history_available {
        analysed_folder.as_ref().map(|folder| AnalysisReview {
            selection: selection.clone(),
            scope: scope.clone(),
            folder_id: folder.folder.id,
            fingerprint: folder.fingerprint.clone(),
        })
    } else {
        None
    };
    let context = AnalysisContext {
        selection,
        folders: folders.iter().map(AnalysedFolderSummary::from).collect(),
        folder_id: target.map(|folder| folder.id),
        applied_folder_id,
        method: method_id.map(|id| method_name(id).to_string()),
        method_known: recorded_method_id.is_some(),
        ownership_known: target.is_some(),
        fully_labelled,
        today,
        suggestions: suggestions
            .into_iter()
            .map(AnalysisSuggestion::from)
            .collect(),
        calendar_suggestions: calendar_findings
            .into_iter()
            .map(AnalysisSuggestion::from)
            .collect(),
        active_injury: active_injury.as_ref().map(ActiveInjury::from),
        record: record.clone(),
        local_history_available,
        realignable: local_history_available && realign_input.is_some(),
        calendar: schedule.as_ref().map(|schedule| CalendarCheck {
            upcoming: schedule.upcoming,
            unreadable_event_ids: schedule.unreadable.iter().map(|event| event.id).collect(),
            with_plan,
            analysed_settings: for_accept(settings.clone()),
            applied_folder_id,
            analysed_today: today,
        }),
        review,
        realignable_input: if realign_input.is_some() {
            Some(input.clone())
        } else {
            None
        },
    };
    let _ = shared_found;
    require_current(ctx)?;
    Ok(LoadedAnalysis {
        context,
        analysed_folder,
        input,
        events,
        schedule,
        calendar_limits,
        planned_event_ids: planned,
        calendar_vdot,
    })
}

fn read_record(
    owner_id: &str,
    athlete_id: &str,
    target: Option<&runningcoach_domain::folder_snapshot::FolderSnapshot>,
    target_folder_id: Option<i64>,
    applied_folder_id: Option<i64>,
    preferences: &AppPreferences,
) -> Result<
    (
        Option<PlanRecord>,
        Option<crate::shared_plan_read::SharedPlanFound>,
    ),
    ReadError,
> {
    let Some(folder) = target else {
        return Ok((None, None));
    };
    let local = target_folder_id.and_then(|id| preferences.plans.get(&id.to_string()).cloned());
    match shared_plan_read::read(SharedPlanReadScope {
        owner_id: owner_id.to_string(),
        athlete_id: athlete_id.to_string(),
        folder: folder.clone(),
        applied_folder_id,
        local_record: local,
    }) {
        SharedPlanRead::Found(found) => Ok((Some(found.record.clone()), Some(found))),
        SharedPlanRead::ProvenAbsent => Ok((None, None)),
        SharedPlanRead::Foreign => Err(ReadError::ForeignScope {
            message: "The plan record or shared details do not belong to this owner and athlete."
                .to_string(),
        }),
        SharedPlanRead::Malformed(message) => Err(ReadError::MalformedPlan { message }),
        SharedPlanRead::Unreadable(message) => Err(ReadError::read(message)),
    }
}

fn require_current(ctx: &AnalysisSession) -> Result<(), ReadError> {
    ctx.is_current()
        .then_some(())
        .ok_or(ReadError::StaleSelection)
}

fn workout_ids_by_event(
    folder_id: Option<i64>,
    events: &[CalendarEvent],
    moved: &indexmap::IndexMap<i64, i64>,
) -> BTreeMap<i64, i64> {
    let mut result = moved
        .iter()
        .map(|(event, workout)| (*event, *workout))
        .collect::<BTreeMap<_, _>>();
    result.extend(
        events
            .iter()
            .filter(|event| folder_id.is_some() && event.plan_folder_id == folder_id)
            .filter_map(|event| event.plan_workout_id.map(|workout| (event.id, workout))),
    );
    result
}

#[allow(clippy::too_many_arguments)]
fn fingerprint(
    selection: &crate::analysis_session::CapturedAnalysisSelection,
    folder: &runningcoach_domain::folder_snapshot::FolderSnapshot,
    workouts: &[PlanWorkout],
    record: Option<&PlanRecord>,
    settings: &AthleteSettings,
    input: &AnalysisInput,
    events: &[CalendarEvent],
    athlete: &runningcoach_data::dtos::AthleteDto,
) -> String {
    let wellness = input
        .wellness
        .iter()
        .map(|record| {
            let values = record.values.iter().collect::<BTreeMap<_, _>>();
            format!("{:?}:{values:?}", record.date)
        })
        .collect::<Vec<_>>();
    let material = format!(
        concat!(
            "{selection:?}\n{folder:?}\n{workouts:?}\n{record:?}\n{settings:?}\n",
            "{today:?}\n{activities:?}\n{activities_from:?}\n{wellness:?}\n",
            "{injury_reports:?}\n{anchor_vdot:?}\n{threshold_pace:?}\n{race_date:?}\n",
            "{completed:?}\n{calendar_spans:?}\n{athlete_basis:?}\n{plan_basis:?}\n",
            "{goal_time:?}\n{goal_before:?}\n{anchor:?}\n{realign_anchor:?}\n",
            "{realign_projected:?}\n{threshold_id:?}\n{plan_intent:?}\n",
            "{revisable:?}\n{realign_input:?}\n{accepted:?}\n{events:?}\n{athlete:?}"
        ),
        selection = selection,
        folder = folder,
        workouts = workouts,
        record = record,
        settings = settings,
        today = input.today,
        activities = input.activities,
        activities_from = input.activities_from,
        wellness = wellness,
        injury_reports = input.injury_reports,
        anchor_vdot = input.anchor_vdot,
        threshold_pace = input.threshold_pace_setting,
        race_date = input.race_date,
        completed = input.completed_workouts,
        calendar_spans = input.calendar_spans,
        athlete_basis = input.athlete_basis,
        plan_basis = input.plan_basis,
        goal_time = input.goal_time_sec,
        goal_before = input.goal_before_layoff,
        anchor = input.anchor,
        realign_anchor = input.realign_anchor,
        realign_projected = input.realign_anchor_projected,
        threshold_id = input.threshold_settings_id,
        plan_intent = input.plan_intent,
        revisable = input.revisable,
        realign_input = input.realign_input,
        accepted = input.accepted_deviations,
        events = events,
        athlete = athlete,
    );
    sha256_hex(&material)
}
