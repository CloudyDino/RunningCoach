#![cfg(all(feature = "native-transport", not(target_arch = "wasm32")))]

use std::future::ready;

use runningcoach_data::intervals_auth::ApiCredentials;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::native_transport::{NativePlatform, NativeTransport};
use runningcoach_data::oauth_pkce::pkce_s256_challenge;
use runningcoach_data::transport_platform::oauth_encode;
use runningcoach_test_upstream::{
    LoopbackUpstream, SyntheticIntervals, APPROVE_PATH, AUTHORIZE_PATH,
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
