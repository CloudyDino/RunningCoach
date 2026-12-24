#![cfg(not(target_arch = "wasm32"))]

use std::sync::Arc;
use std::time::Duration;

use runningcoach_app::athlete_reads::AthleteReads;
use runningcoach_app::dashboard_holder::{
    read_dashboard_inputs, read_dashboard_plan_inputs, DashboardReadError, DashboardReadScope,
};
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_test_upstream::{Faults, LoopbackUpstream, SyntheticIntervals};

fn client(server: &LoopbackUpstream) -> Arc<IntervalsClient> {
    Arc::new(IntervalsClient::new(
        Box::new(NativeTransport::new().unwrap()),
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
        server.api_base_url(),
        Box::new(|_| Box::pin(std::future::ready(()))),
        Box::new(|_| {}),
        Box::new(NativePlatform),
    ))
}

fn reads(server: &LoopbackUpstream) -> AthleteReads {
    let clock = server.profile("synthetic-dashboard").clock;
    AthleteReads::new(
        client(server),
        SyntheticIntervals::COACH,
        vec![
            SyntheticIntervals::COACH.to_string(),
            SyntheticIntervals::RUNNER.to_string(),
        ],
        move || clock.now(),
        |instant| instant.date_naive(),
    )
}

#[tokio::test]
async fn dashboard_reads_exact_athlete_windows_and_owner_library_through_native_transport() {
    let server = LoopbackUpstream::start();
    let reads = reads(&server);
    reads.select(SyntheticIntervals::RUNNER).unwrap();
    let scope = DashboardReadScope::capture(&reads);

    let core = read_dashboard_inputs(&reads, scope.clone()).await.unwrap();
    assert_eq!(SyntheticIntervals::RUNNER, core.scope.athlete_id);
    assert_eq!("2026-09-14", core.activity_range.oldest.to_string());
    assert_eq!("2026-12-07", core.activity_range.newest.to_string());
    assert_eq!("2026-09-14", core.wellness_range.oldest.to_string());
    assert_eq!("2026-12-21", core.wellness_range.newest.to_string());
    assert!(!core.activities.is_empty());
    assert!(!core.wellness.is_empty());

    let plan = read_dashboard_plan_inputs(&reads, scope, &core.plan, core.today)
        .await
        .unwrap();
    assert_eq!(core.plan.training_plan_id, plan.plan_id);
    assert_eq!("2026-12-07", plan.event_range.oldest.to_string());
    assert_eq!("2027-01-10", plan.event_range.newest.to_string());
    assert!(plan
        .owner_folders
        .as_ref()
        .is_some_and(|result| result.as_ref().is_ok()));
    assert!(!plan.workouts.is_empty());
    assert!(!plan.events.is_empty());

    let requests = server.fake().requests();
    let request = |suffix: &str| {
        requests
            .iter()
            .find(|request| request.path.ends_with(suffix))
            .expect(suffix)
    };
    let plan_request = request("/athlete/i900002/training-plan");
    let activities_request = request("/athlete/i900002/activities");
    let wellness_request = request("/athlete/i900002/wellness");
    let events_request = request("/athlete/i900002/events");
    let folder_request = request("/athlete/i900001/folders");
    let workouts_request = request("/athlete/i900001/workouts");

    assert_eq!(
        "2026-09-14",
        activities_request.query.get("oldest").unwrap()
    );
    assert_eq!(
        "2026-12-07",
        activities_request.query.get("newest").unwrap()
    );
    assert_eq!("2026-09-14", wellness_request.query.get("oldest").unwrap());
    assert_eq!("2026-12-21", wellness_request.query.get("newest").unwrap());
    assert_eq!("2025-12-07", events_request.query.get("oldest").unwrap());
    assert_eq!("2027-01-10", events_request.query.get("newest").unwrap());
    assert_eq!(
        SyntheticIntervals::PLAN_FOLDER.to_string(),
        workouts_request.query["folderId"]
    );
    assert!(plan_request.query.is_empty());
    assert!(folder_request.query.is_empty());
    assert!(requests
        .iter()
        .all(|request| !request.path.contains("/athlete/i900001/activities")));
    assert!(server.fake().writes().is_empty());
    assert!(server.fake().landed_writes().is_empty());
}

#[tokio::test]
async fn an_away_and_back_selection_rejects_the_captured_dashboard_read() {
    let server = LoopbackUpstream::start();
    server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/training-plan", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::delay(Duration::from_millis(100)),
    );
    let reads = reads(&server);
    reads.select(SyntheticIntervals::RUNNER).unwrap();
    let scope = DashboardReadScope::capture(&reads);
    let mut pending = Box::pin(read_dashboard_inputs(&reads, scope));

    tokio::select! {
        _ = &mut pending => panic!("the scripted read should still be pending"),
        () = tokio::time::sleep(Duration::from_millis(10)) => {
            reads.select(SyntheticIntervals::COACH).unwrap();
            reads.select(SyntheticIntervals::RUNNER).unwrap();
        }
    }

    assert!(matches!(
        pending.await,
        Err(DashboardReadError::StaleSelection)
    ));
    assert!(server.fake().requests().iter().all(|request| {
        !request.path.contains("/athlete/i900001/activities")
            && !request.path.contains("/athlete/i900001/wellness")
    }));
}

#[tokio::test]
async fn a_folder_failure_remains_visible_while_workouts_and_events_are_read() {
    let server = LoopbackUpstream::start();
    server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/folders", SyntheticIntervals::COACH),
        0,
        1,
        Faults::forbidden(),
    );
    let reads = reads(&server);
    reads.select(SyntheticIntervals::RUNNER).unwrap();
    let scope = DashboardReadScope::capture(&reads);
    let core = read_dashboard_inputs(&reads, scope.clone()).await.unwrap();

    let plan = read_dashboard_plan_inputs(&reads, scope, &core.plan, core.today)
        .await
        .unwrap();

    assert!(plan.owner_folders.as_ref().is_some_and(|result| result
        .as_ref()
        .is_err_and(|error| error.to_string().contains("HTTP 403"))));
    assert!(!plan.workouts.is_empty());
    assert!(!plan.events.is_empty());
    assert!(server.fake().writes().is_empty());
}
