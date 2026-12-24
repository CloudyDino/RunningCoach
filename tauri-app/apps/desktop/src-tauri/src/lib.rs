//! Tauri 2 shell for the RunningCoach migration (issue #22).
//!
//! The UI is deliberately minimal for now — the priority is feature and behavior parity of the domain, which lives
//! in `crates/domain`. These commands are a narrow, honest slice of it so the app does something real while the
//! frontend grows: VDOT from a race, the pace zones one VDOT implies, decimal/pace/duration presentation, the race
//! distance band, and plan-week counting. More commands land as the generator and rules engine are ported.

use runningcoach_app::availability_service::{
    CheckedSpanRowRef, SpanEditorTarget, SpanEditorTicket, SpanSaveOperation, SpanWriteResultV1,
};
use runningcoach_app::calendar_edit_gate::{
    CalendarChooseMethodRequestV1, CalendarEditCapabilityV1, CalendarPrepareEditRequestV1,
};
use runningcoach_app::calendar_holder::{
    CalendarCommandErrorV1, CalendarSelectEntryRequestV1, CalendarSelectFolderRequestV1,
    CalendarShowMonthRequestV1,
};
use runningcoach_app::calendar_state::CalendarStateRevisionV1;
use runningcoach_data::desktop_preferences_access::{
    DesktopCredentialPorts, DesktopPreferencesAccess,
};
use runningcoach_data::secret_store::KeyringSecretStore;
use runningcoach_domain::{
    calendar_math, decimal_format, distance_band, race_evaluation, time_format, workout_model,
};
use serde::Serialize;
use std::fmt;
use tauri::{Emitter, Manager};

mod desktop_oauth;
#[cfg(test)]
mod registered_commands;
pub mod runtime;

use runtime::{
    ApplicationRuntime, CommandErrorV1, RecoverRequestV1, RecoveryActionV1, RecoveryReceiptV1,
    SessionSnapshotV1, SESSION_STATE_EVENT,
};

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PaceBandDto {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
    pub fast_display: String,
    pub slow_display: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PaceZonesDto {
    pub vdot: f64,
    pub e: PaceBandDto,
    pub m: PaceBandDto,
    pub t: PaceBandDto,
    pub i: PaceBandDto,
    pub r: PaceBandDto,
    pub rest: PaceBandDto,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct CommandError {
    pub code: &'static str,
    pub message: String,
}

impl CommandError {
    fn invalid_input(message: impl Into<String>) -> Self {
        Self {
            code: "INVALID_INPUT",
            message: message.into(),
        }
    }
}

impl fmt::Display for CommandError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for CommandError {}

fn evaluated_band(b: race_evaluation::PaceBandEvaluation) -> PaceBandDto {
    PaceBandDto {
        fast_sec_per_mi: b.fast_sec_per_mi,
        slow_sec_per_mi: b.slow_sec_per_mi,
        fast_display: b.fast_display,
        slow_display: b.slow_display,
    }
}

/// VDOT implied by covering `distance_m` in `time_sec`.
#[tauri::command]
fn vdot_from_race(distance_m: f64, time_sec: f64) -> Result<f64, CommandError> {
    race_evaluation::evaluate(distance_m, time_sec)
        .map(|evaluation| evaluation.vdot)
        .map_err(|error| CommandError::invalid_input(error.to_string()))
}

/// The pace bands one VDOT implies.
#[tauri::command]
fn pace_zones(vdot: f64) -> Result<PaceZonesDto, CommandError> {
    let z = race_evaluation::zones(vdot)
        .map_err(|error| CommandError::invalid_input(error.to_string()))?;
    Ok(PaceZonesDto {
        vdot,
        e: evaluated_band(z.e),
        m: evaluated_band(z.m),
        t: evaluated_band(z.t),
        i: evaluated_band(z.i),
        r: evaluated_band(z.r),
        rest: evaluated_band(z.rest),
    })
}

/// `value` rounded half-up to at most two decimal places, without trailing zeros.
#[tauri::command]
fn format_decimal(value: f64) -> Result<String, String> {
    decimal_format::format_decimal(value).map_err(|e| e.to_string())
}

/// `metres` in `unit` ("mi" or "km") as a title states a run's distance.
#[tauri::command]
fn distance_figure(metres: f64, unit: String) -> Result<String, String> {
    let unit = match unit.as_str() {
        "mi" => workout_model::DistanceUnit::MI,
        "km" => workout_model::DistanceUnit::KM,
        other => return Err(format!("unknown unit '{other}'")),
    };
    decimal_format::distance_figure(metres, unit).map_err(|e| e.to_string())
}

/// The standard race distance band a race of `distance_m` metres is read as.
#[tauri::command]
fn race_distance_band(distance_m: f64) -> String {
    format!("{:?}", distance_band::DistanceBand::of(distance_m))
}

/// Weeks from the Monday on or before `start` through `race`'s week, inclusive; dates as `YYYY-MM-DD`.
#[tauri::command]
fn plan_weeks(start: String, race: String) -> Result<i32, String> {
    let parse =
        |s: &str| chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").map_err(|e| e.to_string());
    let start = parse(&start)?;
    let race = parse(&race)?;
    Ok(calendar_math::plan_weeks(start, race))
}

/// `m:ss` for a pace in seconds per mile, rounded half-up to whole seconds.
#[tauri::command]
fn format_pace(sec_per_mi: f64) -> String {
    time_format::format_pace(sec_per_mi)
}

/// A whole number of seconds as a duration: `h:mm:ss` from an hour up, else `m:ss`.
#[tauri::command]
fn format_duration(total_sec: i64) -> String {
    time_format::format_duration(total_sec)
}

/// The sanitized state of the current connection, including a monotonic snapshot revision.
#[tauri::command]
fn session_snapshot(
    runtime: tauri::State<'_, ApplicationRuntime>,
) -> Result<SessionSnapshotV1, CommandErrorV1> {
    Ok(runtime.snapshot())
}

#[tauri::command]
async fn calendar_refresh(
    runtime: tauri::State<'_, ApplicationRuntime>,
) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
    runtime.calendar_refresh().await
}

#[tauri::command]
async fn dashboard_refresh(
    runtime: tauri::State<'_, ApplicationRuntime>,
) -> Result<(), CommandErrorV1> {
    runtime.dashboard_refresh().await
}

#[tauri::command(rename_all = "camelCase")]
async fn calendar_show_month(
    runtime: tauri::State<'_, ApplicationRuntime>,
    month: String,
) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
    runtime
        .calendar_show_month(CalendarShowMonthRequestV1 { month })
        .await
}

#[tauri::command(rename_all = "camelCase")]
async fn calendar_select_folder(
    runtime: tauri::State<'_, ApplicationRuntime>,
    folder_id: Option<String>,
) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
    runtime
        .calendar_select_folder(CalendarSelectFolderRequestV1 { folder_id })
        .await
}

#[tauri::command(rename_all = "camelCase")]
async fn calendar_select_entry(
    runtime: tauri::State<'_, ApplicationRuntime>,
    key: Option<String>,
) -> Result<CalendarStateRevisionV1, CalendarCommandErrorV1> {
    runtime
        .calendar_select_entry(CalendarSelectEntryRequestV1 { key })
        .await
}

#[tauri::command(rename_all = "camelCase")]
async fn calendar_prepare_edit(
    runtime: tauri::State<'_, ApplicationRuntime>,
    entry_key: String,
    revision: u64,
) -> Result<CalendarEditCapabilityV1, CalendarCommandErrorV1> {
    runtime
        .calendar_prepare_edit(CalendarPrepareEditRequestV1 {
            entry_key,
            revision,
        })
        .await
}

#[tauri::command(rename_all = "camelCase")]
fn calendar_choose_method(
    runtime: tauri::State<'_, ApplicationRuntime>,
    reference: String,
    revision: u64,
    method: String,
) -> Result<CalendarEditCapabilityV1, CalendarCommandErrorV1> {
    runtime.calendar_choose_method(CalendarChooseMethodRequestV1 {
        reference,
        revision,
        method,
    })
}

/// Resolve a stored pending operation server-side, then dispatch its registered recovery handler.
#[tauri::command(rename_all = "camelCase")]
async fn recover(
    runtime: tauri::State<'_, ApplicationRuntime>,
    pending_id: String,
    action: RecoveryActionV1,
    attestation: Option<runtime::RecoveryAttestationV1>,
) -> Result<RecoveryReceiptV1, CommandErrorV1> {
    runtime
        .recover(RecoverRequestV1 {
            pending_id,
            action,
            attestation,
        })
        .await
}

#[tauri::command(rename_all = "camelCase")]
async fn availability_open_span_editor(
    _target: SpanEditorTarget,
) -> Result<SpanEditorTicket, CommandErrorV1> {
    Err(CommandErrorV1::unavailable())
}

#[tauri::command(rename_all = "camelCase")]
async fn availability_save_span(
    _operation: SpanSaveOperation,
) -> Result<SpanWriteResultV1, CommandErrorV1> {
    Err(CommandErrorV1::unavailable())
}

#[tauri::command(rename_all = "camelCase")]
async fn availability_delete_span(
    _checked_row_ref: CheckedSpanRowRef,
) -> Result<SpanWriteResultV1, CommandErrorV1> {
    Err(CommandErrorV1::unavailable())
}

#[tauri::command(rename_all = "camelCase")]
async fn availability_resolve_span(
    _checked_row_ref: CheckedSpanRowRef,
    _end: chrono::NaiveDate,
) -> Result<SpanWriteResultV1, CommandErrorV1> {
    Err(CommandErrorV1::unavailable())
}

/// Validate and persist an API-key connection, then publish its F3 session graph.
#[tauri::command(rename_all = "camelCase")]
async fn auth_connect_key(
    runtime: tauri::State<'_, ApplicationRuntime>,
    owner_id: String,
    key: String,
) -> Result<(), CommandErrorV1> {
    runtime.auth_connect_key(owner_id, key).await
}

#[tauri::command(rename_all = "camelCase")]
async fn auth_oauth_start(
    runtime: tauri::State<'_, ApplicationRuntime>,
    attempt_id: String,
) -> Result<(), CommandErrorV1> {
    runtime.auth_oauth_start(attempt_id).await
}

#[tauri::command(rename_all = "camelCase")]
async fn auth_oauth_cancel(
    runtime: tauri::State<'_, ApplicationRuntime>,
    attempt_id: String,
) -> Result<(), CommandErrorV1> {
    runtime.auth_oauth_cancel(attempt_id)
}

/// Remove the stored API-key credential and close/drain the active graph.
#[tauri::command(rename_all = "camelCase")]
async fn auth_logout(
    runtime: tauri::State<'_, ApplicationRuntime>,
    clear_local_data: bool,
) -> Result<(), CommandErrorV1> {
    runtime.auth_logout(clear_local_data).await
}

/// Verify, persist, and switch to a replacement API key without retaining the old graph.
#[tauri::command(rename_all = "camelCase")]
async fn auth_replace_key(
    runtime: tauri::State<'_, ApplicationRuntime>,
    key: String,
) -> Result<(), CommandErrorV1> {
    runtime.auth_replace_key(key).await
}

#[tauri::command(rename_all = "camelCase")]
async fn settings_snapshot(
    runtime: tauri::State<'_, ApplicationRuntime>,
) -> Result<runningcoach_app::settings_holder::SettingsSnapshotV1, CommandErrorV1> {
    runtime.settings_snapshot().await
}

#[tauri::command(rename_all = "camelCase")]
async fn settings_set_preferences(
    runtime: tauri::State<'_, ApplicationRuntime>,
    patch: runningcoach_app::settings_holder::DisplayPreferencePatch,
) -> Result<runningcoach_app::settings_holder::SettingsSnapshotV1, CommandErrorV1> {
    runtime.settings_set_preferences(patch).await
}

#[tauri::command(rename_all = "camelCase")]
async fn settings_set_ceiling(
    runtime: tauri::State<'_, ApplicationRuntime>,
    edit: runningcoach_app::settings_holder::CeilingEdit,
) -> Result<runningcoach_app::settings_holder::SettingsSnapshotV1, CommandErrorV1> {
    runtime.settings_set_ceiling(edit)
}

fn application_context<R: tauri::Runtime>() -> tauri::Context<R> {
    tauri::generate_context!()
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            // Tauri resolves this from the desktop bundle identifier
            // (`com.cloudydino.runningcoach`) in Rust; no frontend path is accepted.
            let config_dir = app.path().app_config_dir()?;
            let ports = DesktopCredentialPorts::new(
                DesktopPreferencesAccess::from_app_config_dir(config_dir),
                KeyringSecretStore::new(),
            );
            let transport = runningcoach_data::native_transport::NativeTransport::new();
            let runtime =
                tauri::async_runtime::block_on(ApplicationRuntime::from_desktop(ports, transport));
            runtime.install_publisher({
                let app = app.handle().clone();
                move |snapshot| {
                    let _ = app.emit_to("main", SESSION_STATE_EVENT, snapshot);
                }
            });
            app.manage(runtime);
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            vdot_from_race,
            pace_zones,
            format_decimal,
            distance_figure,
            race_distance_band,
            plan_weeks,
            format_pace,
            format_duration,
            session_snapshot,
            calendar_refresh,
            dashboard_refresh,
            calendar_show_month,
            calendar_select_folder,
            calendar_select_entry,
            calendar_prepare_edit,
            calendar_choose_method,
            recover,
            availability_open_span_editor,
            availability_save_span,
            availability_delete_span,
            availability_resolve_span,
            auth_connect_key,
            auth_oauth_start,
            auth_oauth_cancel,
            auth_logout,
            auth_replace_key,
            settings_snapshot,
            settings_set_preferences,
            settings_set_ceiling,
        ])
        .run(application_context())
        .expect("error while running tauri application");
}

#[cfg(test)]
mod tests {
    use serde_json::{json, Value};

    use super::*;

    #[test]
    fn vdot_command_rejects_non_positive_or_non_finite_inputs() {
        for (distance, time) in [
            (0.0, 1.0),
            (-1.0, 1.0),
            (1.0, 0.0),
            (1.0, f64::NAN),
            (1.0, 1.0),
        ] {
            let error = vdot_from_race(distance, time).expect_err("invalid input");
            assert_eq!(error.code, "INVALID_INPUT");
        }
    }

    #[test]
    fn pace_command_rejects_implausible_vdot() {
        for input in [f64::NEG_INFINITY, 9.99, 100.01, f64::INFINITY, f64::NAN] {
            let error = pace_zones(input).expect_err("implausible VDOT");
            assert_eq!(error.code, "INVALID_INPUT");
        }
    }

    #[test]
    fn pace_dto_uses_domain_rollover_formatting() {
        let dto = race_evaluation::zones(40.0).expect("valid VDOT");
        assert!(!dto.e.fast_display.ends_with(":60"));
        assert!(!dto.e.slow_display.ends_with(":60"));
    }

    #[test]
    fn availability_mutations_stay_unavailable_after_edit_capability_wiring() {
        let error = tauri::async_runtime::block_on(availability_open_span_editor(
            runningcoach_app::availability_service::SpanEditorTarget::New {
                category: runningcoach_data::dtos::AvailabilityCategory::Holiday,
                first: chrono::NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
                last: chrono::NaiveDate::from_ymd_opt(2026, 12, 21).unwrap(),
            },
        ))
        .expect_err("batch A keeps the production route disabled");
        assert_eq!("UNAVAILABLE", error.code);
    }

    #[test]
    fn registered_commands_build_permissions_and_main_capability_stay_aligned() {
        let handler_source = include_str!("lib.rs");
        let build_source = include_str!("../build.rs");
        assert!(build_source
            .contains("tauri_build::AppManifest::new().commands(registered_commands::COMMANDS)"));
        let capability: Value =
            serde_json::from_str(include_str!("../capabilities/main.json")).unwrap();
        let config: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
        let manifest: Value =
            serde_json::from_str(include_str!("../gen/schemas/acl-manifests.json")).unwrap();
        let permissions = manifest["__app-acl__"]["permissions"].as_object().unwrap();

        assert_eq!(json!(["main"]), capability["windows"]);
        assert!(capability.get("remote").is_none());
        assert_eq!(json!(["main"]), config["app"]["security"]["capabilities"]);
        assert_eq!(json!("main"), config["app"]["windows"][0]["label"]);
        let capability_permissions = capability["permissions"].as_array().unwrap();
        for command in registered_commands::COMMANDS {
            assert!(
                handler_source.contains(&format!("{command},")),
                "{command} is not registered with generate_handler"
            );
            let permission = format!("allow-{}", command.replace('_', "-"));
            assert!(
                capability_permissions.contains(&json!(permission)),
                "{command} is not explicitly allowed for the main window"
            );
            assert_eq!(
                json!([command]),
                permissions[&permission]["commands"]["allow"]
            );
        }
        assert!(capability_permissions.contains(&json!("core:event:allow-listen")));
        assert!(capability_permissions.contains(&json!("core:event:allow-unlisten")));
        assert!(!capability_permissions.contains(&json!("core:event:allow-emit")));
        assert!(!capability_permissions.contains(&json!("core:event:allow-emit-to")));
    }

    #[test]
    fn acl_denies_the_session_snapshot_to_an_unprivileged_window() {
        let app = tauri::test::mock_builder()
            .manage(ApplicationRuntime::disconnected())
            .invoke_handler(tauri::generate_handler![
                session_snapshot,
                calendar_refresh,
                dashboard_refresh,
                calendar_show_month,
                calendar_select_folder,
                calendar_select_entry,
                calendar_prepare_edit,
                calendar_choose_method,
                recover,
                availability_open_span_editor,
                availability_save_span,
                availability_delete_span,
                availability_resolve_span,
                auth_connect_key,
                auth_oauth_start,
                auth_oauth_cancel,
                auth_logout,
                auth_replace_key,
                settings_snapshot,
                settings_set_preferences,
                settings_set_ceiling
            ])
            .build(application_context())
            .expect("test app");
        let main = tauri::WebviewWindowBuilder::new(&app, "main", Default::default())
            .build()
            .unwrap();
        let unprivileged =
            tauri::WebviewWindowBuilder::new(&app, "unprivileged", Default::default())
                .build()
                .unwrap();
        let invoke = |cmd: &str| tauri::webview::InvokeRequest {
            cmd: cmd.into(),
            callback: tauri::ipc::CallbackFn(0),
            error: tauri::ipc::CallbackFn(1),
            url: "tauri://localhost".parse().unwrap(),
            body: tauri::ipc::InvokeBody::default(),
            headers: Default::default(),
            invoke_key: tauri::test::INVOKE_KEY.to_string(),
        };

        let allowed = tauri::test::get_ipc_response(&main, invoke("session_snapshot"))
            .expect("main may snapshot");
        assert_eq!(
            "disconnected",
            allowed.deserialize::<Value>().unwrap()["availability"]
        );
        let denied = tauri::test::get_ipc_response(&unprivileged, invoke("session_snapshot"))
            .expect_err("an unprivileged window must be denied");
        let message = denied.to_string();
        assert!(
            message.contains("not allowed") || message.contains("denied"),
            "unexpected ACL response: {message}"
        );
        for command in [
            "calendar_refresh",
            "dashboard_refresh",
            "calendar_show_month",
            "calendar_select_folder",
            "calendar_select_entry",
            "calendar_prepare_edit",
            "calendar_choose_method",
            "auth_connect_key",
            "auth_oauth_start",
            "auth_oauth_cancel",
            "auth_logout",
            "auth_replace_key",
        ] {
            let denied = tauri::test::get_ipc_response(&unprivileged, invoke(command))
                .expect_err("an unprivileged window must be denied app commands");
            let message = denied.to_string();
            assert!(
                message.contains("not allowed") || message.contains("denied"),
                "unexpected ACL response for {command}: {message}"
            );
        }
    }
}
