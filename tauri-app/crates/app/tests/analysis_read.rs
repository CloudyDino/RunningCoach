use std::collections::BTreeSet;
use std::sync::{Arc, Mutex};

use chrono::NaiveDate;
use runningcoach_app::analysed_folder::AnalyseScope;
use runningcoach_app::analysis_service::{analyse_read, recheck_fingerprint, ReadError};
use runningcoach_app::analysis_session::{
    AnalysisPreferencesError, AnalysisReadSource, AnalysisSession, AnalysisSourceError,
};
use runningcoach_data::dtos::{AthleteDto, TrainingPlanDto};
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::plan_details_block::{encode, SharedPlanDetails};
use runningcoach_data::preference_records::{AppPreferences, AthleteSettings, PlanRecord};
use runningcoach_data::reservation::ResourceSet;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_span::InjuryReportMarker;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::wellness::WellnessRecord;
use runningcoach_domain::workout_model::DistanceUnit;

#[derive(Clone, Default)]
struct Calls {
    athlete_ids: Arc<Mutex<Vec<String>>>,
    event_ranges: Arc<Mutex<Vec<(NaiveDate, NaiveDate)>>>,
    injury_ranges: Arc<Mutex<Vec<(NaiveDate, NaiveDate)>>>,
    scopes: Arc<Mutex<Vec<ResourceSet>>>,
    reads: Arc<Mutex<usize>>,
}

#[derive(Default, Clone)]
struct Data {
    selected: String,
    epoch: i64,
    plan_id: Option<i64>,
    folders: Vec<FolderSnapshot>,
    workouts: Vec<PlanWorkout>,
    preferences: AppPreferences,
    events: Vec<CalendarEvent>,
    injury_events: Vec<CalendarEvent>,
}

#[derive(Clone)]
struct FakeSource {
    data: Arc<Mutex<Data>>,
    calls: Calls,
    today: NaiveDate,
}

impl FakeSource {
    fn new() -> Self {
        let folder = FolderSnapshot {
            id: 7,
            name: "March plan".to_string(),
            start_date: Some(date(2027, 3, 1)),
            description: None,
            athlete_id: Some("owner".to_string()),
            starting_ctl: Some(30),
            starting_atl: Some(35),
        };
        let record = PlanRecord {
            folder_id: 7,
            owner_id: "owner".to_string(),
            athlete_id: "runner".to_string(),
            method: "DANIELS".to_string(),
            origin: "GENERATED".to_string(),
            plan_type: "BASE".to_string(),
            ..Default::default()
        };
        let mut preferences = AppPreferences::default();
        preferences.plans.insert("7".to_string(), record);
        let data = Data {
            selected: "runner".to_string(),
            epoch: 4,
            plan_id: Some(7),
            folders: vec![folder],
            workouts: vec![
                workout(2, 1, "Easy", Some("second note")),
                workout(1, 0, "Easy", Some("first note")),
            ],
            preferences,
            ..Default::default()
        };
        Self {
            data: Arc::new(Mutex::new(data)),
            calls: Calls::default(),
            today: date(2027, 3, 4),
        }
    }

    fn session(&self) -> AnalysisSession {
        AnalysisSession::new(Arc::new(self.clone()))
    }

    fn mutate(&self, change: impl FnOnce(&mut Data)) {
        change(&mut self.data.lock().unwrap());
    }
}

impl AnalysisReadSource for FakeSource {
    fn owner_id(&self) -> &str {
        "owner"
    }

    fn selected_athlete_id(&self) -> String {
        self.data.lock().unwrap().selected.clone()
    }

    fn selection_epoch(&self) -> i64 {
        self.data.lock().unwrap().epoch
    }

    fn distance_unit(&self) -> Option<DistanceUnit> {
        Some(DistanceUnit::MI)
    }

    fn analysis_today(&self, _plan: &TrainingPlanDto) -> Result<NaiveDate, AnalysisSourceError> {
        Ok(self.today)
    }

    fn training_plan<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<TrainingPlanDto, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        let data = self.data.lock().unwrap();
        ready(Ok(TrainingPlanDto {
            athlete_id: Some(athlete_id.to_string()),
            training_plan_id: data.plan_id,
            training_plan_start_date: Some("2027-03-01".to_string()),
            timezone: Some("UTC".to_string()),
            training_plan: None,
        }))
    }

    fn athlete<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        ready(Ok(AthleteDto {
            id: athlete_id.to_string(),
            name: Some("Runner".to_string()),
            sport_settings: Vec::new(),
            measurement_preference: None,
            form_as_percent: None,
            training_availability: None,
            timezone: Some("UTC".to_string()),
        }))
    }

    fn activities<'a>(
        &'a self,
        _oldest: NaiveDate,
        _newest: NaiveDate,
        _with_intervals_for: BTreeSet<String>,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        ready(Ok(Vec::new()))
    }

    fn activities_before<'a>(
        &'a self,
        _from: NaiveDate,
        _today: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<RunActivity>, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        ready(Ok(Vec::new()))
    }

    fn wellness<'a>(
        &'a self,
        _oldest: NaiveDate,
        _newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<WellnessRecord>, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        ready(Ok(Vec::new()))
    }

    fn events_with_lookback<'a>(
        &'a self,
        from: NaiveDate,
        to: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        self.calls.event_ranges.lock().unwrap().push((from, to));
        ready(Ok(self.data.lock().unwrap().events.clone()))
    }

    fn injury_events<'a>(
        &'a self,
        oldest: NaiveDate,
        newest: NaiveDate,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<Vec<CalendarEvent>, AnalysisSourceError>> {
        self.calls
            .athlete_ids
            .lock()
            .unwrap()
            .push(athlete_id.into());
        self.calls
            .injury_ranges
            .lock()
            .unwrap()
            .push((oldest, newest));
        ready(Ok(self.data.lock().unwrap().injury_events.clone()))
    }

    fn owner_folders(&self) -> BoxFuture<'_, Result<Vec<FolderSnapshot>, AnalysisSourceError>> {
        ready(Ok(self.data.lock().unwrap().folders.clone()))
    }

    fn folder_workouts(
        &self,
        _folder_id: i64,
    ) -> BoxFuture<'_, Result<Vec<PlanWorkout>, AnalysisSourceError>> {
        ready(Ok(self.data.lock().unwrap().workouts.clone()))
    }

    fn preferences<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, AnalysisPreferencesError>> {
        *self.calls.reads.lock().unwrap() += 1;
        self.calls.scopes.lock().unwrap().push(resources.clone());
        ready(Ok(self.data.lock().unwrap().preferences.clone()))
    }
}

#[tokio::test]
async fn reads_are_scoped_get_only_and_order_workouts() {
    let source = FakeSource::new();
    let context = analyse_read(&source.session(), AnalyseScope::applied())
        .await
        .expect("analysis");

    assert_eq!(context.selection.owner_id, "owner");
    assert_eq!(context.selection.athlete_id, "runner");
    assert_eq!(context.selection.epoch, 4);
    assert_eq!(context.folder_id, Some(7));
    assert!(context.method_known);
    assert_eq!(
        context
            .review
            .as_ref()
            .expect("immutable review")
            .fingerprint
            .len(),
        64
    );
    assert!(source
        .calls
        .athlete_ids
        .lock()
        .unwrap()
        .iter()
        .all(|athlete| athlete == "runner"));
    assert_eq!(*source.calls.reads.lock().unwrap(), 1);
    serde_json::to_string(&context).expect("the consumer DTO serializes");
}

#[tokio::test]
async fn an_explicit_foreign_folder_is_rejected() {
    let source = FakeSource::new();
    source.mutate(|data| data.folders[0].athlete_id = Some("other-owner".to_string()));

    assert!(matches!(
        analyse_read(&source.session(), AnalyseScope::folder(7)).await,
        Err(ReadError::ForeignScope { .. })
    ));
}

#[tokio::test]
async fn stale_epoch_and_changed_workout_notes_are_refused() {
    let source = FakeSource::new();
    let session = source.session();
    let reviewed = analyse_read(&session, AnalyseScope::applied())
        .await
        .unwrap()
        .review
        .unwrap();
    let second = analyse_read(&session, AnalyseScope::applied())
        .await
        .unwrap()
        .review
        .unwrap();
    assert_eq!(reviewed.fingerprint, second.fingerprint);
    assert!(recheck_fingerprint(&session, &reviewed).await.is_ok());

    source.mutate(|data| {
        data.workouts[0].description = Some("changed note".to_string());
    });
    assert!(matches!(
        recheck_fingerprint(&session, &reviewed).await,
        Err(ReadError::StaleFingerprint)
    ));

    source.mutate(|data| data.epoch += 1);
    assert!(matches!(
        recheck_fingerprint(&session, &reviewed).await,
        Err(ReadError::StaleSelection)
    ));
}

#[tokio::test]
async fn rejected_fingerprints_do_not_change_review_freshness() {
    let source = FakeSource::new();
    let session = source.session();
    let reviewed = analyse_read(&session, AnalyseScope::applied())
        .await
        .unwrap()
        .review
        .unwrap();
    source.mutate(|data| {
        let settings = AthleteSettings {
            rejected_fingerprints: std::iter::once("retained:1".to_string()).collect(),
            ..Default::default()
        };
        data.preferences
            .athletes
            .insert("runner".to_string(), settings);
    });

    let fresh = recheck_fingerprint(&session, &reviewed)
        .await
        .expect("rejections are presentation state");
    assert!(fresh.fingerprint == reviewed.fingerprint);
    assert!(fresh.settings.rejected_fingerprints.is_empty());
}

#[tokio::test]
async fn a_method_hint_is_advisory_and_never_written() {
    let source = FakeSource::new();
    source.mutate(|data| data.preferences.plans.clear());
    let context = analyse_read(
        &source.session(),
        AnalyseScope::applied_with_method(runningcoach_domain::training_method::MethodId::Singles),
    )
    .await
    .unwrap();

    assert_eq!(context.method.as_deref(), Some("SINGLES"));
    assert!(!context.method_known);
    assert!(context.record.is_none());
    assert!(context.review.is_none());
    assert!(context.suggestions.iter().all(|finding| !finding.writable));
    assert_eq!(*source.calls.reads.lock().unwrap(), 1);
    assert!(source.data.lock().unwrap().preferences.plans.is_empty());
}

#[tokio::test]
async fn shared_only_details_are_readable_but_cannot_create_write_authority() {
    let source = FakeSource::new();
    source.mutate(|data| {
        let record = data.preferences.plans.shift_remove("7").expect("record");
        data.folders[0].description =
            Some(encode(&SharedPlanDetails::from_record(&record)).expect("shared details"));
    });

    let context = analyse_read(&source.session(), AnalyseScope::applied())
        .await
        .expect("shared details remain readable");
    assert!(context.record.is_some());
    assert!(!context.local_history_available);
    assert!(context.review.is_none());
    assert!(!context.realignable);
    assert!(context.suggestions.iter().all(|finding| !finding.writable));
}

#[tokio::test]
async fn applicable_setting_and_live_event_changes_invalidate_fingerprint() {
    let source = FakeSource::new();
    let session = source.session();
    let reviewed = analyse_read(&session, AnalyseScope::applied())
        .await
        .unwrap()
        .review
        .unwrap();
    source.mutate(|data| {
        data.preferences
            .athletes
            .entry("runner".to_string())
            .or_default()
            .volume_ceiling_meters = Some(20_000.0);
    });
    assert!(matches!(
        recheck_fingerprint(&session, &reviewed).await,
        Err(ReadError::StaleFingerprint)
    ));

    source.mutate(|data| {
        data.preferences
            .athletes
            .insert("runner".to_string(), AthleteSettings::default());
        data.events.push(CalendarEvent::new(
            5,
            CalendarEvent::WORKOUT,
            date(2027, 3, 8),
            "New live workout",
            None,
            None,
        ));
    });
    assert!(matches!(
        recheck_fingerprint(&session, &reviewed).await,
        Err(ReadError::StaleFingerprint)
    ));
}

#[tokio::test]
async fn reads_exact_analysis_and_report_windows_and_recognises_fresh_markers() {
    let source = FakeSource::new();
    let marker = InjuryReportMarker::active("123e4567-e89b-12d3-a456-426614174000")
        .unwrap()
        .external_id();
    source.mutate(|data| {
        let mut event = CalendarEvent::new(99, "INJURED", date(2027, 3, 2), "Calf", None, None);
        event.external_id = Some(marker);
        data.injury_events.push(event);
    });
    let context = analyse_read(&source.session(), AnalyseScope::applied())
        .await
        .unwrap();

    assert_eq!(
        context
            .active_injury
            .as_ref()
            .map(|report| report.note.as_str()),
        Some("Calf")
    );
    assert_eq!(
        *source.calls.event_ranges.lock().unwrap(),
        [(date(2027, 2, 4), date(2028, 3, 4))]
    );
    assert_eq!(
        source.calls.injury_ranges.lock().unwrap()[0],
        (date(2017, 3, 6), date(2027, 3, 4))
    );
    assert!(source.calls.scopes.lock().unwrap()[0]
        .iter()
        .any(|resource| { format!("{resource:?}").contains("AvailabilitySpan") }));
}

fn workout(id: i64, day: i32, name: &str, description: Option<&str>) -> PlanWorkout {
    PlanWorkout {
        id,
        folder_id: 7,
        day,
        name: name.to_string(),
        description: description.map(str::to_string),
        doc: None,
    }
}

fn date(year: i32, month: u32, day: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(year, month, day).unwrap()
}

fn ready<T: Send + 'static>(value: T) -> BoxFuture<'static, T> {
    Box::pin(std::future::ready(value))
}
