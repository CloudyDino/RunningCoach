//! Slice 07's Settings intent over 00's scoped preference service.

use std::sync::Arc;

use runningcoach_data::preferences_access::{PreferenceResources, SharedPreferencesTransform};
use runningcoach_data::reservation::ResourceSet;
use serde::{Deserialize, Serialize};

use crate::app_session::AppSession;
use crate::connected_session::ReadStatus;
use crate::preferences_services::PreferencesException;

pub const CEILING_UNAVAILABLE_REASON: &str =
    "Volume ceiling writes are unavailable until plan write enablement completes.";

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DisplayPreferencePatch {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub units: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub form: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub enum CeilingUnit {
    Metres,
    Seconds,
}

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CeilingEdit {
    pub amount: Option<f64>,
    pub unit: CeilingUnit,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DisplaySnapshotV1 {
    pub units: String,
    pub theme: String,
    pub form_display: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EffectiveFormV1 {
    pub percent: Option<bool>,
    pub source: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CeilingSnapshotV1 {
    pub amount_meters: Option<f64>,
    pub amount_seconds: Option<f64>,
    pub editable: bool,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SettingsSnapshotV1 {
    pub display: DisplaySnapshotV1,
    pub effective_form: EffectiveFormV1,
    pub ceiling: CeilingSnapshotV1,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettingsCommandErrorV1 {
    pub code: String,
    pub message: String,
}

impl SettingsCommandErrorV1 {
    pub fn unavailable() -> Self {
        Self {
            code: "UNAVAILABLE".to_string(),
            message: CEILING_UNAVAILABLE_REASON.to_string(),
        }
    }

    fn invalid(message: impl Into<String>) -> Self {
        Self {
            code: "INVALID_INPUT".to_string(),
            message: message.into(),
        }
    }

    fn preferences(error: PreferencesException) -> Self {
        Self {
            code: if error.missing { "MISSING" } else { "STORAGE" }.to_string(),
            message: error.to_string(),
        }
    }
}

impl std::fmt::Display for SettingsCommandErrorV1 {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for SettingsCommandErrorV1 {}

pub async fn read(session: &AppSession) -> Result<SettingsSnapshotV1, SettingsCommandErrorV1> {
    let resources = ResourceSet::new([
        PreferenceResources::DISPLAY,
        PreferenceResources::athlete(&session.reads.selected_athlete_id()),
    ]);
    let preferences = session
        .preferences()
        .read(&resources)
        .await
        .map_err(SettingsCommandErrorV1::preferences)?;
    snapshot(session, preferences).await
}

pub async fn set_preferences(
    session: &AppSession,
    patch: DisplayPreferencePatch,
) -> Result<SettingsSnapshotV1, SettingsCommandErrorV1> {
    validate_patch(&patch)?;
    let transform: SharedPreferencesTransform = Arc::new(move |mut preferences| {
        if let Some(units) = patch.units.as_deref() {
            preferences.display.units = Some(canonical_units(units).to_string());
        }
        if let Some(theme) = patch.theme.as_deref() {
            preferences.display.theme = canonical_theme(theme).to_string();
        }
        if let Some(form) = patch.form.as_deref() {
            preferences.display.form_display = canonical_form(form).to_string();
        }
        preferences
    });
    session
        .preferences()
        .patch(&display_patch_resources(), transform)
        .await
        .map_err(SettingsCommandErrorV1::preferences)?;
    read(session).await
}

fn display_patch_resources() -> ResourceSet {
    ResourceSet::new([PreferenceResources::DISPLAY])
}

pub async fn snapshot(
    session: &AppSession,
    preferences: runningcoach_data::preference_records::AppPreferences,
) -> Result<SettingsSnapshotV1, SettingsCommandErrorV1> {
    let settings = preferences.settings(&session.reads.selected_athlete_id());
    let owner_profile = session.owner_profile().await;
    let (percent, source) = match owner_profile.form_as_percent {
        ReadStatus::Value(value) => (Some(value), "owner-profile"),
        ReadStatus::Missing => (None, "missing"),
        ReadStatus::Error(_) => (None, "error"),
    };
    Ok(SettingsSnapshotV1 {
        display: DisplaySnapshotV1 {
            units: display_units(&preferences.display.units),
            theme: display_theme(&preferences.display.theme),
            form_display: display_form(&preferences.display.form_display),
        },
        effective_form: EffectiveFormV1 {
            percent: effective_form(&preferences.display.form_display, percent),
            source: source.to_string(),
        },
        ceiling: CeilingSnapshotV1 {
            amount_meters: settings.volume_ceiling_meters,
            amount_seconds: settings.volume_ceiling_seconds,
            editable: false,
            reason: CEILING_UNAVAILABLE_REASON.to_string(),
        },
    })
}

fn validate_patch(patch: &DisplayPreferencePatch) -> Result<(), SettingsCommandErrorV1> {
    if patch.units.is_none() && patch.theme.is_none() && patch.form.is_none() {
        return Err(SettingsCommandErrorV1::invalid(
            "Choose at least one display preference.",
        ));
    }
    if patch
        .units
        .as_deref()
        .is_some_and(|value| !["Miles", "Kilometres"].contains(&value))
    {
        return Err(SettingsCommandErrorV1::invalid("The units are invalid."));
    }
    if patch
        .theme
        .as_deref()
        .is_some_and(|value| !["Match system", "Light", "Dark"].contains(&value))
    {
        return Err(SettingsCommandErrorV1::invalid("The theme is invalid."));
    }
    if patch.form.as_deref().is_some_and(|value| {
        !["Follow intervals.icu", "Percent of fitness", "Absolute"].contains(&value)
    }) {
        return Err(SettingsCommandErrorV1::invalid(
            "The Form display is invalid.",
        ));
    }
    Ok(())
}

fn canonical_units(value: &str) -> &'static str {
    if value == "Kilometres" {
        "KILOMETRES"
    } else {
        "MILES"
    }
}

fn canonical_theme(value: &str) -> &'static str {
    match value {
        "Light" => "LIGHT",
        "Dark" => "DARK",
        _ => "SYSTEM",
    }
}

fn canonical_form(value: &str) -> &'static str {
    match value {
        "Percent of fitness" => "PERCENT_OF_FITNESS",
        "Absolute" => "ABSOLUTE",
        _ => "FOLLOW_INTERVALS",
    }
}

fn display_units(value: &Option<String>) -> String {
    match value.as_deref() {
        Some("KILOMETRES") => "Kilometres".to_string(),
        _ => "Miles".to_string(),
    }
}

fn display_theme(value: &str) -> String {
    match value {
        "LIGHT" => "Light",
        "DARK" => "Dark",
        _ => "Match system",
    }
    .to_string()
}

fn display_form(value: &str) -> String {
    match value {
        "PERCENT_OF_FITNESS" => "Percent of fitness",
        "ABSOLUTE" => "Absolute",
        _ => "Follow intervals.icu",
    }
    .to_string()
}

fn effective_form(value: &str, owner_percent: Option<bool>) -> Option<bool> {
    match value {
        "PERCENT_OF_FITNESS" => Some(true),
        "ABSOLUTE" => Some(false),
        _ => owner_percent,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn patches_accept_only_known_display_choices() {
        let valid = DisplayPreferencePatch {
            units: Some("Kilometres".to_string()),
            theme: Some("Dark".to_string()),
            form: Some("Absolute".to_string()),
        };
        assert!(validate_patch(&valid).is_ok());
        assert!(validate_patch(&DisplayPreferencePatch {
            units: Some("Metres".to_string()),
            ..Default::default()
        })
        .is_err());
        assert!(validate_patch(&DisplayPreferencePatch::default()).is_err());
    }

    #[test]
    fn display_patches_reserve_only_the_display_partition() {
        assert_eq!(
            ResourceSet::new([PreferenceResources::DISPLAY]),
            display_patch_resources()
        );
    }

    #[test]
    fn unknown_stored_values_fall_back_to_the_kotlin_defaults() {
        assert_eq!("Miles", display_units(&Some("unknown".to_string())));
        assert_eq!("Match system", display_theme("unknown"));
        assert_eq!("Follow intervals.icu", display_form("unknown"));
    }

    #[test]
    fn the_display_override_wins_over_the_owner_profile() {
        assert_eq!(
            Some(true),
            effective_form("PERCENT_OF_FITNESS", Some(false))
        );
        assert_eq!(Some(false), effective_form("ABSOLUTE", Some(true)));
        assert_eq!(Some(true), effective_form("FOLLOW_INTERVALS", Some(true)));
        assert_eq!(None, effective_form("FOLLOW_INTERVALS", None));
    }
}
