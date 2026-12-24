//! The RunningCoach app layer (issue #22, batch 38): the pure mappings that turn intervals.icu
//! DTOs and stored preference records into the plain domain types the rules, classifier and
//! verifier read.
//!
//! Every module mirrors one Kotlin file under `app/src/commonMain/kotlin/com/runningcoach/app/`
//! with `#[cfg(test)]` tests mirroring the Kotlin `commonTest` / JVM cases. The Kotlin app stays
//! the behavioural oracle. The Kotlin `object` mappings become free functions in their modules
//! (the existing precedent: `WorkoutEncoder`, `TitleDeriver`); `dto_mapping` is the public facade
//! and the rest are `pub(crate)`, as the Kotlin `internal` mappings are.
//!
//! Where a Kotlin mapping `throw`s (a bad date parse, `PlanType.valueOf`, `requireNotNull` on a
//! workout's `folder_id`), the Rust mirror returns `Result<_, MappingError>` — the same
//! "throwing becomes `Result`" precedent `WorkoutEncoder` and `TitleDeriver` set. The three Kotlin
//! `assertFailsWith<IllegalArgumentException>` cases mirror as `is_err()` assertions with the
//! identical inputs.
//!
//! The enum↔wire-name and weekday-number↔wire-name conversions the records need live in `names`
//! (a Rust-only support module, like `crates/data`'s `encoding`): the Kotlin
//! enums provide `.name`/`valueOf` themselves, the ported domain enums do not, and the verified
//! domain is not modified to grow them. See `docs/DECISIONS.md` (batch 38).

pub mod dto_mapping;

// Batch 39: the pure app helpers. Kotlin declares these `internal` (visible across its one app
// module); in this multi-crate layout the Tauri command surface and the web export consume the app
// crate from other crates, so they are `pub` here — the faithful mapping of "the app layer's API"
// — and `pub(crate)` would be dead code until the tier-2 services land. See DECISIONS batch 39.
pub mod accept_result;
pub mod analysed_folder;
pub mod analysis_service;
pub mod analysis_session;
pub mod app_events;
pub mod app_session;
pub mod athlete_clock;
pub mod athlete_reads;
pub mod athlete_selection;
pub mod availability_probe;
pub mod availability_service;
pub mod calendar_agenda;
pub mod calendar_edit_gate;
pub mod calendar_holder;
pub mod calendar_month;
pub mod calendar_session;
pub mod calendar_state;
pub mod connected_session;
pub mod dashboard_figures;
pub mod dashboard_holder;
pub mod encoded_steps;
pub mod folder_to_write;
pub mod generator;
pub mod history_analysis;
pub mod moved_events;
pub mod plan_record_analysis;
pub mod plan_write_matching;
pub mod plan_write_recovery;
pub mod plan_write_session;
pub mod plan_writer;
pub mod preference_read_resources;
pub mod preferences_services;
pub mod replace_token;
pub mod selected_athlete_session;
pub mod session_graph;
pub mod settings_holder;
pub mod shared_plan_read;
pub mod sign_in_holder;
pub mod span_editor_holder;
pub mod suggestion_text;
pub mod suggestions_summary;
pub mod time_off_holder;
pub mod verification_runner;
pub mod write_coordinator;
pub mod write_failure_classification;
pub mod write_failures;
pub mod write_reservations;
pub mod written_object;

mod activity_mapping;
mod athlete_mapping;
mod calendar_mapping;
mod deviation_mapping;
mod generated_plan_record_mapping;
mod names;
mod plan_intent_mapping;
mod workout_mapping;

#[cfg(test)]
mod testing;

// Test-only, as in the Kotlin: the `syntheticSuggestion` helper lives in the test source set.
#[cfg(test)]
mod synthetic_suggestion;

/// Where a mapping's Kotlin `throw` or `require` would have thrown.
///
/// The mirrored tests only assert `is_err()` (the Kotlin `assertFailsWith` cases), so the variants
/// exist to keep each fallible path self-describing rather than to be matched on today; a tier-2
/// service that needs to tell them apart can.
#[derive(Debug, Clone, PartialEq)]
pub enum MappingError {
    /// A `LocalDate.parse` / `LocalDateTime.parse` on text that is not a valid date or timestamp,
    /// or a `CalendarEventRanges.lastCoveredDay` on an unreadable end.
    InvalidDate(String),
    /// [`workout_mapping::workout`]'s `requireNotNull(dto.folderId)`: a workout listed without the
    /// folder it belongs to.
    MissingFolderId(i64),
    /// `PlanType.valueOf` on a stored name that is not RACE/BASE/MAINTENANCE/POST_RACE.
    InvalidPlanType(String),
    /// `DayOfWeek.valueOf` on a stored weekday name that is not MONDAY..SUNDAY.
    InvalidWeekday(String),
    /// `DateStretch.dates`' `require` on a stored stretch whose first day is after its exclusive
    /// end.
    InvalidStretch(String),
}

impl std::fmt::Display for MappingError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidDate(text) => write!(f, "invalid date or timestamp: {text}"),
            Self::MissingFolderId(id) => write!(f, "workout {id} has no folder_id"),
            Self::InvalidPlanType(name) => write!(f, "unknown plan type: {name}"),
            Self::InvalidWeekday(name) => write!(f, "unknown weekday: {name}"),
            Self::InvalidStretch(message) => write!(f, "{message}"),
        }
    }
}

impl std::error::Error for MappingError {}
