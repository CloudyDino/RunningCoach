#![cfg(not(target_arch = "wasm32"))]

use std::sync::{Arc, Mutex};

use chrono::{DateTime, NaiveDate, Utc};
use runningcoach_app::app_session::{AppSession, SessionPolicy};
use runningcoach_app::athlete_reads::AthleteReads;
use runningcoach_app::calendar_holder::{
    CalendarHolder, CalendarSelectEntryRequestV1, CalendarSelectFolderRequestV1,
    CalendarShowMonthRequestV1,
};
use runningcoach_app::preference_read_resources::preference_read_resources_for_plans;
use runningcoach_app::preferences_services::PreferencesServices;
use runningcoach_app::write_coordinator::WriteCoordinator;
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::preference_records::{AppPreferences, PlanRecord};
use runningcoach_data::preferences_access::{
    PreferencesAccess, PreferencesAccessException, SharedPreferencesTransform,
};
use runningcoach_data::reservation::ResourceSet;
use runningcoach_test_upstream::{Interval, LoopbackUpstream, SyntheticIntervals};

struct Preferences {
    scopes: Mutex<Vec<ResourceSet>>,
    value: AppPreferences,
}

impl Preferences {
    fn with_value(value: AppPreferences) -> Self {
        Self {
            scopes: Mutex::new(Vec::new()),
            value,
        }
    }
}

impl PreferencesAccess for Preferences {
    fn load_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        self.scopes.lock().unwrap().push(resources.clone());
        Box::pin(std::future::ready(Ok(self.value.clone())))
    }

    fn update_scoped<'a>(
        &'a self,
        _resources: &'a ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
        let next = transform(self.value.clone());
        Box::pin(std::future::ready(Ok(next)))
    }
}

#[tokio::test]
async fn calendar_holder_reads_through_native_client_and_loopback_upstream() {
    let mut state = SyntheticIntervals::state();
    let activity = state
        .activities
        .get_mut(SyntheticIntervals::RUNNER)
        .unwrap()
        .iter_mut()
        .find(|activity| activity.id == "a1")
        .unwrap();
    activity.paired_event_id = Some(6_001);
    state.activity_intervals.insert(
        "a1".to_string(),
        vec![Interval {
            kind: Some("WORK".to_string()),
            elapsed_time: Some(1_800),
            distance: Some(8_000.0),
        }],
    );
    let upstream = LoopbackUpstream::start_with_state(state);
    let client = Arc::new(IntervalsClient::new(
        Box::new(NativeTransport::new().expect("native transport")),
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
        upstream.api_base_url(),
        Box::new(|_| Box::pin(std::future::ready(()))),
        Box::new(|_| {}),
        Box::new(NativePlatform),
    ));
    let reads = AthleteReads::new(
        client,
        SyntheticIntervals::COACH,
        vec![
            SyntheticIntervals::COACH.to_string(),
            SyntheticIntervals::RUNNER.to_string(),
            SyntheticIntervals::BLOCKING_RUNNER.to_string(),
        ],
        fixed_now,
        |instant| {
            instant
                .with_timezone(&chrono_tz::America::Chicago)
                .date_naive()
        },
    );
    reads.select(SyntheticIntervals::RUNNER).unwrap();
    let mut value = AppPreferences::default();
    value.plans.insert(
        SyntheticIntervals::PLAN_FOLDER.to_string(),
        PlanRecord {
            folder_id: SyntheticIntervals::PLAN_FOLDER,
            owner_id: SyntheticIntervals::COACH.to_string(),
            athlete_id: SyntheticIntervals::RUNNER.to_string(),
            method: "DANIELS".to_string(),
            requested_start_date: Some(SyntheticIntervals::today()),
            ..PlanRecord::default()
        },
    );
    let preferences = Arc::new(Preferences::with_value(value));
    let session = Arc::new(AppSession::new(
        reads,
        Arc::new(WriteCoordinator::new()),
        PreferencesServices::new(preferences.clone()),
        fixed_now,
        |instant| {
            instant
                .with_timezone(&chrono_tz::America::Chicago)
                .date_naive()
        },
        SessionPolicy::default(),
        None,
    ));
    let holder = CalendarHolder::from_session(session);

    holder.refresh_calendar().await.expect("initial read");
    let snapshot = holder.snapshot();
    assert_eq!(Some("2026-12-01"), snapshot.month.as_deref());
    assert_eq!(
        Some(SyntheticIntervals::PLAN_FOLDER.to_string()),
        snapshot.applied_folder_id
    );
    assert!(!snapshot.weeks.is_empty());
    assert!(snapshot
        .weeks
        .iter()
        .flat_map(|week| &week.days)
        .flat_map(|day| &day.entries)
        .any(|entry| entry.event.is_some()));
    assert_eq!(
        &preference_read_resources_for_plans(
            SyntheticIntervals::RUNNER,
            Some(SyntheticIntervals::COACH),
            [
                SyntheticIntervals::PLAN_FOLDER,
                SyntheticIntervals::OTHER_FOLDER,
            ],
        ),
        preferences.scopes.lock().unwrap().last().unwrap()
    );
    assert_eq!(
        snapshot
            .folders
            .iter()
            .find(|folder| folder.id == SyntheticIntervals::PLAN_FOLDER.to_string())
            .and_then(|folder| folder.method.as_deref()),
        Some("DANIELS"),
        "the production constructor must use 03's validated plan reader"
    );
    assert!(
        !snapshot
            .notices
            .iter()
            .any(|notice| notice.code == "PLAN_SETTINGS_UNKNOWN"),
        "a valid selected record has trustworthy settings"
    );
    let key = snapshot
        .weeks
        .iter()
        .flat_map(|week| &week.days)
        .flat_map(|day| &day.entries)
        .find_map(|entry| entry.key.clone())
        .expect("a stable entry key");
    holder
        .select_entry(CalendarSelectEntryRequestV1 { key: Some(key) })
        .await
        .expect("entry selection");
    holder
        .select_folder(CalendarSelectFolderRequestV1 {
            folder_id: Some(SyntheticIntervals::OTHER_FOLDER.to_string()),
        })
        .await
        .expect("folder selection");
    assert!(holder.snapshot().alignment_error.is_some());

    holder
        .show_month(CalendarShowMonthRequestV1 {
            month: "2027-01-01".to_string(),
        })
        .await
        .expect("month read");

    let requests = upstream.fake().requests();
    assert!(
        upstream.fake().writes().is_empty(),
        "Calendar B is GET-only"
    );
    assert_eq!(
        4,
        requests
            .iter()
            .filter(|request| request.method == "GET" && request.path.ends_with("/events"))
            .count(),
        "each refresh/month uses the two explicit event windows"
    );
    let activity_requests: Vec<_> = requests
        .iter()
        .filter(|request| request.method == "GET" && request.path.ends_with("/activities"))
        .collect();
    assert_eq!(
        1,
        activity_requests.len(),
        "the wholly future January activity window is skipped"
    );
    assert!(activity_requests.iter().all(|request| {
        request
            .query
            .get("newest")
            .and_then(|value| value.parse::<NaiveDate>().ok())
            .is_some_and(|newest| newest <= SyntheticIntervals::today())
    }));
    let details: Vec<_> = requests
        .iter()
        .filter(|request| request.path.ends_with("/activities/a1"))
        .collect();
    assert_eq!(
        1,
        details.len(),
        "only paired WORKOUT activity details are read"
    );
}

fn fixed_now() -> DateTime<Utc> {
    DateTime::parse_from_rfc3339("2026-12-07T12:00:00Z")
        .unwrap()
        .with_timezone(&Utc)
}
