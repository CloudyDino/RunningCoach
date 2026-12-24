use std::collections::BTreeSet;
use std::sync::Arc;

use chrono::Duration;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_domain::analytics;
use runningcoach_domain::calendar_span::EventSpans;
use runningcoach_domain::constants::RUN_TYPES;
use runningcoach_domain::race_readiness::{self, ReadinessSignals};
use runningcoach_domain::upcoming_race;
use runningcoach_domain::workout_model::VolumeUnit;

use crate::app_session::AppSession;
use crate::dto_mapping;
use crate::generator::defaults::events_from;
use crate::generator::holder::{GeneratorReadPort, GeneratorSelection};
use crate::generator::state::{AppliedPlanRead, GeneratorLoadError, LoadedInputs};
use crate::history_analysis;
use crate::preference_read_resources::preference_read_resources;
use crate::shared_plan_read::{self, SharedPlanRead, SharedPlanReadScope};

pub trait EffectiveFormRead: MaybeSend + MaybeSync {
    fn as_percent(&self) -> bool;
}

pub struct FakeEffectiveFormRead {
    pub as_percent: bool,
}

impl EffectiveFormRead for FakeEffectiveFormRead {
    fn as_percent(&self) -> bool {
        self.as_percent
    }
}

pub struct AppSessionGeneratorReads {
    session: Arc<AppSession>,
    effective_form: Arc<dyn EffectiveFormRead>,
}

impl AppSessionGeneratorReads {
    pub fn new(session: Arc<AppSession>, effective_form: Arc<dyn EffectiveFormRead>) -> Self {
        Self {
            session,
            effective_form,
        }
    }

    pub fn with_faked_form(session: Arc<AppSession>, as_percent: bool) -> Self {
        Self::new(session, Arc::new(FakeEffectiveFormRead { as_percent }))
    }
}

impl GeneratorReadPort for AppSessionGeneratorReads {
    fn load<'a>(
        &'a self,
        selection: &'a GeneratorSelection,
    ) -> BoxFuture<'a, Result<LoadedInputs, GeneratorLoadError>> {
        Box::pin(async move {
            if selection.athlete_id != self.session.reads.selected_athlete_id()
                || selection.epoch != self.session.reads.selection_epoch()
            {
                return Err(GeneratorLoadError::StaleSelection);
            }
            let plan = self
                .session
                .reads
                .training_plan(&selection.athlete_id)
                .await
                .map_err(|_| read_error("Couldn't read the athlete's training settings."))?;
            let profile = self.session.reads.athlete(&selection.athlete_id).await;
            let today = self.session.today(&plan);
            let applied_folder_id = plan.training_plan_id.or_else(|| {
                plan.training_plan
                    .as_ref()
                    .map(|folder| folder.id)
                    .filter(|id| *id > 0)
            });
            let resources = preference_read_resources(
                &selection.athlete_id,
                Some(self.session.owner_id()),
                applied_folder_id,
            );
            let preferences = self
                .session
                .preferences()
                .read(&resources)
                .await
                .map_err(|_| read_error("Couldn't read the athlete's plan settings."))?;
            let settings = preferences.settings(&selection.athlete_id);
            let owner_folders = self.session.reads.owner_folders().await.unwrap_or_default();
            let taken_names = owner_folders
                .iter()
                .map(|folder| folder.name.clone())
                .collect();
            let oldest = today - Duration::weeks(52);
            let hard_ids: BTreeSet<String> =
                settings.hard_effort_activity_ids.iter().cloned().collect();
            let history_runs = self
                .session
                .reads
                .activities(oldest, today, &hard_ids, &selection.athlete_id)
                .await
                .map_err(|_| read_error("Couldn't read recent activities."))?;
            let run_history: Vec<_> = history_runs
                .into_iter()
                .filter(|run| {
                    run.r#type
                        .as_deref()
                        .is_some_and(|kind| RUN_TYPES.contains(&kind))
                })
                .collect();
            let event_to = today + Duration::weeks(52);
            let events = self
                .session
                .reads
                .events(events_from(today), event_to, &selection.athlete_id)
                .await;
            let calendar_readable = events.is_ok();
            let calendar_events = events.unwrap_or_default();
            let spans = EventSpans::spans(&calendar_events);
            let reports = history_analysis::shared_injury_reports(&calendar_events, today);
            let distance_basis = analytics::volume_basis(
                &run_history,
                today,
                VolumeUnit::DistanceM,
                &reports,
                &spans,
            );
            let time_basis =
                analytics::volume_basis(&run_history, today, VolumeUnit::TimeSec, &reports, &spans);
            let pattern = analytics::recent_run_pattern(&run_history, today, &spans);
            let readiness = ReadinessSignals {
                weekly_distance_m: distance_basis.current_volume,
                longest_run_m: analytics::longest_run(
                    &run_history,
                    today,
                    analytics::READINESS_LONGEST_RUN_WEEKS,
                    VolumeUnit::DistanceM,
                ),
                runs_per_week: pattern.as_ref().map(|pattern| pattern.runs_per_week),
                weekly_time_sec: time_basis.current_volume,
                weeks_with_runs: analytics::weeks_with_runs(
                    &run_history,
                    today,
                    race_readiness::HISTORY_WEEKS as i64,
                ),
            };
            let wellness = self
                .session
                .reads
                .wellness(today - Duration::weeks(8), event_to, &selection.athlete_id)
                .await;
            let wellness_available = wellness.is_ok();
            let wellness_records = wellness.unwrap_or_default();
            let weekdays = profile
                .as_ref()
                .ok()
                .map(|profile| dto_mapping::weekday_availability(profile, &|_| {}));
            let athlete_first_name = profile
                .ok()
                .and_then(|profile| profile.name)
                .and_then(|name| name.split_whitespace().next().map(str::to_string))
                .filter(|_| selection.athlete_id != self.session.owner_id());
            let upcoming_race = upcoming_race::find(&calendar_events, today).cloned();
            let applied = applied_folder_id
                .and_then(|folder_id| {
                    owner_folders
                        .iter()
                        .find(|folder| folder.id == folder_id)
                        .cloned()
                })
                .and_then(|folder| {
                    let local_record = preferences.plans.get(&folder.id.to_string()).cloned();
                    match shared_plan_read::read(SharedPlanReadScope {
                        owner_id: self.session.owner_id().to_string(),
                        athlete_id: selection.athlete_id.clone(),
                        folder,
                        applied_folder_id,
                        local_record,
                    }) {
                        SharedPlanRead::Found(found) => {
                            let event_ids = calendar_events
                                .iter()
                                .map(|event| event.id)
                                .collect::<Vec<_>>();
                            let moved_events = found
                                .record
                                .moved_events_of(&selection.athlete_id, &event_ids)
                                .into_iter()
                                .collect();
                            Some(AppliedPlanRead {
                                record: Some(found.record),
                                folder_id: applied_folder_id,
                                moved_events,
                            })
                        }
                        SharedPlanRead::ProvenAbsent
                        | SharedPlanRead::Foreign
                        | SharedPlanRead::Malformed(_)
                        | SharedPlanRead::Unreadable(_) => None,
                    }
                });

            if selection.athlete_id != self.session.reads.selected_athlete_id()
                || selection.epoch != self.session.reads.selection_epoch()
            {
                return Err(GeneratorLoadError::StaleSelection);
            }
            Ok(LoadedInputs {
                today: Some(today),
                settings,
                distance_basis: Some(distance_basis),
                time_basis: Some(time_basis),
                spans,
                calendar_events,
                events_through: Some(event_to),
                history_runs: run_history,
                reports,
                applied,
                upcoming_race,
                readiness: Some(readiness),
                weekdays,
                pattern,
                athlete_first_name,
                taken_names,
                wellness_records,
                wellness_available,
                wellness_through: Some(event_to),
                calendar_readable,
                form_as_percent: self.effective_form.as_percent(),
            })
        })
    }
}

fn read_error(message: &str) -> GeneratorLoadError {
    GeneratorLoadError::Read(message.to_string())
}
