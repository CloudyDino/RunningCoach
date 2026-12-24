#![cfg(all(feature = "native-transport", not(target_arch = "wasm32")))]

use std::collections::BTreeSet;
use std::future::ready;
use std::time::{Duration, Instant};

use runningcoach_data::dtos::{
    AvailabilityCategory, AvailabilityEventDto, EventUpdateDto, FolderCreateDto, WorkoutCreateDto,
    WorkoutUpdateDto,
};
use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::BoxFuture;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::oauth_pkce::pkce_s256_challenge;
use runningcoach_data::transport_platform::{
    oauth_encode, Transport, TransportFailure, TransportRequest, TransportResponse,
};
use runningcoach_test_upstream::{
    Faults, LoopbackUpstream, SyntheticIntervals, APPROVE_PATH, AUTHORIZE_PATH,
};

fn client(server: &LoopbackUpstream, credentials: ApiCredentials) -> IntervalsClient {
    IntervalsClient::new(
        Box::new(NativeTransport::new().unwrap()),
        credentials,
        server.api_base_url(),
        Box::new(|_| Box::pin(ready(()))),
        Box::new(|_| {}),
        Box::new(NativePlatform),
    )
}

struct TimeoutTransport {
    inner: NativeTransport,
    timeout: Duration,
}

impl Transport for TimeoutTransport {
    fn send<'a>(
        &'a self,
        request: &'a TransportRequest<'a>,
    ) -> BoxFuture<'a, Result<TransportResponse, TransportFailure>> {
        Box::pin(async move {
            tokio::time::timeout(self.timeout, self.inner.send(request))
                .await
                .map_err(|_| TransportFailure {
                    kind: "Timeout".to_string(),
                    message: "synthetic client deadline".to_string(),
                })?
        })
    }
}

fn timeout_client(server: &LoopbackUpstream) -> IntervalsClient {
    IntervalsClient::new(
        Box::new(TimeoutTransport {
            inner: NativeTransport::new().unwrap(),
            timeout: Duration::from_millis(20),
        }),
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
        server.api_base_url(),
        Box::new(|_| Box::pin(ready(()))),
        Box::new(|_| {}),
        Box::new(NativePlatform),
    )
}

#[tokio::test]
async fn basic_client_reads_synthetic_profile_and_training_plan_through_native_transport() {
    let server = LoopbackUpstream::start();
    let profile = server.profile("synthetic-config");
    let client = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
    );

    let athlete = client
        .get_athlete(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(Some("Synthetic Runner"), athlete.name.as_deref());
    assert_eq!("America/Chicago", athlete.timezone.as_deref().unwrap());
    assert_eq!(4.0, athlete.sport_settings[0].threshold_pace.unwrap());
    assert!(!athlete
        .sport_settings
        .iter()
        .any(|settings| settings.types.is_empty()));

    let plan = client
        .get_training_plan(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(Some(SyntheticIntervals::PLAN_FOLDER), plan.training_plan_id);
    assert_eq!(
        Some("Synthetic 10K plan"),
        plan.training_plan
            .as_ref()
            .map(|folder| folder.name.as_str())
    );
    assert_eq!(SyntheticIntervals::today(), profile.clock.today());
    assert!(profile.fake_base_url.starts_with("http://127.0.0.1:"));
}

#[tokio::test]
async fn native_client_applies_a_synthetic_plan_and_oauth_respects_coach_app_permission() {
    let server = LoopbackUpstream::start();
    let basic = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
    );
    let applied = basic
        .apply_training_plan(
            SyntheticIntervals::RUNNER,
            SyntheticIntervals::OTHER_FOLDER,
            "2027-01-04",
        )
        .await
        .unwrap();
    assert_eq!(
        Some(SyntheticIntervals::OTHER_FOLDER),
        applied.training_plan_id
    );

    let oauth = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::OAUTH_TOKEN.to_string(), true),
    );
    let private = oauth
        .get_athlete(SyntheticIntervals::BLOCKING_RUNNER)
        .await
        .unwrap_err();
    assert_eq!(Some(403), private.status);
}

#[tokio::test]
async fn authorize_approve_exchange_and_revoke_run_end_to_end() {
    let server = LoopbackUpstream::start();
    let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    let state = "synthetic-state";
    let redirect_uri = format!("{}/synthetic-callback", server.origin());
    let authorize = format!(
        "{}{}?client_id={}&redirect_uri={}&scope={}&state={}&code_challenge={}&code_challenge_method=S256",
        server.origin(),
        AUTHORIZE_PATH,
        oauth_encode("synthetic-client"),
        oauth_encode(&redirect_uri),
        oauth_encode("ACTIVITY:READ"),
        oauth_encode(state),
        oauth_encode(&pkce_s256_challenge(verifier)),
    );
    let http = reqwest::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .unwrap();
    let page = http.get(authorize).send().await.unwrap();
    assert_eq!(200, page.status());
    let html = page.text().await.unwrap();
    let approval_id = html
        .split("name=\"approval_id\" value=\"")
        .nth(1)
        .unwrap()
        .split('"')
        .next()
        .unwrap();
    let approved = http
        .post(format!("{}{}", server.origin(), APPROVE_PATH))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .body(format!("approval_id={}", oauth_encode(approval_id)))
        .send()
        .await
        .unwrap();
    assert_eq!(302, approved.status());
    let redirect = approved.headers()["location"].to_str().unwrap();
    let query = reqwest::Url::parse(redirect)
        .unwrap()
        .query_pairs()
        .into_owned()
        .collect::<std::collections::HashMap<_, _>>();
    assert_eq!(Some(state), query.get("state").map(String::as_str));
    let code = query.get("code").unwrap();

    let anonymous = client(
        &server,
        ApiCredentials::new("unused-anonymous-value".to_string(), false),
    );
    let token = anonymous
        .exchange_oauth_code("synthetic-client", code, verifier)
        .await
        .unwrap();
    assert_eq!(SyntheticIntervals::COACH, token.athlete.id);
    let exchanged = client(
        &server,
        ApiCredentials::new(token.access_token.clone(), true),
    );
    assert_eq!(
        SyntheticIntervals::COACH,
        exchanged
            .get_athlete(SyntheticIntervals::COACH)
            .await
            .unwrap()
            .id
    );
    assert_eq!(
        Some(400),
        anonymous
            .exchange_oauth_code("synthetic-client", code, verifier)
            .await
            .unwrap_err()
            .status
    );

    exchanged.revoke_oauth().await.unwrap();
    assert_eq!(
        Some(401),
        exchanged
            .get_athlete(SyntheticIntervals::COACH)
            .await
            .unwrap_err()
            .status
    );
    assert_eq!(3, server.fake().landed_writes().len());
}

#[tokio::test]
async fn native_client_reads_every_f5b_endpoint_group_through_loopback() {
    let server = LoopbackUpstream::start();
    let client = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
    );

    let activities = client
        .get_activities(SyntheticIntervals::RUNNER, "2026-11-01", "2026-12-31", 7)
        .await
        .unwrap();
    assert_eq!(20, activities.len());
    assert_eq!(
        (1..=28)
            .filter(|days_ago| !matches!(days_ago % 7, 3 | 5))
            .count(),
        activities.len()
    );
    assert!(activities
        .windows(2)
        .all(|pair| pair[0].start_date_local > pair[1].start_date_local));
    let activity_ids: BTreeSet<_> = activities
        .iter()
        .map(|activity| activity.id.as_str())
        .collect();
    assert_eq!(20, activity_ids.len());
    assert!(activity_ids.contains("a1"));
    assert!(activity_ids.contains("a28"));

    let activity_queries: Vec<_> = server
        .fake()
        .requests()
        .into_iter()
        .filter(|request| request.path.ends_with("/activities"))
        .map(|request| request.query)
        .collect();
    assert_eq!(4, activity_queries.len());
    assert!(activity_queries
        .iter()
        .all(|query| query["oldest"] == "2026-11-01" && query["limit"] == "7"));
    assert_eq!("2026-12-31", activity_queries[0]["newest"]);
    assert_eq!(
        3,
        activity_queries
            .windows(2)
            .filter(|pair| pair[0]["newest"] != pair[1]["newest"])
            .count()
    );

    let requested_ids: Vec<String> = (0..45)
        .map(|index| if index == 0 { "a15" } else { "a1" }.to_string())
        .collect();
    let details = client
        .get_activity_details(SyntheticIntervals::RUNNER, &requested_ids)
        .await
        .unwrap();
    assert_eq!(45, details.len());
    let race = details.first().unwrap();
    assert_eq!("a15", race.id);
    assert_eq!(
        2_380,
        race.icu_intervals.as_ref().unwrap()[0]
            .elapsed_time
            .unwrap()
    );
    let detail_requests: Vec<_> = server
        .fake()
        .requests()
        .into_iter()
        .filter(|request| {
            request.path.contains("/activities/")
                && request
                    .query
                    .get("intervals")
                    .is_some_and(|value| value == "true")
        })
        .collect();
    assert_eq!(2, detail_requests.len());
    assert_eq!(
        vec![40, 5],
        detail_requests
            .iter()
            .map(|request| request.path.rsplit('/').next().unwrap().split(',').count())
            .collect::<Vec<_>>()
    );

    let wellness = client
        .get_wellness(SyntheticIntervals::RUNNER, "2026-11-24", "2026-12-07")
        .await
        .unwrap();
    assert_eq!(14, wellness.len());
    assert_eq!("2026-12-07", wellness[0].date);
    assert_eq!(Some(&52.0), wellness[0].values.get("ctl"));
    assert_eq!(Some(&48.0), wellness[0].values.get("restingHR"));
    assert!(!wellness
        .iter()
        .any(|record| record.values.contains_key("comments")));
    let wellness_request = server
        .fake()
        .requests()
        .into_iter()
        .find(|request| request.path.ends_with("/wellness"))
        .unwrap();
    assert_eq!("2026-11-24", wellness_request.query["oldest"]);
    assert_eq!("2026-12-07", wellness_request.query["newest"]);

    let categories = BTreeSet::from(["HOLIDAY".to_string(), "WORKOUT".to_string()]);
    let events = client
        .get_events(
            SyntheticIntervals::RUNNER,
            "2026-11-30",
            "2026-12-31",
            &categories,
        )
        .await
        .unwrap();
    assert_eq!(6, events.len());
    assert!(events
        .iter()
        .all(|event| categories.contains(&event.category)));
    assert!(events
        .iter()
        .any(|event| event.id == SyntheticIntervals::HOLIDAY_EVENT));
    let event_request = server
        .fake()
        .requests()
        .into_iter()
        .find(|request| request.path.ends_with("/events"))
        .unwrap();
    assert_eq!("HOLIDAY,WORKOUT", event_request.query["category"]);

    let settings = client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(1, settings.len());
    assert_eq!(Some(SyntheticIntervals::RUN_SETTINGS + 1), settings[0].id);
    assert_eq!(Some(4.0), settings[0].threshold_pace);
    assert_eq!(
        Some(&vec![130, 145, 160, 172, 185]),
        settings[0].hr_zones.as_ref()
    );

    server.fake().edit(|state| {
        state
            .folder_extra_fields
            .entry(SyntheticIntervals::COACH.to_string())
            .or_default()
            .entry(SyntheticIntervals::PLAN_FOLDER)
            .or_default()
            .insert("synthetic_nullable".to_string(), serde_json::Value::Null);
    });
    let folders = client.get_folders(SyntheticIntervals::COACH).await.unwrap();
    assert_eq!(
        vec![
            (SyntheticIntervals::PLAN_FOLDER, "Synthetic 10K plan"),
            (SyntheticIntervals::OTHER_FOLDER, "Synthetic library"),
        ],
        folders
            .iter()
            .map(|folder| (folder.id, folder.name.as_str()))
            .collect::<Vec<_>>()
    );
    let documents = client
        .get_folder_documents(SyntheticIntervals::COACH)
        .await
        .unwrap();
    assert_eq!(2, documents.len());
    assert!(documents.iter().all(serde_json::Value::is_object));
    assert!(documents[0]
        .get("synthetic_nullable")
        .is_some_and(serde_json::Value::is_null));
    let workouts = client
        .get_workouts(SyntheticIntervals::COACH, SyntheticIntervals::PLAN_FOLDER)
        .await
        .unwrap();
    assert_eq!(
        vec![5_001, 5_002, 5_003, 5_004, 5_005],
        workout_ids(&workouts)
    );
    let workout_request = server
        .fake()
        .requests()
        .into_iter()
        .find(|request| request.path.ends_with("/workouts"))
        .unwrap();
    assert_eq!(
        SyntheticIntervals::PLAN_FOLDER.to_string(),
        workout_request.query["folderId"]
    );
    assert!(server.fake().writes().is_empty());
    assert!(server.fake().landed_writes().is_empty());
}

#[tokio::test]
async fn native_client_writes_every_f5b_mutation_group_through_loopback() {
    let server = LoopbackUpstream::start();
    let client = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
    );

    let folder = client
        .create_folder(
            SyntheticIntervals::COACH,
            &FolderCreateDto {
                r#type: "PLAN".to_string(),
                name: "E2E plan".to_string(),
                start_date_local: "2027-01-04T00:00:00".to_string(),
                activity_types: vec!["Run".to_string()],
                workout_targets: vec!["PACE".to_string()],
                description: Some("Created through NativeTransport".to_string()),
                starting_ctl: Some(51),
                starting_atl: Some(49),
            },
        )
        .await
        .unwrap();
    let stored_folder = server
        .fake()
        .state()
        .folders
        .get(SyntheticIntervals::COACH)
        .and_then(|folders| folders.get(&folder.id))
        .cloned()
        .unwrap();
    assert_eq!("E2E plan", stored_folder.name);
    assert_eq!(
        Some("Created through NativeTransport"),
        stored_folder.description.as_deref()
    );

    let mut document = client
        .get_folder_documents(SyntheticIntervals::COACH)
        .await
        .unwrap()
        .into_iter()
        .find(|document| document["id"].as_i64() == Some(folder.id))
        .unwrap();
    document["description"] = serde_json::json!("Edited complete document");
    document["visibility"] = serde_json::json!("PRIVATE");
    document["children"] = serde_json::json!([{ "id": 321 }]);
    let updated_document = client
        .update_folder_document(SyntheticIntervals::COACH, folder.id, &document)
        .await
        .unwrap();
    assert_eq!(document, updated_document);
    let state = server.fake().state();
    assert_eq!(
        Some("Edited complete document"),
        state.folders[SyntheticIntervals::COACH][&folder.id]
            .description
            .as_deref()
    );
    assert_eq!(
        Some(&serde_json::json!("PRIVATE")),
        state.folder_extra_fields[SyntheticIntervals::COACH][&folder.id].get("visibility")
    );
    assert_eq!(
        Some(&serde_json::json!([{ "id": 321 }])),
        state.folder_extra_fields[SyntheticIntervals::COACH][&folder.id].get("children")
    );

    let workout = client
        .create_workout(
            SyntheticIntervals::COACH,
            &WorkoutCreateDto {
                folder_id: folder.id,
                r#type: "Run".to_string(),
                day: 2,
                name: "Tempo".to_string(),
                description: "- 5km Z4 Pace".to_string(),
            },
        )
        .await
        .unwrap();
    client
        .update_workout(
            SyntheticIntervals::COACH,
            workout.id,
            &WorkoutUpdateDto {
                name: "Moved tempo".to_string(),
                description: Some("- 6km Z3 Pace".to_string()),
                day: Some(4),
            },
        )
        .await
        .unwrap();
    assert_eq!(
        Some(4),
        server.fake().state().workouts[SyntheticIntervals::COACH][&workout.id].day
    );
    assert_eq!(
        Some("- 6km Z3 Pace"),
        server.fake().state().workouts[SyntheticIntervals::COACH][&workout.id]
            .description
            .as_deref()
    );

    let moved = client
        .update_event(
            SyntheticIntervals::RUNNER,
            6_001,
            &EventUpdateDto {
                start_date_local: Some("2026-12-02T00:00:00".to_string()),
                end_date_local: None,
                name: Some("Moved easy".to_string()),
                description: Some("- 7km Z2 Pace".to_string()),
                plan_folder_id: Some(SyntheticIntervals::PLAN_FOLDER),
                plan_workout_id: Some(5_001),
            },
        )
        .await
        .unwrap();
    assert_eq!(6_001, moved.id);
    assert_eq!(
        "2026-12-02T00:00:00",
        server
            .fake()
            .state()
            .event(SyntheticIntervals::RUNNER, 6_001)
            .unwrap()
            .start_date_local
    );
    assert_eq!(
        Some("Moved easy"),
        server
            .fake()
            .state()
            .event(SyntheticIntervals::RUNNER, 6_001)
            .unwrap()
            .name
            .as_deref()
    );

    let created_event = client
        .create_availability_event(
            SyntheticIntervals::RUNNER,
            &AvailabilityEventDto {
                category: AvailabilityCategory::Sick,
                start_date_local: "2027-01-11T00:00:00".to_string(),
                end_date_local: "2027-01-14T00:00:00".to_string(),
                name: "Sick".to_string(),
                training_availability: "LIMITED".to_string(),
                max_training_time: Some(serde_json::json!(2_700)),
                description: Some("Synthetic illness".to_string()),
                external_id: None,
            },
            &BTreeSet::new(),
        )
        .await
        .unwrap();
    let changed_event = client
        .update_availability_event(
            SyntheticIntervals::RUNNER,
            created_event.id,
            &AvailabilityEventDto {
                category: AvailabilityCategory::Holiday,
                start_date_local: "2027-01-11T00:00:00".to_string(),
                end_date_local: "2027-01-14T00:00:00".to_string(),
                name: "Holiday".to_string(),
                training_availability: "NORMAL".to_string(),
                max_training_time: Some(serde_json::Value::Null),
                description: Some(String::new()),
                external_id: Some("e2e-span".to_string()),
            },
        )
        .await
        .unwrap();
    assert_eq!("HOLIDAY", changed_event.category);
    assert_eq!(None, changed_event.max_training_time);
    assert_eq!(
        Some(""),
        server
            .fake()
            .state()
            .event(SyntheticIntervals::RUNNER, created_event.id)
            .unwrap()
            .description
            .as_deref()
    );

    let settings_before = client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap()
        .pop()
        .unwrap();
    let updated_settings = client
        .update_sport_settings(
            SyntheticIntervals::RUNNER,
            SyntheticIntervals::RUN_SETTINGS + 1,
            3.75,
        )
        .await
        .unwrap();
    assert_eq!(Some(3.75), updated_settings.threshold_pace);
    assert_eq!(settings_before.types, updated_settings.types);
    assert_eq!(settings_before.hr_zones, updated_settings.hr_zones);
    assert_eq!(
        settings_before.hr_zone_names,
        updated_settings.hr_zone_names
    );

    let applied = client
        .apply_training_plan(
            SyntheticIntervals::RUNNER,
            SyntheticIntervals::OTHER_FOLDER,
            "2027-02-01",
        )
        .await
        .unwrap();
    assert_eq!(
        Some(SyntheticIntervals::OTHER_FOLDER),
        applied.training_plan_id
    );
    assert_eq!(
        SyntheticIntervals::OTHER_FOLDER,
        server.fake().state().training_plans[SyntheticIntervals::RUNNER].folder_id
    );
    assert!(server
        .fake()
        .state()
        .events_of(SyntheticIntervals::RUNNER)
        .iter()
        .any(
            |event| event.plan_folder_id == Some(SyntheticIntervals::OTHER_FOLDER)
                && event.plan_workout_id == Some(5_101)
        ));

    client
        .delete_event(SyntheticIntervals::RUNNER, created_event.id)
        .await
        .unwrap();
    client
        .delete_workout(SyntheticIntervals::COACH, workout.id)
        .await
        .unwrap();
    let final_state = server.fake().state();
    assert!(final_state
        .event(SyntheticIntervals::RUNNER, created_event.id)
        .is_none());
    assert!(!final_state.workouts[SyntheticIntervals::COACH].contains_key(&workout.id));

    let writes = server.fake().writes();
    assert_eq!(11, writes.len(), "{writes:#?}");
    assert_eq!(11, server.fake().landed_writes().len());
    assert!(server.fake().exchanges().iter().all(|exchange| {
        exchange.request.method == "GET" || exchange.unknown_fields.is_empty()
    }));
    let setting_write = writes
        .iter()
        .find(|request| request.path.ends_with("/sport-settings/502"))
        .unwrap();
    assert_eq!("false", setting_write.query["recalcHrZones"]);
    assert_eq!(
        serde_json::json!({"threshold_pace": 3.75}),
        serde_json::from_str::<serde_json::Value>(&setting_write.body).unwrap()
    );
    let availability_put = writes
        .iter()
        .find(|request| {
            request.method == "PUT"
                && request
                    .path
                    .ends_with(&format!("/events/{}", created_event.id))
        })
        .unwrap();
    assert!(availability_put.body.contains("\"max_training_time\":null"));
    assert!(writes
        .iter()
        .filter(|request| request.method == "DELETE")
        .all(|request| request.query.is_empty() && request.body.is_empty()));
}

#[tokio::test]
async fn native_client_exercises_http_faults_with_state_and_request_accounting() {
    let server = LoopbackUpstream::start();
    let client = client(
        &server,
        ApiCredentials::new(SyntheticIntervals::API_KEY.to_string(), false),
    );

    let delayed = server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/sport-settings", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::delay(Duration::from_millis(20)),
    );
    let started = Instant::now();
    assert_eq!(
        Some(4.0),
        client
            .get_sport_settings(SyntheticIntervals::RUNNER)
            .await
            .unwrap()[0]
            .threshold_pace
    );
    assert!(started.elapsed() >= Duration::from_millis(20));
    assert_eq!(1, delayed.applied());
    assert_eq!(1, server.fake().requests().len());
    server.fake().clear_scripts();

    let retry = server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/sport-settings", SyntheticIntervals::RUNNER),
        0,
        2,
        Faults::server_error(),
    );
    let requests_before = server.fake().requests().len();
    client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(2, retry.applied());
    assert_eq!(3, server.fake().requests().len() - requests_before);
    server.fake().clear_scripts();

    let rate_limited = server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/sport-settings", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::rate_limited_after(7),
    );
    let requests_before = server.fake().requests().len();
    client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(1, rate_limited.applied());
    assert_eq!(2, server.fake().requests().len() - requests_before);
    assert_eq!(Some(429), server.fake().exchanges()[requests_before].status);
    server.fake().clear_scripts();

    let transport = server.fake().script(
        Some("GET"),
        &format!("/athlete/{}/sport-settings", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::transport_failure(),
    );
    let requests_before = server.fake().requests().len();
    client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap();
    assert_eq!(1, transport.applied());
    assert_eq!(2, server.fake().requests().len() - requests_before);
    assert_eq!(
        Some("synthetic connection reset"),
        server.fake().exchanges()[requests_before]
            .failure
            .as_deref()
    );
    server.fake().clear_scripts();

    let folder_name = "Recovered land-then-fail";
    let recovered = server.fake().script(
        Some("POST"),
        &format!("/athlete/{}/folders", SyntheticIntervals::COACH),
        0,
        1,
        Faults::land_then_fail(),
    );
    let requests_before = server.fake().requests().len();
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let folder = client
        .create_folder(
            SyntheticIntervals::COACH,
            &FolderCreateDto {
                r#type: "PLAN".to_string(),
                name: folder_name.to_string(),
                start_date_local: "2027-03-01T00:00:00".to_string(),
                activity_types: vec!["Run".to_string()],
                workout_targets: vec!["PACE".to_string()],
                description: None,
                starting_ctl: None,
                starting_atl: None,
            },
        )
        .await
        .unwrap();
    assert_eq!(folder_name, folder.name);
    assert_eq!(1, recovered.applied());
    let recovery_requests = &server.fake().requests()[requests_before..];
    assert_eq!(
        vec!["POST", "GET"],
        recovery_requests
            .iter()
            .map(|request| request.method.as_str())
            .collect::<Vec<_>>()
    );
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(1, server.fake().landed_writes().len() - landed_before);
    assert_eq!(
        folder_name,
        server.fake().state().folders[SyntheticIntervals::COACH][&folder.id].name
    );
    server.fake().clear_scripts();

    let cloudflare_event = 6_002;
    let cloudflare = server.fake().script(
        Some("PUT"),
        &format!(
            "/athlete/{}/events/{cloudflare_event}",
            SyntheticIntervals::RUNNER
        ),
        0,
        1,
        Faults::land_then_cloudflare(),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let error = client
        .update_event(
            SyntheticIntervals::RUNNER,
            cloudflare_event,
            &EventUpdateDto {
                start_date_local: None,
                end_date_local: None,
                name: Some("Landed before HTML".to_string()),
                description: None,
                plan_folder_id: Some(SyntheticIntervals::PLAN_FOLDER),
                plan_workout_id: Some(5_002),
            },
        )
        .await
        .unwrap_err();
    assert_eq!(Some(524), error.status);
    assert_eq!(1, cloudflare.applied());
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(1, server.fake().landed_writes().len() - landed_before);
    assert_eq!(
        Some("Landed before HTML"),
        server
            .fake()
            .state()
            .event(SyntheticIntervals::RUNNER, cloudflare_event)
            .unwrap()
            .name
            .as_deref()
    );
    server.fake().clear_scripts();

    let unreadable = server.fake().script(
        Some("PUT"),
        &format!("/athlete/{}/workouts/5001", SyntheticIntervals::COACH),
        0,
        1,
        Faults::unreadable_body(),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let error = client
        .update_workout(
            SyntheticIntervals::COACH,
            5_001,
            &WorkoutUpdateDto {
                name: "Unreadable success".to_string(),
                description: None,
                day: None,
            },
        )
        .await
        .unwrap_err();
    assert_eq!(Some(200), error.status);
    assert!(error.message.contains("unreadable body"));
    assert_eq!(1, unreadable.applied());
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(1, server.fake().landed_writes().len() - landed_before);
    assert_eq!(
        Some("Unreadable success"),
        server.fake().state().workouts[SyntheticIntervals::COACH][&5_001]
            .name
            .as_deref()
    );
    server.fake().clear_scripts();

    let lost_delete = server.fake().script(
        Some("DELETE"),
        &format!("/athlete/{}/events/6005", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::land_then_disconnect_with("synthetic disconnect after delete"),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let error = client
        .delete_event(SyntheticIntervals::RUNNER, 6_005)
        .await
        .unwrap_err();
    assert_eq!(Some(404), error.status);
    assert_eq!(1, lost_delete.applied());
    assert_eq!(2, server.fake().writes().len() - writes_before);
    assert_eq!(1, server.fake().landed_writes().len() - landed_before);
    assert!(server
        .fake()
        .state()
        .event(SyntheticIntervals::RUNNER, 6_005)
        .is_none());
    let delete_exchanges = server
        .fake()
        .exchanges()
        .into_iter()
        .filter(|exchange| {
            exchange.request.method == "DELETE" && exchange.request.path.ends_with("/events/6005")
        })
        .collect::<Vec<_>>();
    assert_eq!(2, delete_exchanges.len());
    assert_eq!(
        Some("synthetic disconnect after delete"),
        delete_exchanges[0].failure.as_deref()
    );
    assert_eq!(Some(404), delete_exchanges[1].status);
    server.fake().clear_scripts();

    let dropped = server.fake().script(
        Some("POST"),
        &format!("/athlete/{}/workouts", SyntheticIntervals::COACH),
        0,
        1,
        Faults::drop_write(),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let dropped_workout = client
        .create_workout(
            SyntheticIntervals::COACH,
            &WorkoutCreateDto {
                folder_id: SyntheticIntervals::PLAN_FOLDER,
                r#type: "Run".to_string(),
                day: 21,
                name: "Dropped workout".to_string(),
                description: "- 1km Easy".to_string(),
            },
        )
        .await
        .unwrap();
    assert_eq!(1, dropped.applied());
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(landed_before, server.fake().landed_writes().len());
    assert!(!server.fake().state().workouts[SyntheticIntervals::COACH]
        .contains_key(&dropped_workout.id));
    assert!(client
        .get_workouts(SyntheticIntervals::COACH, SyntheticIntervals::PLAN_FOLDER)
        .await
        .unwrap()
        .iter()
        .all(|workout| workout.name.as_deref() != Some("Dropped workout")));
    server.fake().clear_scripts();

    let external = server.fake().script(
        Some("PUT"),
        &format!("/athlete/{}/events/6003", SyntheticIntervals::RUNNER),
        0,
        1,
        Faults::external_edit_after(|state| {
            state.edit_event(SyntheticIntervals::RUNNER, 6_003, |event| {
                let mut changed = event.clone();
                changed.name = Some("Theirs".to_string());
                changed
            });
        }),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let returned = client
        .update_event(
            SyntheticIntervals::RUNNER,
            6_003,
            &EventUpdateDto {
                start_date_local: None,
                end_date_local: None,
                name: Some("Mine".to_string()),
                description: None,
                plan_folder_id: Some(SyntheticIntervals::PLAN_FOLDER),
                plan_workout_id: Some(5_003),
            },
        )
        .await
        .unwrap();
    assert_eq!(Some("Mine"), returned.name.as_deref());
    assert_eq!(1, external.applied());
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(1, server.fake().landed_writes().len() - landed_before);
    assert_eq!(
        Some("Theirs"),
        server
            .fake()
            .state()
            .event(SyntheticIntervals::RUNNER, 6_003)
            .unwrap()
            .name
            .as_deref()
    );
    server.fake().clear_scripts();

    let document = client
        .get_folder_documents(SyntheticIntervals::COACH)
        .await
        .unwrap()
        .into_iter()
        .find(|document| document["id"].as_i64() == Some(SyntheticIntervals::PLAN_FOLDER))
        .unwrap();
    let state_before = server.fake().state();
    let full_folder = server.fake().script(
        Some("PUT"),
        &format!(
            "/athlete/{}/folders/{}",
            SyntheticIntervals::COACH,
            SyntheticIntervals::PLAN_FOLDER
        ),
        0,
        2,
        Faults::server_error(),
    );
    let writes_before = server.fake().writes().len();
    let landed_before = server.fake().landed_writes().len();
    let error = client
        .update_folder_document(
            SyntheticIntervals::COACH,
            SyntheticIntervals::PLAN_FOLDER,
            &document,
        )
        .await
        .unwrap_err();
    assert!(error.write_outcome_uncertain);
    assert_eq!(Some(503), error.status);
    assert_eq!(1, full_folder.applied());
    assert_eq!(1, server.fake().writes().len() - writes_before);
    assert_eq!(landed_before, server.fake().landed_writes().len());
    assert_eq!(state_before, server.fake().state());
    assert!(server.fake().unknown_write_fields().is_empty());
}

#[tokio::test]
async fn native_client_cancels_hanging_transport_attempts_and_records_each_timeout() {
    let server = LoopbackUpstream::start();
    let fake = server.fake().clone();
    let rule = fake.script(
        Some("GET"),
        &format!("/athlete/{}/sport-settings", SyntheticIntervals::RUNNER),
        0,
        5,
        Faults::hang(),
    );
    let client = timeout_client(&server);

    let error = client
        .get_sport_settings(SyntheticIntervals::RUNNER)
        .await
        .unwrap_err();
    assert!(error.message.contains("Timeout"));
    assert_eq!(5, rule.applied());

    drop(server);
    let exchanges = fake.exchanges();
    assert_eq!(5, exchanges.len());
    assert!(exchanges
        .iter()
        .all(|exchange| exchange.failure.as_deref() == Some("cancelled")));
}

fn workout_ids(workouts: &[runningcoach_data::dtos::WorkoutDto]) -> Vec<i64> {
    workouts.iter().map(|workout| workout.id).collect()
}
