//! The versioned stored state: the app's own storage envelope, owned by the new app with no
//! Kotlin compatibility (slice 11 K1). Everything the app persists is one [`StoredState`] whose
//! `schemaVersion` says which build wrote it. A file from an older schema is migrated through the
//! ordered [`MIGRATIONS`] table; a file from a newer schema is refused, so an older build never
//! writes over state it cannot read. There is no byte-exact contract with anything the Kotlin app
//! stored: the reader is derived serde plus the semantic checks in [`StoredState::validate`], and a
//! record that does not decode — including one whose nested safety entries are malformed — is
//! [`StoreError::Corrupt`], never silently repaired.
//!
//! The API key is never part of the state (it lives in the app layer's secret store), and no field
//! of [`AppPreferences`] can hold one (pinned by the mirrored model test in `preference_records`).

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::preference_platform::is_valid_stored_date;
use crate::preference_records::{deletion_state, AcceptedDeviationRecord, AppPreferences};

/// The storage schema version this build reads and writes.
pub const CURRENT_SCHEMA: u32 = 1;

/// One schema migration: a stored tree at schema version `n`, to version `n + 1`.
pub type Migration = fn(Value) -> Result<Value, StoreError>;

/// The ordered migration table. [`MIGRATIONS`][i] migrates a tree at schema version `i` to `i + 1`;
/// it is empty for v1, the first schema the new app writes, so there is nothing to migrate from.
pub const MIGRATIONS: &[Migration] = &[];

/// Why stored state could not be read or written.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum StoreError {
    /// The state was written by a newer build than this one; an older build never writes over it.
    NewerSchema {
        /// The schema version the stored state holds.
        found: u32,
        /// The schema version this build supports.
        supported: u32,
    },
    /// The state is not valid stored state: it does not decode, holds an unknown field, is missing
    /// its schema version, or fails [`StoredState::validate`]. The message names the violation.
    Corrupt(String),
    /// The state does not encode: a non-finite float, which the stored records refuse as Kotlin's
    /// encoder does (see [`crate::finite`]).
    Encode(String),
}

impl std::fmt::Display for StoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NewerSchema { found, supported } => write!(
                f,
                "stored state is schema version {found}, but this build only supports up to {supported}"
            ),
            Self::Corrupt(message) => f.write_str(message),
            Self::Encode(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for StoreError {}

/// The app's persisted state: one schema version and the record it holds. Unknown top-level fields
/// are refused, so a state written by a different build is never read as this one's.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct StoredState<T> {
    #[serde(rename = "schemaVersion")]
    pub schema_version: u32,
    pub state: T,
}

impl StoredState<AppPreferences> {
    /// A fresh state at [`CURRENT_SCHEMA`].
    pub fn new(state: AppPreferences) -> Self {
        Self {
            schema_version: CURRENT_SCHEMA,
            state,
        }
    }

    /// Reads `text` as stored state: migrates an older schema through [`MIGRATIONS`], refuses a
    /// newer one with [`StoreError::NewerSchema`], and reports anything that does not decode as
    /// [`StoreError::Corrupt`]. It does not run [`StoredState::validate`]; the caller decides
    /// whether a loaded state must also satisfy the semantic checks.
    pub fn load(text: &str) -> Result<Self, StoreError> {
        Self::load_with(text, MIGRATIONS)
    }

    /// [`load`](Self::load) with an explicit migration table. The production table is
    /// [`MIGRATIONS`]; a test supplies its own to prove the migration hook runs.
    pub fn load_with(text: &str, migrations: &[Migration]) -> Result<Self, StoreError> {
        let tree: Value = serde_json::from_str(text).map_err(|error| {
            StoreError::Corrupt(format!("stored state does not parse: {error}"))
        })?;
        let found = tree
            .get("schemaVersion")
            .and_then(Value::as_u64)
            .and_then(|version| u32::try_from(version).ok())
            .ok_or_else(|| {
                StoreError::Corrupt("stored state holds no schema version".to_string())
            })?;
        if found > CURRENT_SCHEMA {
            return Err(StoreError::NewerSchema {
                found,
                supported: CURRENT_SCHEMA,
            });
        }
        let mut tree = tree;
        for version in found..CURRENT_SCHEMA {
            let migration = migrations.get(version as usize).ok_or_else(|| {
                StoreError::Corrupt(format!("no migration from schema version {version}"))
            })?;
            tree = migration(tree)?;
        }
        let state: Self = serde_json::from_value(tree).map_err(|error| {
            StoreError::Corrupt(format!("stored state does not decode: {error}"))
        })?;
        if state.schema_version != CURRENT_SCHEMA {
            return Err(StoreError::Corrupt(format!(
                "the migration left schema version {}, expected {CURRENT_SCHEMA}",
                state.schema_version
            )));
        }
        Ok(state)
    }

    /// Encodes the state: pretty-printed for the desktop preferences file, compact for the browser
    /// record. Fails with [`StoreError::Encode`] on a non-finite float.
    pub fn encode(&self, pretty: bool) -> Result<String, StoreError> {
        if pretty {
            serde_json::to_string_pretty(self)
                .map_err(|error| StoreError::Encode(error.to_string()))
        } else {
            serde_json::to_string(self).map_err(|error| StoreError::Encode(error.to_string()))
        }
    }

    /// Every semantic check a loaded state must satisfy, ported one-for-one from the browser
    /// codec's validation: the owner matches, every identity is present, every stored date reads as
    /// one, every date range is ordered, and every deletion holds a known state. A violation is
    /// [`StoreError::Corrupt`]. (Non-finite floats cannot reach here — JSON holds none, and the
    /// encoder refuses them — so they are an encode-side guarantee, not a check.)
    pub fn validate(&self, owner_id: &str) -> Result<(), StoreError> {
        let preferences = &self.state;
        check(
            !owner_id.trim().is_empty()
                && preferences.owner_athlete_id.as_deref() == Some(owner_id),
            "stored preferences owner does not match",
        )?;
        for (athlete_id, settings) in &preferences.athletes {
            check(
                !athlete_id.trim().is_empty(),
                "stored athlete identity is invalid",
            )?;
            let ids: Vec<Option<&str>> = settings
                .away_periods
                .iter()
                .map(|period| period.id.as_deref())
                .collect();
            let distinct: std::collections::HashSet<&Option<&str>> = ids.iter().collect();
            check(
                ids.iter()
                    .all(|id| id.is_some_and(|id| !id.trim().is_empty()))
                    && distinct.len() == ids.len(),
                "stored away-period identifiers are invalid",
            )?;
            check(
                settings
                    .away_periods
                    .iter()
                    .all(|period| valid_range(&period.first, &period.last)),
                "stored away-period dates are invalid",
            )?;
            check(
                settings
                    .manual_race_results
                    .iter()
                    .all(|race| is_valid_stored_date(&race.date)),
                "stored race-result date is invalid",
            )?;
            check(
                settings.injury_reports.iter().all(|report| {
                    is_valid_stored_date(&report.start_date)
                        && report
                            .resolved_on
                            .as_deref()
                            .is_none_or(is_valid_stored_date)
                }),
                "stored injury-report date is invalid",
            )?;
        }
        for (key, plan) in &preferences.plans {
            check(
                *key == plan.folder_id.to_string()
                    && plan.owner_id == owner_id
                    && !plan.athlete_id.trim().is_empty(),
                "stored plan identity is invalid",
            )?;
            check(
                plan.moved_events
                    .values()
                    .all(|moved| !moved.athlete_id.trim().is_empty()),
                "moved event has no athlete",
            )?;
            check(
                plan.moved_workouts
                    .values()
                    .all(|date| is_valid_stored_date(date)),
                "moved workout has an invalid date",
            )?;
            check(
                plan.accepted_deviations.iter().all(valid_deviation),
                "accepted deviation is invalid",
            )?;
            check(
                [&plan.race_date, &plan.requested_start_date, &plan.built_on]
                    .into_iter()
                    .flatten()
                    .all(|date| is_valid_stored_date(date)),
                "stored plan date is invalid",
            )?;
            check(
                plan.browser_history_started_on
                    .as_deref()
                    .is_none_or(is_valid_stored_date),
                "stored history start date is invalid",
            )?;
            check(
                plan.stretches
                    .iter()
                    .all(|stretch| valid_range(&stretch.first, &stretch.last)),
                "stored plan stretch is invalid",
            )?;
            check(
                plan.run_caps
                    .as_ref()
                    .is_none_or(|caps| caps.keys().all(|date| is_valid_stored_date(date))),
                "stored plan run-cap date is invalid",
            )?;
            check(
                plan.realigned_layoff
                    .as_ref()
                    .is_none_or(|range| valid_range(&range.first, &range.last)),
                "stored realignment dates are invalid",
            )?;
            check(
                plan.goal_before_layoff.as_ref().is_none_or(|goal| {
                    valid_range(
                        &goal.layoff_start,
                        goal.layoff_last.as_deref().unwrap_or(&goal.layoff_start),
                    )
                }),
                "stored goal layoff dates are invalid",
            )?;
            check(
                plan.deleted_workouts.values().all(|deleted| {
                    !deleted.athlete_id.trim().is_empty()
                        && is_valid_stored_date(&deleted.date)
                        && deletion_state::ALL.contains(&deleted.state.as_str())
                        && deleted.accepted.iter().all(valid_deviation)
                }),
                "deleted workout is invalid",
            )?;
        }
        Ok(())
    }
}

fn check(condition: bool, message: &'static str) -> Result<(), StoreError> {
    if condition {
        Ok(())
    } else {
        Err(StoreError::Corrupt(message.to_string()))
    }
}

fn valid_deviation(deviation: &AcceptedDeviationRecord) -> bool {
    is_valid_stored_date(&deviation.date)
        && deviation
            .week_monday
            .as_deref()
            .is_none_or(is_valid_stored_date)
        && deviation
            .targets
            .values()
            .all(|date| is_valid_stored_date(date))
}

fn valid_range(first: &str, last: &str) -> bool {
    is_valid_stored_date(first) && is_valid_stored_date(last) && date_key(first) <= date_key(last)
}

/// A stored date's (year, month, day), for ordering dates whose year may be signed or longer
/// than four digits, as `LocalDate` compares them.
fn date_key(date: &str) -> Option<(i64, u32, u32)> {
    let (year, rest) = date.split_at(date.len().checked_sub(6)?);
    let month = rest.get(1..3)?.parse().ok()?;
    let day = rest.get(4..6)?.parse().ok()?;
    Some((year.trim_start_matches('+').parse().ok()?, month, day))
}
