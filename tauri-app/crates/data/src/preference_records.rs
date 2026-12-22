//! The stored-preference records (`PreferenceRecords.kt`): everything the app persists locally,
//! read and written as one JSON file. The API key is never part of it (it lives in the app layer's
//! secret store), and no field here can hold one (pinned by the mirrored model test).
//!
//! Kotlin configures one `Json` for the local file (`PreferencesJson`: `ignoreUnknownKeys`,
//! `prettyPrint`, and the library defaults `encodeDefaults = false` / `explicitNulls = true`).
//! Under `encodeDefaults = false` a field equal to its default is left out, and a nullable field
//! defaulting to null is such a field, so `explicitNulls` never shows in that file. The browser
//! record and the shared plan-details block use `Json { encodeDefaults = true }` instead, where
//! every field is written and a null one as `null`. Both shapes come from the one set of serde
//! attributes here: [`encode_plain`] is the local file's, [`encode_strict`] the other's (see
//! [`crate::record_formats`]). The `skip_serializing_if` of a plain defaulted field is a
//! `lenient_*` predicate that holds only outside a strict encode; the `@EncodeDefault` overrides
//! are:
//!
//! - `PlanRecord::origin` is `Mode.ALWAYS` — written even when it holds the default;
//! - the `Mode.NEVER` fields are omitted when equal to their default in both encodes, so they keep
//!   the plain predicates (verified against kotlinx-serialization 1.13.0 with the app's own
//!   toolchain: a `NEVER` field is written only when it differs from its default).
//!
//! Every float is written through [`crate::finite`], refusing NaN and the infinities as kotlinx's
//! encoder does, rather than serde_json's silent `null`.
//!
//! Each stored `PlanRecord` is read through `StoredPlanRecordSerializer`, ported as the manual
//! [`Deserialize`] below: it transforms the raw JSON tree (dropping the retired basis fields and
//! every malformed `movedEvents`/`movedWorkouts`/`acceptedDeviations`/`deletedWorkouts` entry)
//! before decoding, so one bad entry never keeps the rest of the file from loading.
//!
//! Kotlin's `Map`/`Set` are insertion-ordered (`LinkedHashMap`/`LinkedHashSet`); the mirrors are
//! [`IndexMap`]/[`IndexSet`], so a record re-encodes its maps and sets in the order it read or
//! built them, as the strict formats' exact re-encode checks require. Remove entries with
//! `shift_remove`, which keeps the rest in order as Kotlin's `map - key` does.

use std::cell::Cell;

use indexmap::{IndexMap, IndexSet};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::finite;
use crate::preference_platform::{is_valid_stored_date, name_based_uuid, new_away_period_id};
use crate::retired_basis_fields;

/// Everything the app persists locally; the API key is never part of it (it lives in the app
/// layer's secret store). `Default` is derived: every Kotlin data-class default here (null, empty
/// list/map, `DisplayPrefs()`, false) is exactly the field type's own default.
#[derive(Clone, Debug, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppPreferences {
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub owner_athlete_id: Option<String>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub coached_athlete_ids: Vec<String>,
    /// Keyed by athlete id.
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub athletes: IndexMap<String, AthleteSettings>,
    /// Keyed by plan folder id; each read through `StoredPlanRecordSerializer`.
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub plans: IndexMap<String, PlanRecord>,
    /// Athlete display names from `GET /athlete/{id}`, keyed by athlete id; a cache, refreshed on
    /// every connect.
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub athlete_names: IndexMap<String, String>,
    #[serde(default, skip_serializing_if = "is_default_display")]
    pub display: DisplayPrefs,
    #[serde(default, skip_serializing_if = "lenient_false")]
    pub oauth_sign_in: bool,
}

impl AppPreferences {
    /// [`AppPreferences::athletes`]'s stored settings for `athlete_id`, the defaults when none are
    /// stored.
    pub fn settings(&self, athlete_id: &str) -> AthleteSettings {
        self.athletes.get(athlete_id).cloned().unwrap_or_default()
    }

    /// These preferences with an [`AwayPeriodRecord::id`] on every away period: a period stored
    /// before ids were keeps the one [`AwayPeriodRecord::stable_id`] derives, so every load agrees
    /// until a write stores it.
    pub fn with_away_period_ids(&self) -> AppPreferences {
        if self.athletes.values().all(|settings| {
            settings
                .away_periods
                .iter()
                .all(|period| period.id.is_some())
        }) {
            return self.clone();
        }
        let athletes = self
            .athletes
            .iter()
            .map(|(athlete_id, settings)| {
                let away_periods = settings
                    .away_periods
                    .iter()
                    .enumerate()
                    .map(|(index, period)| {
                        let mut with_id = period.clone();
                        with_id.id = Some(period.stable_id(index as i32));
                        with_id
                    })
                    .collect();
                let mut settings = settings.clone();
                settings.away_periods = away_periods;
                (athlete_id.clone(), settings)
            })
            .collect();
        AppPreferences {
            athletes,
            ..self.clone()
        }
    }

    /// These preferences with `transform` applied to `athlete_id`'s settings.
    pub fn with_athlete(
        &self,
        athlete_id: &str,
        transform: impl FnOnce(AthleteSettings) -> AthleteSettings,
    ) -> AppPreferences {
        let settings = transform(self.settings(athlete_id));
        let mut athletes = self.athletes.clone();
        athletes.insert(athlete_id.to_string(), settings);
        AppPreferences {
            athletes,
            ..self.clone()
        }
    }
}

/// How the app shows itself; `units` is `MILES` or `KILOMETRES`, null until chosen, when the
/// owner's intervals.icu preference applies; `theme` is `SYSTEM`, `LIGHT` or `DARK`; `form_display`
/// is `FOLLOW_INTERVALS`, `PERCENT_OF_FITNESS` or `ABSOLUTE`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DisplayPrefs {
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub units: Option<String>,
    #[serde(
        default = "default_system_theme",
        skip_serializing_if = "is_system_theme"
    )]
    pub theme: String,
    #[serde(
        default = "default_follow_intervals",
        skip_serializing_if = "is_follow_intervals"
    )]
    pub form_display: String,
}

impl Default for DisplayPrefs {
    fn default() -> Self {
        Self {
            units: None,
            theme: "SYSTEM".to_string(),
            form_display: "FOLLOW_INTERVALS".to_string(),
        }
    }
}

/// Per-athlete settings and history kept by the app.
#[derive(Clone, Debug, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AthleteSettings {
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub volume_ceiling_meters: Option<f64>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub volume_ceiling_seconds: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_empty_set")]
    pub hard_effort_activity_ids: IndexSet<String>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub manual_race_results: Vec<ManualRaceRecord>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub injury_reports: Vec<InjuryReportRecord>,
    #[serde(default, skip_serializing_if = "lenient_empty_set")]
    pub rejected_fingerprints: IndexSet<String>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub away_periods: Vec<AwayPeriodRecord>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub race_distance_choice: Option<RaceDistanceChoiceRecord>,
}

/// The race distance the user last picked in the plan builder, in metres, with the id of the
/// upcoming calendar race at that moment, null when there was none (SPEC AC 162): a different
/// calendar race suggests its own distance again.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RaceDistanceChoiceRecord {
    #[serde(serialize_with = "finite::value")]
    pub distance_meters: f64,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub event_id: Option<i64>,
}

/// Days the athlete is away or limited, kept in the app only: `first` through `last`
/// (`YYYY-MM-DD`), `availability` `UNAVAILABLE`, `LIMITED` or `NORMAL`, `max_minutes` a Limited
/// day's cap, and an optional `note`. `id` stays the period's through edits and other periods'
/// deletes; the store gives one to every period it loads or saves, so it is null only in a record
/// not yet stored or stored before ids were.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AwayPeriodRecord {
    pub first: String,
    pub last: String,
    #[serde(
        default = "default_unavailable",
        skip_serializing_if = "is_unavailable"
    )]
    pub availability: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub max_minutes: Option<i32>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub note: Option<String>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub id: Option<String>,
}

impl AwayPeriodRecord {
    /// `id`, or for a record without one, an id derived from its place `index` in the stored list
    /// and its fields: the same on every load of an unchanged file, and stored by the next write
    /// ([`AppPreferences::with_away_period_ids`]).
    pub fn stable_id(&self, index: i32) -> String {
        let max_minutes = match self.max_minutes {
            Some(value) => value.to_string(),
            None => "null".to_string(),
        };
        let note = match self.note.as_deref() {
            Some(value) => value.to_string(),
            None => "null".to_string(),
        };
        self.id.clone().unwrap_or_else(|| {
            name_based_uuid(&format!(
                "away-period:{index}:{}:{}:{}:{max_minutes}:{note}",
                self.first, self.last, self.availability
            ))
        })
    }

    /// A fresh id for a period being added.
    pub fn new_id() -> String {
        new_away_period_id()
    }
}

/// A race result entered by hand; `date` is `YYYY-MM-DD`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManualRaceRecord {
    pub date: String,
    #[serde(serialize_with = "finite::value")]
    pub distance_meters: f64,
    #[serde(serialize_with = "finite::value")]
    pub time_seconds: f64,
}

/// An injury or illness reported in the app; dates are `YYYY-MM-DD`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InjuryReportRecord {
    pub start_date: String,
    pub note: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub resolved_on: Option<String>,
}

/// Who built a plan folder: the values of [`PlanRecord::origin`].
pub mod plan_origin {
    /// Built and written by RunningCoach's generator, so it is held to the app's rules.
    pub const GENERATED: &str = "GENERATED";

    /// Built elsewhere (another tool or by hand); the app only recorded its method, so rule
    /// differences are informational.
    pub const EXTERNAL: &str = "EXTERNAL";
}

/// How far a workout's deletion got, the values of [`DeletedWorkoutRecord::state`]
/// (availability SPEC-5): stored [`deletion_state::PENDING`] before its calendar event is deleted,
/// [`deletion_state::EVENT_REMOVED`] once the event is gone (its folder workout may remain),
/// [`deletion_state::COMPLETE`] once both read back gone.
pub mod deletion_state {
    pub const PENDING: &str = "PENDING";
    pub const EVENT_REMOVED: &str = "EVENT_REMOVED";
    pub const COMPLETE: &str = "COMPLETE";

    /// Every state a stored deletion may hold.
    pub const ALL: [&str; 3] = [PENDING, EVENT_REMOVED, COMPLETE];
}

fn is_false(value: &bool) -> bool {
    !*value
}

/// Whether the encode running on this thread is [`encode_strict`]'s: kotlinx's
/// `Json { encodeDefaults = true }` (explicit nulls being kotlinx's default), which writes every
/// field but the `@EncodeDefault(Mode.NEVER)` ones that hold their default.
fn strict() -> bool {
    STRICT.with(Cell::get)
}

thread_local! {
    static STRICT: Cell<bool> = const { Cell::new(false) };
}

/// Restores the previous [`strict`] mode on drop, so a panic or nested encode cannot leak it.
struct StrictGuard(bool);

impl StrictGuard {
    fn enter() -> Self {
        Self::set(true)
    }

    fn set(strict: bool) -> Self {
        Self(STRICT.with(|cell| cell.replace(strict)))
    }
}

impl Drop for StrictGuard {
    fn drop(&mut self) {
        STRICT.with(|cell| cell.set(self.0));
    }
}

/// `value` as kotlinx's `Json { encodeDefaults = true }` writes it, the format of the browser
/// preferences record and the shared plan-details block: every field, a null one as `null`, but
/// the `@EncodeDefault(Mode.NEVER)` ones holding their default; maps and sets in insertion order.
/// Fails, as Kotlin's encoder throws, on a non-finite float.
pub fn encode_strict<T: Serialize>(value: &T) -> Result<Value, serde_json::Error> {
    let _strict = StrictGuard::enter();
    serde_json::to_value(value)
}

/// `value` as the local preferences file holds it (`PreferencesJson`, `encodeDefaults = false`):
/// a field holding its default is left out, `PlanRecord::origin` aside. Fails on a non-finite
/// float.
pub fn encode_plain<T: Serialize>(value: &T) -> Result<Value, serde_json::Error> {
    let _plain = StrictGuard::set(false);
    serde_json::to_value(value)
}

/// The `skip_serializing_if` of a plain defaulted field: left out of a local-file encode when it
/// holds its default (`encodeDefaults = false`), always written by [`encode_strict`].
fn lenient_none<T>(value: &Option<T>) -> bool {
    !strict() && value.is_none()
}

fn lenient_empty_vec<T>(value: &[T]) -> bool {
    !strict() && value.is_empty()
}

fn lenient_empty_map<K, V>(value: &IndexMap<K, V>) -> bool {
    !strict() && value.is_empty()
}

fn lenient_empty_set<T>(value: &IndexSet<T>) -> bool {
    !strict() && value.is_empty()
}

fn lenient_false(value: &bool) -> bool {
    !strict() && !*value
}

fn is_default_display(value: &DisplayPrefs) -> bool {
    !strict() && *value == DisplayPrefs::default()
}

fn default_system_theme() -> String {
    "SYSTEM".to_string()
}

fn is_system_theme(value: &str) -> bool {
    !strict() && value == "SYSTEM"
}

fn default_follow_intervals() -> String {
    "FOLLOW_INTERVALS".to_string()
}

fn is_follow_intervals(value: &str) -> bool {
    !strict() && value == "FOLLOW_INTERVALS"
}

fn default_unavailable() -> String {
    "UNAVAILABLE".to_string()
}

fn is_unavailable(value: &str) -> bool {
    !strict() && value == "UNAVAILABLE"
}

fn default_plan_origin() -> String {
    plan_origin::GENERATED.to_string()
}

fn default_race_plan_type() -> String {
    PlanRecord::RACE_PLAN_TYPE.to_string()
}

fn is_race_plan_type(value: &str) -> bool {
    !strict() && value == PlanRecord::RACE_PLAN_TYPE
}

/// A plan folder's record: one the app created, or an external folder whose method the user chose;
/// `method` is `DANIELS` or `SINGLES`. `origin` ([`plan_origin`]) is always written, so the plan
/// writer and the method choice each pass theirs. `peak_ceiling` is the ceiling a generated plan
/// was built under, in its method's unit, and `basis` the progression basis it was built from; each
/// is null for external plans and records written before it existed. `goal_time_sec` is the optional
/// race goal in seconds, also shared in folder details (never on an intervals.icu event);
/// `goal_before_layoff` is set while it stands moved by a layoff card.
///
/// A generated plan's intent (SPEC AC 185, `PlanIntent`): its `plan_type` (a `PlanType` name), a race
/// plan's `taper_weeks` before race week (null for any other plan), its down-week interval and down
/// weeks (week indexes from the folder Monday), each down week's replaced longest run (and a revised
/// plan's, each week its Away card changed, the longest run it held before) and volume, its away
/// stretches and limited spans, its limited weekdays (`MONDAY`…`SUNDAY` to a cap in seconds, or null
/// for none), each capped day's run cap in its method's unit (`run_caps`, `YYYY-MM-DD` keys; null in
/// a record from before they were stored, whose capped days are then judged by date alone), run days
/// and long-run day, and the `levels` it was built under. `race_date` and `race_distance_meters` are a
/// Race plan's goal race and a Post-race plan's recovered race ([`PlanRecord::goal_race_date`] tells
/// them apart), and `post_race_volume` the latter's V_race. `revised_from` names the folder a revised
/// plan replaced, and `realigned_layoff` is a realigned plan's layoff. Every field defaults to what a
/// record from before it reads as: a Race plan with down weeks Off and nothing else (AC 187);
/// `StoredPlanRecordSerializer` drops malformed entries. `moved_events` maps each calendar event a
/// move wrote whose plan link read back dropped, or could not be read back, to the plan workout it
/// holds and the athlete whose calendar holds it (event id to [`MovedEventRecord`]; move SPEC AC 101,
/// 105); [`PlanRecord::moved_events_of`] is the only way to read it for an athlete. `moved_workouts`
/// maps each plan slot a move or swap wrote to its resulting date (`YYYY-MM-DD`, AC 109), and
/// `accepted_deviations` holds the violations accepted for them (AC 110). `build_peak_week` is the
/// athlete's biggest week of the 52 completed weeks before the plan was built, in its method's unit,
/// 0.0 when there was none (`Analytics.peakWeek12`); a revised or shifted plan keeps the larger of its
/// replaced plan's and the one on the day it was revised. It is null in a record from before it was
/// stored, whose plan the too-hard check does not hold to a past-year peak. `built_on` is the day
/// (`YYYY-MM-DD`) the plan was created, rebuilt by a Realign card or revised by an Away card, which a
/// shifted plan keeps; null in a record from before it was stored, whose plan returns from every
/// layoff. `paces_estimated` marks a plan whose paces were estimated from the athlete's easy runs, with
/// no race or hard effort to set them (QA-1). `deleted_workouts` maps each workout the calendar's
/// "Delete workout" deleted, or is deleting, to its [`DeletedWorkoutRecord`] (availability SPEC AC
/// 106); every reader of the plan leaves out those whose event is known to be gone
/// ([`PlanRecord::recorded_deletions`]), and a revised or shifted plan's record holds none.
#[derive(Clone, Debug, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PlanRecord {
    pub folder_id: i64,
    pub owner_id: String,
    pub athlete_id: String,
    pub method: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub race_date: Option<String>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub race_distance_meters: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub requested_start_date: Option<String>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub runs_per_week: Option<i32>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub peak_ceiling: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub basis: Option<ProgressionBasisRecord>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub goal_time_sec: Option<i32>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    /// `@EncodeDefault(Mode.ALWAYS)`: written even when it holds the default.
    #[serde(default = "default_plan_origin")]
    pub origin: String,
    #[serde(
        default = "default_race_plan_type",
        skip_serializing_if = "is_race_plan_type"
    )]
    pub plan_type: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub taper_weeks: Option<i32>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub down_week_every: Option<i32>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub down_week_indexes: Vec<i32>,
    #[serde(
        serialize_with = "finite::map",
        default,
        skip_serializing_if = "lenient_empty_map"
    )]
    pub replaced_longest_runs: IndexMap<i64, f64>,
    #[serde(
        serialize_with = "finite::map",
        default,
        skip_serializing_if = "lenient_empty_map"
    )]
    pub replaced_volumes: IndexMap<i64, f64>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub stretches: Vec<StretchRecord>,
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub limited_weekdays: IndexMap<String, Option<i32>>,
    #[serde(
        serialize_with = "finite::option_map",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub run_caps: Option<IndexMap<String, f64>>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub run_days: Option<Vec<String>>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub long_run_day: Option<String>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub levels: Option<WeekLevelsRecord>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub revised_from: Option<i64>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub realigned_layoff: Option<DateRangeRecord>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub post_race_volume: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub moved_events: IndexMap<i64, MovedEventRecord>,
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub moved_workouts: IndexMap<i64, String>,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub accepted_deviations: Vec<AcceptedDeviationRecord>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub build_peak_week: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub built_on: Option<String>,
    #[serde(default, skip_serializing_if = "lenient_false")]
    pub paces_estimated: bool,
    /// The unit the plan is written in (QA-6): `KM`, or null for miles, as every plan written before
    /// units were stored is.
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub distance_unit: Option<String>,
    /// Whether the plan's volume counts its walks' distance (COR-1): `false` for a plan generated
    /// since QA-24, sized in running distance; null in a record from before, whose runs were sized
    /// with their walk backs counted, as they are read. A revised or shifted plan keeps its replaced
    /// plan's, as it keeps its workouts.
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub walks_counted: Option<bool>,
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub deleted_workouts: IndexMap<i64, DeletedWorkoutRecord>,
    /// A Daniels plan's longest run in metres, which rule 2 judges its long runs by
    /// (`PlanIntent.danielsMaxRun`); null for every other plan and in a record from before it.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub daniels_max_run_meters: Option<f64>,
    /// The weeks the spike guard held under their build (`PlanIntent.guardHeldWeeks`); absent when
    /// none, so a record of a plan the guard held no week of reads as one from before it.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub guard_held_weeks: Vec<i32>,
    /// A plan-specific override, shared in folder details; null for the method's default.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub volume_ceiling_meters: Option<f64>,
    /// A plan-specific override, shared in folder details; null for the method's default.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub volume_ceiling_seconds: Option<f64>,
    /// Distinguishes an explicitly cleared plan override from an older plan with no shared setting.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "is_false")]
    pub volume_ceiling_meters_configured: bool,
    /// Distinguishes an explicitly cleared plan override from an older plan with no shared setting.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "is_false")]
    pub volume_ceiling_seconds_configured: bool,
    /// The fitness anchor whose VDOT supplied this plan's paces; null in older and external plans.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fitness_anchor: Option<FitnessAnchorRecord>,
    /// Shared-field edits not yet confirmed in the folder; device-local and never copied into the
    /// shared block. `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "IndexSet::is_empty")]
    pub shared_details_pending: IndexSet<String>,
    /// Last shared goal and ceiling values seen on this device, for detecting remote and local edits.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub shared_details_baseline: Option<SharedPlanDetailsBaseline>,
    /// Whether shared details conflict with pending local changes. `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "is_false")]
    pub shared_details_notice: bool,
    /// The first date this browser tracked this plan; earlier local change history is not known.
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub browser_history_started_on: Option<String>,
}

/// The Kotlin data class's defaults: every optional field null or empty, `origin` [`plan_origin::GENERATED`]
/// and `plan_type` [`PlanRecord::RACE_PLAN_TYPE`], so a record constructed with a few fields reads
/// as the tests' `PlanRecord(folderId = ..., ownerId = ..., athleteId = ..., method = ..., ...)`.
impl Default for PlanRecord {
    fn default() -> Self {
        Self {
            folder_id: 0,
            owner_id: String::new(),
            athlete_id: String::new(),
            method: String::new(),
            race_date: None,
            race_distance_meters: None,
            requested_start_date: None,
            runs_per_week: None,
            peak_ceiling: None,
            basis: None,
            goal_time_sec: None,
            goal_before_layoff: None,
            origin: plan_origin::GENERATED.to_string(),
            plan_type: PlanRecord::RACE_PLAN_TYPE.to_string(),
            taper_weeks: None,
            down_week_every: None,
            down_week_indexes: Vec::new(),
            replaced_longest_runs: IndexMap::new(),
            replaced_volumes: IndexMap::new(),
            stretches: Vec::new(),
            limited_weekdays: IndexMap::new(),
            run_caps: None,
            run_days: None,
            long_run_day: None,
            levels: None,
            revised_from: None,
            realigned_layoff: None,
            post_race_volume: None,
            moved_events: IndexMap::new(),
            moved_workouts: IndexMap::new(),
            accepted_deviations: Vec::new(),
            build_peak_week: None,
            built_on: None,
            paces_estimated: false,
            distance_unit: None,
            walks_counted: None,
            deleted_workouts: IndexMap::new(),
            daniels_max_run_meters: None,
            guard_held_weeks: Vec::new(),
            volume_ceiling_meters: None,
            volume_ceiling_seconds: None,
            volume_ceiling_meters_configured: false,
            volume_ceiling_seconds_configured: false,
            fitness_anchor: None,
            shared_details_pending: IndexSet::new(),
            shared_details_baseline: None,
            shared_details_notice: false,
            browser_history_started_on: None,
        }
    }
}

impl PlanRecord {
    /// `PlanType.RACE`'s name: the type of a record written before types were stored (AC 187).
    pub const RACE_PLAN_TYPE: &'static str = "RACE";

    /// `athlete_id`'s `moved_events` among `event_ids`, the ids of that athlete's own event read:
    /// event id to workout id. A mapping made on another athlete's calendar, or of an id their read
    /// does not hold, is never theirs to match or remove.
    pub fn moved_events_of(&self, athlete_id: &str, event_ids: &[i64]) -> IndexMap<i64, i64> {
        let read: IndexSet<i64> = event_ids.iter().copied().collect();
        self.moved_events
            .iter()
            .filter(|(id, moved)| moved.athlete_id == athlete_id && read.contains(*id))
            .map(|(id, moved)| (*id, moved.workout_id))
            .collect()
    }

    /// The workouts of `deleted_workouts` whose calendar event is known to be gone, which every
    /// reader of the plan leaves out (AC 111–118). A [`deletion_state::PENDING`] one, its outcome not
    /// yet known, stays in the plan as the calendar still shows it (COR-1), until a read settles it.
    pub fn recorded_deletions(&self) -> IndexSet<i64> {
        self.deleted_workouts
            .iter()
            .filter(|(_, deleted)| deleted.state != deletion_state::PENDING)
            .map(|(id, _)| *id)
            .collect()
    }

    /// Whether the folder is verified as an external plan (rule differences INFO); any origin but
    /// [`plan_origin::GENERATED`] is.
    pub fn external(&self) -> bool {
        self.origin != plan_origin::GENERATED
    }

    /// The goal race's date: a Race plan's `race_date`; null for any other plan, a Post-race plan's
    /// being the race behind it.
    pub fn goal_race_date(&self) -> Option<&str> {
        if self.plan_type == Self::RACE_PLAN_TYPE {
            self.race_date.as_deref()
        } else {
            None
        }
    }
}

/// The selected plan-builder anchor and VDOT used to generate its paces. `projected` marks a VDOT
/// projected from planned training; `source` remains the underlying measured anchor's source for
/// compatibility.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FitnessAnchorRecord {
    pub source: String,
    pub date: String,
    #[serde(serialize_with = "finite::value")]
    pub distance_meters: f64,
    #[serde(serialize_with = "finite::value")]
    pub time_seconds: f64,
    #[serde(serialize_with = "finite::value")]
    pub vdot: f64,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub activity_id: Option<String>,
    /// `@EncodeDefault(Mode.NEVER)`.
    #[serde(default, skip_serializing_if = "is_false")]
    pub projected: bool,
}

/// A moved calendar event of [`PlanRecord::moved_events`]: the plan workout `workout_id` it holds, on
/// athlete `athlete_id`'s calendar.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MovedEventRecord {
    pub workout_id: i64,
    pub athlete_id: String,
}

/// An accepted deviation of [`PlanRecord::accepted_deviations`] (`AcceptedDeviation`): plan slot
/// `workout_id` on `date`, the violation's `label`, its rule-table week's Monday `week_monday` (dates
/// `YYYY-MM-DD`), the user's `reason`, and the workouts its rule targets, each workout id to its date
/// (`targets`; none: the slot itself).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AcceptedDeviationRecord {
    pub workout_id: i64,
    pub date: String,
    pub label: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub week_monday: Option<String>,
    pub reason: String,
    #[serde(default, skip_serializing_if = "lenient_empty_map")]
    pub targets: IndexMap<i64, String>,
}

/// A deleted workout of [`PlanRecord::deleted_workouts`]: dated `date` (`YYYY-MM-DD`) on athlete
/// `athlete_id`'s calendar, whose calendar event was `event_id`, and how far its deletion got
/// (`state`). A [`deletion_state::PENDING`] one holds the deviations its confirmed check accepts
/// (`accepted`, AC 110), stored with the plan's once the event is gone, whichever read finds that out
/// (COR-3); a later state holds none.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeletedWorkoutRecord {
    pub date: String,
    pub athlete_id: String,
    pub event_id: i64,
    pub state: String,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub accepted: Vec<AcceptedDeviationRecord>,
}

/// The days `first` through `last` (`YYYY-MM-DD`), as `DateStretch` holds them.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DateRangeRecord {
    pub first: String,
    pub last: String,
}

/// A generated plan's progression level before full week 1 and of each full week, in its method's
/// unit (`WeekLevels`).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WeekLevelsRecord {
    #[serde(serialize_with = "finite::value")]
    pub before_week_1: f64,
    #[serde(serialize_with = "finite::seq")]
    pub weeks: Vec<f64>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub lead_in: Option<f64>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub before_lead_in: Option<f64>,
}

/// A dated stretch of availability a generated plan was built around, away or limited: `first`
/// through `last` (`YYYY-MM-DD`), `availability` `UNAVAILABLE` or `LIMITED`, and a limited span's cap
/// in seconds, null for none (SPEC AC 185).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StretchRecord {
    pub first: String,
    pub last: String,
    pub availability: String,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub cap_sec: Option<i32>,
}

/// The goal in seconds from before the layoff of `layoff_start` through `layoff_last`
/// (`YYYY-MM-DD`) moved it (`GoalBeforeLayoff`); a record without `layoff_last` stands for its first
/// day only.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GoalBeforeLayoffRecord {
    pub layoff_start: String,
    pub goal_time_sec: i32,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub layoff_last: Option<String>,
}

/// Last shared goal and ceiling values seen by this device; never copied to the plan folder.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SharedPlanDetailsBaseline {
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub goal_time_sec: Option<i32>,
    #[serde(default, skip_serializing_if = "lenient_none")]
    pub goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub volume_ceiling_meters: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_false")]
    pub volume_ceiling_meters_configured: bool,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub volume_ceiling_seconds: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_false")]
    pub volume_ceiling_seconds_configured: bool,
}

impl From<&PlanRecord> for SharedPlanDetailsBaseline {
    fn from(record: &PlanRecord) -> Self {
        Self {
            goal_time_sec: record.goal_time_sec,
            goal_before_layoff: record.goal_before_layoff.clone(),
            volume_ceiling_meters: record.volume_ceiling_meters,
            volume_ceiling_meters_configured: record.volume_ceiling_meters_configured,
            volume_ceiling_seconds: record.volume_ceiling_seconds,
            volume_ceiling_seconds_configured: record.volume_ceiling_seconds_configured,
        }
    }
}

/// The athlete volumes a generated plan was built from, in its method's unit, so rule 1 judges the
/// plan by them rather than by history read later (`ProgressionBasis`): `current_volume_edited` marks
/// a current volume the user typed. A record from before 2026-12-15 may also hold the
/// [`retired_basis_fields`], which every reader drops.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProgressionBasisRecord {
    #[serde(serialize_with = "finite::value")]
    pub current_volume: f64,
    #[serde(
        serialize_with = "finite::option",
        default,
        skip_serializing_if = "lenient_none"
    )]
    pub recent_longest_run: Option<f64>,
    #[serde(default, skip_serializing_if = "lenient_false")]
    pub current_volume_edited: bool,
    #[serde(default, skip_serializing_if = "lenient_empty_vec")]
    pub recent_runs: Vec<RunVolumeRecord>,
}

/// One comparable completed run retained for the generated plan's initial rolling spike window.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RunVolumeRecord {
    pub date: String,
    #[serde(serialize_with = "finite::value")]
    pub volume: f64,
}

/// Reads a stored [`PlanRecord`], dropping malformed entries so one bad entry never keeps the rest
/// of the file from loading (Kotlin's `StoredPlanRecordSerializer`, a `JsonTransformingSerializer`
/// over `PlanRecord.serializer()`). The transform runs on the raw JSON tree before the fields are
/// decoded:
///
/// - the [`retired_basis_fields`] of an older record's basis are dropped;
/// - a `movedEvents` entry that is not an object, such as a bare workout id with no athlete, is
///   dropped: an event id that names no calendar is never matched or removed;
/// - a `movedWorkouts` entry that is not a workout id to a date text, or an `acceptedDeviations`
///   entry missing a field it needs or whose `targets` are not workout ids to date texts, is
///   dropped; so is a `deletedWorkouts` entry that is not a workout id to a deletion with every
///   field of its type, a date that reads as one and a known state (availability SPEC AC 107,
///   SEC-2), and a malformed deviation its `accepted` list holds.
impl<'de> Deserialize<'de> for PlanRecord {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        let value = Value::deserialize(deserializer)?;
        let transformed = transform_stored(&value);
        let stored: PlanRecordStored =
            serde_json::from_value(transformed).map_err(serde::de::Error::custom)?;
        Ok(stored.into())
    }
}

/// The stored tree with the retired basis fields and every malformed
/// `movedEvents`/`movedWorkouts`/`acceptedDeviations`/`deletedWorkouts` entry dropped, before the
/// fields are decoded. A non-object element is returned unchanged, as Kotlin's
/// `transformDeserialize` does.
fn transform_stored(element: &Value) -> Value {
    let Value::Object(fields) = element else {
        return element.clone();
    };
    let mut fields = fields.clone();
    if let Some(stored) = fields.get("basis").and_then(Value::as_object) {
        let basis = Value::Object(retired_basis_fields::strip(stored));
        fields.insert("basis".to_string(), basis.clone());
        if let Some(runs) = basis.get("recentRuns").and_then(Value::as_array) {
            let mut stripped = basis.as_object().expect("a Value::Object").clone();
            let filtered: Vec<Value> = runs
                .iter()
                .filter(|run| is_run_volume(run))
                .cloned()
                .collect();
            stripped.insert("recentRuns".to_string(), Value::Array(filtered));
            fields.insert("basis".to_string(), Value::Object(stripped));
        }
    }
    if let Some(moved) = fields.get("movedEvents").and_then(Value::as_object) {
        let filtered: Map<String, Value> = moved
            .iter()
            .filter(|(_, value)| value.is_object())
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        fields.insert("movedEvents".to_string(), Value::Object(filtered));
    }
    if let Some(moved) = fields.get("movedWorkouts").and_then(Value::as_object) {
        let filtered: Map<String, Value> = moved
            .iter()
            .filter(|(id, date)| parses_as_long(id) && is_text(Some(*date)))
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        fields.insert("movedWorkouts".to_string(), Value::Object(filtered));
    }
    if let Some(accepted) = fields.get("acceptedDeviations").and_then(Value::as_array) {
        let filtered: Vec<Value> = accepted
            .iter()
            .filter(|entry| is_deviation(entry))
            .cloned()
            .collect();
        fields.insert("acceptedDeviations".to_string(), Value::Array(filtered));
    }
    if let Some(deleted) = fields.get("deletedWorkouts").and_then(Value::as_object) {
        let filtered: Map<String, Value> = deleted
            .iter()
            .filter(|(id, entry)| parses_as_long(id) && is_deletion(entry))
            .map(|(key, entry)| {
                (
                    key.clone(),
                    with_valid_accepted(entry.as_object().expect("is_deletion checked")),
                )
            })
            .collect();
        fields.insert("deletedWorkouts".to_string(), Value::Object(filtered));
    }
    Value::Object(fields)
}

/// Kotlin's `id.toLongOrNull() != null`: the key reads as a workout or event id.
fn parses_as_long(id: &str) -> bool {
    id.parse::<i64>().is_ok()
}

/// Kotlin's `JsonElement.isText()`: a string primitive.
fn is_text(element: Option<&Value>) -> bool {
    matches!(element, Some(Value::String(_)))
}

/// Kotlin's `isAbsent()`: missing or JSON null.
fn is_absent(element: Option<&Value>) -> bool {
    element.is_none() || matches!(element, Some(Value::Null))
}

/// Whether `entry` is a well-formed run of a basis's `recentRuns`: a date that reads as one and a
/// finite, positive volume.
fn is_run_volume(entry: &Value) -> bool {
    let Some(obj) = entry.as_object() else {
        return false;
    };
    is_text(obj.get("date"))
        && is_valid_stored_date(
            obj.get("date")
                .and_then(Value::as_str)
                .expect("is_text checked the string"),
        )
        && obj
            .get("volume")
            .and_then(Value::as_f64)
            .is_some_and(|volume| volume.is_finite() && volume > 0.0)
}

/// Whether `entry` holds every field a [`DeletedWorkoutRecord`] needs, each of its type, with a date
/// that reads as one (SEC-2), a known state, and no `accepted` but a list.
fn is_deletion(entry: &Value) -> bool {
    let Some(obj) = entry.as_object() else {
        return false;
    };
    ["date", "athleteId"]
        .iter()
        .all(|field| is_text(obj.get(*field)))
        && obj
            .get("date")
            .and_then(Value::as_str)
            .is_some_and(is_valid_stored_date)
        && obj
            .get("eventId")
            .is_some_and(|id| !id.is_string() && id.as_i64().is_some())
        && obj.get("state").is_some_and(|state| {
            state.is_string()
                && deletion_state::ALL
                    .contains(&state.as_str().expect("is_string checked the state"))
        })
        && (is_absent(obj.get("accepted")) || obj.get("accepted").is_some_and(Value::is_array))
}

/// `entry` with only the well-formed deviations of its `accepted` list, as a plan's own are read.
fn with_valid_accepted(entry: &Map<String, Value>) -> Value {
    match entry.get("accepted") {
        Some(Value::Array(accepted)) => {
            let mut updated = entry.clone();
            let filtered: Vec<Value> = accepted
                .iter()
                .filter(|deviation| is_deviation(deviation))
                .cloned()
                .collect();
            updated.insert("accepted".to_string(), Value::Array(filtered));
            Value::Object(updated)
        }
        _ => Value::Object(entry.clone()),
    }
}

/// Whether `entry` holds every field an [`AcceptedDeviationRecord`] needs, each of its type.
fn is_deviation(entry: &Value) -> bool {
    let Some(obj) = entry.as_object() else {
        return false;
    };
    obj.get("workoutId")
        .is_some_and(|id| !id.is_string() && id.as_i64().is_some())
        && ["date", "label", "reason"]
            .iter()
            .all(|field| is_text(obj.get(*field)))
        && (is_absent(obj.get("weekMonday")) || is_text(obj.get("weekMonday")))
        && match obj.get("targets") {
            None | Some(Value::Null) => true,
            Some(targets) => targets.as_object().is_some_and(|map| {
                map.iter()
                    .all(|(id, date)| parses_as_long(id) && is_text(Some(date)))
            }),
        }
}

/// The derived field decoder [`PlanRecord`]'s manual [`Deserialize`] delegates to once the stored
/// tree is transformed: the same fields and defaults, minus the encoding-only `skip_serializing_if`
/// attributes. It exists so the transform can run on the raw [`Value`] before the fields decode,
/// without recursing through [`PlanRecord`]'s own manual [`Deserialize`].
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PlanRecordStored {
    folder_id: i64,
    owner_id: String,
    athlete_id: String,
    method: String,
    #[serde(default)]
    race_date: Option<String>,
    #[serde(default)]
    race_distance_meters: Option<f64>,
    #[serde(default)]
    requested_start_date: Option<String>,
    #[serde(default)]
    runs_per_week: Option<i32>,
    #[serde(default)]
    peak_ceiling: Option<f64>,
    #[serde(default)]
    basis: Option<ProgressionBasisRecord>,
    #[serde(default)]
    goal_time_sec: Option<i32>,
    #[serde(default)]
    goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    #[serde(default = "default_plan_origin")]
    origin: String,
    #[serde(default = "default_race_plan_type")]
    plan_type: String,
    #[serde(default)]
    taper_weeks: Option<i32>,
    #[serde(default)]
    down_week_every: Option<i32>,
    #[serde(default)]
    down_week_indexes: Vec<i32>,
    #[serde(default)]
    replaced_longest_runs: IndexMap<i64, f64>,
    #[serde(default)]
    replaced_volumes: IndexMap<i64, f64>,
    #[serde(default)]
    stretches: Vec<StretchRecord>,
    #[serde(default)]
    limited_weekdays: IndexMap<String, Option<i32>>,
    #[serde(default)]
    run_caps: Option<IndexMap<String, f64>>,
    #[serde(default)]
    run_days: Option<Vec<String>>,
    #[serde(default)]
    long_run_day: Option<String>,
    #[serde(default)]
    levels: Option<WeekLevelsRecord>,
    #[serde(default)]
    revised_from: Option<i64>,
    #[serde(default)]
    realigned_layoff: Option<DateRangeRecord>,
    #[serde(default)]
    post_race_volume: Option<f64>,
    #[serde(default)]
    moved_events: IndexMap<i64, MovedEventRecord>,
    #[serde(default)]
    moved_workouts: IndexMap<i64, String>,
    #[serde(default)]
    accepted_deviations: Vec<AcceptedDeviationRecord>,
    #[serde(default)]
    build_peak_week: Option<f64>,
    #[serde(default)]
    built_on: Option<String>,
    #[serde(default)]
    paces_estimated: bool,
    #[serde(default)]
    distance_unit: Option<String>,
    #[serde(default)]
    walks_counted: Option<bool>,
    #[serde(default)]
    deleted_workouts: IndexMap<i64, DeletedWorkoutRecord>,
    #[serde(default)]
    daniels_max_run_meters: Option<f64>,
    #[serde(default)]
    guard_held_weeks: Vec<i32>,
    #[serde(default)]
    volume_ceiling_meters: Option<f64>,
    #[serde(default)]
    volume_ceiling_seconds: Option<f64>,
    #[serde(default)]
    volume_ceiling_meters_configured: bool,
    #[serde(default)]
    volume_ceiling_seconds_configured: bool,
    #[serde(default)]
    fitness_anchor: Option<FitnessAnchorRecord>,
    #[serde(default)]
    shared_details_pending: IndexSet<String>,
    #[serde(default)]
    shared_details_baseline: Option<SharedPlanDetailsBaseline>,
    #[serde(default)]
    shared_details_notice: bool,
    #[serde(default)]
    browser_history_started_on: Option<String>,
}

impl From<PlanRecordStored> for PlanRecord {
    fn from(stored: PlanRecordStored) -> Self {
        Self {
            folder_id: stored.folder_id,
            owner_id: stored.owner_id,
            athlete_id: stored.athlete_id,
            method: stored.method,
            race_date: stored.race_date,
            race_distance_meters: stored.race_distance_meters,
            requested_start_date: stored.requested_start_date,
            runs_per_week: stored.runs_per_week,
            peak_ceiling: stored.peak_ceiling,
            basis: stored.basis,
            goal_time_sec: stored.goal_time_sec,
            goal_before_layoff: stored.goal_before_layoff,
            origin: stored.origin,
            plan_type: stored.plan_type,
            taper_weeks: stored.taper_weeks,
            down_week_every: stored.down_week_every,
            down_week_indexes: stored.down_week_indexes,
            replaced_longest_runs: stored.replaced_longest_runs,
            replaced_volumes: stored.replaced_volumes,
            stretches: stored.stretches,
            limited_weekdays: stored.limited_weekdays,
            run_caps: stored.run_caps,
            run_days: stored.run_days,
            long_run_day: stored.long_run_day,
            levels: stored.levels,
            revised_from: stored.revised_from,
            realigned_layoff: stored.realigned_layoff,
            post_race_volume: stored.post_race_volume,
            moved_events: stored.moved_events,
            moved_workouts: stored.moved_workouts,
            accepted_deviations: stored.accepted_deviations,
            build_peak_week: stored.build_peak_week,
            built_on: stored.built_on,
            paces_estimated: stored.paces_estimated,
            distance_unit: stored.distance_unit,
            walks_counted: stored.walks_counted,
            deleted_workouts: stored.deleted_workouts,
            daniels_max_run_meters: stored.daniels_max_run_meters,
            guard_held_weeks: stored.guard_held_weeks,
            volume_ceiling_meters: stored.volume_ceiling_meters,
            volume_ceiling_seconds: stored.volume_ceiling_seconds,
            volume_ceiling_meters_configured: stored.volume_ceiling_meters_configured,
            volume_ceiling_seconds_configured: stored.volume_ceiling_seconds_configured,
            fitness_anchor: stored.fitness_anchor,
            shared_details_pending: stored.shared_details_pending,
            shared_details_baseline: stored.shared_details_baseline,
            shared_details_notice: stored.shared_details_notice,
            browser_history_started_on: stored.browser_history_started_on,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::json_config::JsonConfig;

    /// `PreferencesStore.save`: encodes `prefs` with away-period ids applied, exactly as the store
    /// does on every write (`Preferences.kt` applies `withAwayPeriodIds` before encoding).
    fn save(prefs: &AppPreferences) -> String {
        let value =
            serde_json::to_value(prefs.with_away_period_ids()).expect("a record always encodes");
        JsonConfig::Preferences.encode(&value)
    }

    /// `PreferencesStore.load`: decodes `text` with away-period ids applied, exactly as the store
    /// does on every read.
    fn load(text: &str) -> AppPreferences {
        let decoded: AppPreferences =
            serde_json::from_str(text).expect("a stored record always decodes");
        decoded.with_away_period_ids()
    }

    /// Every field of `expected`, at any depth, is in `actual` with the same value (PreferencesTest's
    /// `assertContainsAll`).
    fn assert_contains_all(expected: &Value, actual: Option<&Value>, path: &str) {
        match (expected, actual) {
            (Value::Object(expected_fields), Some(Value::Object(actual_fields))) => {
                for (key, value) in expected_fields {
                    assert_contains_all(value, actual_fields.get(key), &format!("{path}.{key}"));
                }
            }
            _ => assert_eq!(Some(expected), actual, "{path}"),
        }
    }

    /// `PreferenceRecordsCommonTest.safetyRecordsRoundTripWithLegacyIds`.
    #[test]
    fn safety_records_round_trip_with_legacy_ids() {
        let preferences = AppPreferences {
            owner_athlete_id: Some("i1".into()),
            athletes: IndexMap::from([(
                "i2".to_string(),
                AthleteSettings {
                    away_periods: vec![AwayPeriodRecord {
                        first: "2027-04-01".into(),
                        last: "2027-04-01".into(),
                        availability: "UNAVAILABLE".into(),
                        max_minutes: None,
                        note: None,
                        id: None,
                    }],
                    ..Default::default()
                },
            )]),
            plans: IndexMap::from([(
                "700".to_string(),
                PlanRecord {
                    folder_id: 700,
                    owner_id: "i1".into(),
                    athlete_id: "i2".into(),
                    method: "DANIELS".into(),
                    moved_events: IndexMap::from([(
                        9,
                        MovedEventRecord {
                            workout_id: 10,
                            athlete_id: "i2".into(),
                        },
                    )]),
                    moved_workouts: IndexMap::from([(10, "2026-02-01".into())]),
                    accepted_deviations: vec![AcceptedDeviationRecord {
                        workout_id: 10,
                        date: "2026-02-01".into(),
                        label: "rule".into(),
                        week_monday: None,
                        reason: "reason".into(),
                        targets: IndexMap::new(),
                    }],
                    deleted_workouts: IndexMap::from([(
                        11,
                        DeletedWorkoutRecord {
                            date: "2026-02-02".into(),
                            athlete_id: "i2".into(),
                            event_id: 12,
                            state: deletion_state::PENDING.into(),
                            accepted: Vec::new(),
                        },
                    )]),
                    ..Default::default()
                },
            )]),
            ..Default::default()
        }
        .with_away_period_ids();
        let encoded = save(&preferences);
        assert_eq!(preferences, load(&encoded));
        let settings = preferences.settings("i2");
        let away_id = settings
            .away_periods
            .first()
            .and_then(|period| period.id.as_deref());
        assert_eq!(Some("ff67106b-2991-35f0-8984-8957d9478b3a"), away_id);
    }

    /// `PreferencesTest.an away period's dates, availability, max minutes and note load back as saved (AC 1)`.
    #[test]
    fn away_period_dates_availability_max_minutes_and_note_load_back_as_saved_ac_1() {
        let periods = vec![
            AwayPeriodRecord {
                first: "2027-03-10".into(),
                last: "2027-03-12".into(),
                availability: "LIMITED".into(),
                max_minutes: Some(45),
                note: Some("Conference".into()),
                id: None,
            },
            AwayPeriodRecord {
                first: "2027-04-01".into(),
                last: "2027-04-01".into(),
                availability: "UNAVAILABLE".into(),
                max_minutes: None,
                note: None,
                id: None,
            },
        ];
        let prefs = AppPreferences {
            athletes: IndexMap::from([(
                "i900002".to_string(),
                AthleteSettings {
                    away_periods: periods.clone(),
                    ..Default::default()
                },
            )]),
            ..Default::default()
        };
        let loaded = load(&save(&prefs));
        let loaded_periods: Vec<AwayPeriodRecord> = loaded
            .settings("i900002")
            .away_periods
            .iter()
            .map(|period| AwayPeriodRecord {
                id: None,
                ..period.clone()
            })
            .collect();
        assert_eq!(periods, loaded_periods);
        // A stored period without an availability key, or any optional key, loads as Unavailable with no cap or note.
        let raw = r#"{"athletes": {"i900002": {"awayPeriods": [{"first": "2027-04-01", "last": "2027-04-02"}]}}}"#;
        let raw_periods: Vec<AwayPeriodRecord> = load(raw)
            .settings("i900002")
            .away_periods
            .iter()
            .map(|period| AwayPeriodRecord {
                id: None,
                ..period.clone()
            })
            .collect();
        assert_eq!(
            vec![AwayPeriodRecord {
                first: "2027-04-01".into(),
                last: "2027-04-02".into(),
                availability: "UNAVAILABLE".into(),
                max_minutes: None,
                note: None,
                id: None,
            }],
            raw_periods
        );
    }

    /// `PreferencesTest.a file written before away periods loads with none, and saving it again keeps every field it had (AC 7)`.
    #[test]
    fn a_file_written_before_away_periods_loads_with_none_and_saving_it_again_keeps_every_field_ac_7(
    ) {
        let legacy = r#"{"ownerAthleteId": "i900001", "coachedAthleteIds": ["i900002"],
         "athletes": {"i900002": {"volumeCeilingMeters": 80000.0, "hardEffortActivityIds": ["a17"],
                                  "injuryReports": [{"startDate": "2026-02-10", "note": "Sore calf"}],
                                  "rejectedFingerprints": ["rule-3:abc123"]}},
         "plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                           "requestedStartDate": "2026-01-05", "goalTimeSec": 3151, "origin": "GENERATED"}},
         "athleteNames": {"i900002": "Sam"},
         "display": {"units": "KILOMETRES", "theme": "DARK"}}"#;
        let loaded = load(legacy);
        let saved = save(&loaded);
        let settings = loaded.athletes.get("i900002").expect("i900002 is stored");
        assert!(settings.away_periods.is_empty());
        assert_eq!(Some(80_000.0), settings.volume_ceiling_meters);
        assert_eq!(
            IndexSet::from(["rule-3:abc123".to_string()]),
            settings.rejected_fingerprints
        );
        assert_eq!(
            Some(3_151),
            loaded
                .plans
                .get("700")
                .expect("700 is stored")
                .goal_time_sec
        );
        assert_eq!(
            DisplayPrefs {
                units: Some("KILOMETRES".into()),
                theme: "DARK".into(),
                form_display: "FOLLOW_INTERVALS".into(),
            },
            loaded.display
        );
        assert_eq!(loaded, load(&saved));
        let legacy_value: Value = serde_json::from_str(legacy).expect("the legacy file parses");
        let saved_value: Value = serde_json::from_str(&saved).expect("the saved file parses");
        assert_contains_all(&legacy_value, Some(&saved_value), "");
    }

    /// `PreferencesTest.a record with every intent field and a remembered race distance load back equal, a null cap included (AC 186, 188)`.
    #[test]
    fn a_record_with_every_intent_field_and_a_remembered_race_distance_load_back_equal_ac_186_188()
    {
        let record = PlanRecord {
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "SINGLES".into(),
            requested_start_date: Some("2027-03-10".into()),
            runs_per_week: Some(5),
            race_date: Some("2027-03-07".into()),
            race_distance_meters: Some(21_097.5),
            peak_ceiling: Some(25_200.0),
            basis: Some(ProgressionBasisRecord {
                current_volume: 21_600.0,
                recent_longest_run: None,
                current_volume_edited: false,
                recent_runs: Vec::new(),
            }),
            plan_type: "POST_RACE".into(),
            down_week_every: Some(4),
            down_week_indexes: vec![5, 10],
            replaced_longest_runs: IndexMap::from([(5, 5_400.0), (10, 6_000.0)]),
            stretches: vec![
                StretchRecord {
                    first: "2027-03-20".into(),
                    last: "2027-03-26".into(),
                    availability: "UNAVAILABLE".into(),
                    cap_sec: None,
                },
                StretchRecord {
                    first: "2027-04-02".into(),
                    last: "2027-04-03".into(),
                    availability: "LIMITED".into(),
                    cap_sec: Some(2_700),
                },
                StretchRecord {
                    first: "2027-04-04".into(),
                    last: "2027-04-04".into(),
                    availability: "LIMITED".into(),
                    cap_sec: None,
                },
            ],
            limited_weekdays: IndexMap::from([
                ("THURSDAY".to_string(), None),
                ("TUESDAY".to_string(), Some(1_800)),
            ]),
            run_days: Some(vec![
                "MONDAY".into(),
                "TUESDAY".into(),
                "THURSDAY".into(),
                "SATURDAY".into(),
                "SUNDAY".into(),
            ]),
            long_run_day: Some("SUNDAY".into()),
            levels: Some(WeekLevelsRecord {
                before_week_1: 21_600.0,
                weeks: vec![21_600.0, 21_600.0, 22_200.0],
                lead_in: None,
                before_lead_in: None,
            }),
            revised_from: Some(700),
            realigned_layoff: Some(DateRangeRecord {
                first: "2027-03-20".into(),
                last: "2027-03-26".into(),
            }),
            post_race_volume: Some(21_600.0),
            ..Default::default()
        };
        let choice = RaceDistanceChoiceRecord {
            distance_meters: 10_000.0,
            event_id: Some(101),
        };
        let prefs = AppPreferences {
            athletes: IndexMap::from([(
                "i900002".to_string(),
                AthleteSettings {
                    race_distance_choice: Some(choice.clone()),
                    ..Default::default()
                },
            )]),
            plans: IndexMap::from([("720".to_string(), record)]),
            ..Default::default()
        };
        let saved = save(&prefs);
        assert!(saved.contains("\"THURSDAY\": null"), "{saved}");
        let loaded = load(&saved);
        assert_eq!(prefs, loaded);
        assert_eq!(
            Some(choice),
            loaded.settings("i900002").race_distance_choice
        );
        assert_eq!(None, loaded.settings("i900003").race_distance_choice);
    }

    /// `PreferencesTest.a record and settings from before intents load as a Race plan with down weeks Off and no remembered distance (AC 187, 188)`.
    #[test]
    fn a_record_and_settings_from_before_intents_load_as_a_race_plan_with_down_weeks_off_ac_187_188(
    ) {
        let raw = r#"{"athletes": {"i900002": {"volumeCeilingMeters": 80000.0}},
         "plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                           "raceDate": "2026-05-03", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-01-05",
                           "runsPerWeek": 5, "origin": "GENERATED"}}}"#;
        let loaded = load(raw);
        let record = loaded.plans.get("700").expect("700 is stored");
        assert_eq!(
            PlanRecord {
                folder_id: 700,
                owner_id: "i900001".into(),
                athlete_id: "i900002".into(),
                method: "DANIELS".into(),
                race_date: Some("2026-05-03".into()),
                race_distance_meters: Some(21_097.5),
                requested_start_date: Some("2026-01-05".into()),
                runs_per_week: Some(5),
                ..Default::default()
            },
            *record
        );
        assert_eq!("RACE", record.plan_type);
        assert_eq!(None, record.down_week_every);
        assert!(
            record.down_week_indexes.is_empty()
                && record.stretches.is_empty()
                && record.limited_weekdays.is_empty()
        );
        assert_eq!(None, record.levels);
        assert_eq!(None, record.realigned_layoff);
        assert_eq!(None, loaded.settings("i900002").race_distance_choice);
    }

    /// `PreferencesTest.a moved event is kept with its athlete and read only for that athlete among their own event ids`.
    #[test]
    fn a_moved_event_is_kept_with_its_athlete_and_read_only_for_that_athlete_among_their_own_event_ids(
    ) {
        let record = PlanRecord {
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            moved_events: IndexMap::from([
                (
                    1,
                    MovedEventRecord {
                        workout_id: 10,
                        athlete_id: "i900002".into(),
                    },
                ),
                (
                    2,
                    MovedEventRecord {
                        workout_id: 20,
                        athlete_id: "i900003".into(),
                    },
                ),
                (
                    3,
                    MovedEventRecord {
                        workout_id: 30,
                        athlete_id: "i900002".into(),
                    },
                ),
            ]),
            ..Default::default()
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([("720".to_string(), record.clone())]),
            ..Default::default()
        };
        let loaded = load(&save(&prefs))
            .plans
            .get("720")
            .expect("720 is stored")
            .clone();
        assert_eq!(record, loaded);
        // Event 3 is not in the athlete's read, and event 2 is on another athlete's calendar.
        assert_eq!(
            IndexMap::from([(1, 10)]),
            loaded.moved_events_of("i900002", &[1, 2])
        );
        assert_eq!(
            IndexMap::from([(2, 20)]),
            loaded.moved_events_of("i900003", &[1, 2, 3])
        );
    }

    /// `PreferencesTest.a moved event stored with no athlete, by a development build, loads as no mapping`.
    #[test]
    fn a_moved_event_stored_with_no_athlete_by_a_development_build_loads_as_no_mapping() {
        let raw = r#"{"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
          "origin": "GENERATED", "movedEvents": {"9002": 3002, "9003": {"workoutId": 3003, "athleteId": "i900002"}}}}}"#;
        let loaded = load(raw);
        assert_eq!(
            IndexMap::from([(
                9003,
                MovedEventRecord {
                    workout_id: 3003,
                    athlete_id: "i900002".into()
                }
            )]),
            loaded.plans.get("720").expect("720 is stored").moved_events
        );
    }

    /// `PreferencesTest.move AC 112 a record from before moves loads with no moved workouts, deviations or events, and saves every field again`.
    #[test]
    fn move_ac_112_a_record_from_before_moves_loads_with_no_moved_workouts_deviations_or_events_and_saves_every_field_again(
    ) {
        let legacy = r#"{"plans": {
          "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
                  "raceDate": "2027-03-28", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-12-09",
                  "runsPerWeek": 5, "origin": "GENERATED", "taperWeeks": 3, "downWeekIndexes": [3]},
          "701": {"folderId": 701, "ownerId": "i900001", "athleteId": "i900003", "method": "SINGLES", "origin": "EXTERNAL"}
        }}"#;
        let plans = load(legacy).plans;
        for record in plans.values() {
            assert!(
                record.moved_workouts.is_empty()
                    && record.accepted_deviations.is_empty()
                    && record.moved_events.is_empty(),
                "{record:?}"
            );
        }
        assert_eq!(
            Some(3),
            plans.get("700").expect("700 is stored").taper_weeks
        );
        let saved_text = save(&load(legacy));
        assert_eq!(plans, load(&saved_text).plans);
        let saved: Value = serde_json::from_str(&saved_text).expect("the saved file parses");
        let before: Value = serde_json::from_str(legacy).expect("the legacy file parses");
        let saved_plans = saved["plans"].as_object().expect("plans is an object");
        let before_plans = before["plans"].as_object().expect("plans is an object");
        for id in ["700", "701"] {
            let fields = saved_plans.get(id).expect("the record is stored");
            let old = before_plans.get(id).expect("the record is in the legacy");
            assert_contains_all(old, Some(fields), &format!("plans.{id}"));
        }
    }

    /// `PreferencesTest.too-hard COR-1 a record's build peak, none included, loads back as saved, and one from before it loads without it`.
    #[test]
    fn too_hard_cor_1_a_record_s_build_peak_none_included_loads_back_as_saved_and_one_from_before_it_loads_without_it(
    ) {
        let records: IndexMap<String, PlanRecord> = IndexMap::from([
            (
                "0".to_string(),
                PlanRecord {
                    folder_id: 730,
                    owner_id: "i900001".into(),
                    athlete_id: "i900002".into(),
                    method: "DANIELS".into(),
                    build_peak_week: Some(0.0),
                    ..Default::default()
                },
            ),
            (
                "64373".to_string(),
                PlanRecord {
                    folder_id: 730,
                    owner_id: "i900001".into(),
                    athlete_id: "i900002".into(),
                    method: "DANIELS".into(),
                    build_peak_week: Some(64_373.76),
                    ..Default::default()
                },
            ),
        ]);
        let prefs = AppPreferences {
            plans: records.clone(),
            ..Default::default()
        };
        let saved = save(&prefs);
        assert_eq!(records, load(&saved).plans);
        let raw = r#"{"plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS"}}}"#;
        assert_eq!(
            None,
            load(raw)
                .plans
                .get("700")
                .expect("700 is stored")
                .build_peak_week
        );
    }

    /// `PreferencesTest.a record whose basis holds the retired established volume and recent injury loads without them`.
    #[test]
    fn a_record_whose_basis_holds_the_retired_established_volume_and_recent_injury_loads_without_them(
    ) {
        let raw = r#"{"plans": {"700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "basis": {"currentVolume": 16000.0, "establishedVolume": 20000.0, "recentInjury": true, "recentLongestRun": 6000.0}}}}"#;
        let basis = load(raw)
            .plans
            .get("700")
            .expect("700 is stored")
            .basis
            .clone();
        assert_eq!(
            Some(ProgressionBasisRecord {
                current_volume: 16000.0,
                recent_longest_run: Some(6000.0),
                current_volume_edited: false,
                recent_runs: Vec::new(),
            }),
            basis
        );
    }

    /// `PreferencesTest.move AC 109 and 110 a record's moved workouts and accepted deviations load back as saved`.
    #[test]
    fn move_ac_109_and_110_a_record_s_moved_workouts_and_accepted_deviations_load_back_as_saved() {
        let record = PlanRecord {
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            moved_workouts: IndexMap::from([
                (3001, "2026-12-09".to_string()),
                (3002, "2026-12-08".to_string()),
            ]),
            accepted_deviations: vec![
                AcceptedDeviationRecord {
                    workout_id: 3001,
                    date: "2026-12-09".into(),
                    label: "Back-to-back hard days".into(),
                    week_monday: None,
                    reason: "Track night moved".into(),
                    targets: IndexMap::new(),
                },
                AcceptedDeviationRecord {
                    workout_id: 3002,
                    date: "2026-12-08".into(),
                    label: "Long run within its share of each week".into(),
                    week_monday: Some("2026-12-07".into()),
                    reason: "Short week".into(),
                    targets: IndexMap::new(),
                },
            ],
            ..Default::default()
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([("720".to_string(), record.clone())]),
            ..Default::default()
        };
        let loaded = load(&save(&prefs));
        assert_eq!(
            record,
            loaded.plans.get("720").expect("720 is stored").clone()
        );
    }

    /// `PreferencesTest.availability AC 106 and 107 a record's deletions load back as saved, a record from before has none, a malformed one is dropped`.
    #[test]
    fn availability_ac_106_and_107_a_record_s_deletions_load_back_as_saved_a_record_from_before_has_none_a_malformed_one_is_dropped(
    ) {
        let record = PlanRecord {
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            deleted_workouts: IndexMap::from([
                (
                    3001,
                    DeletedWorkoutRecord {
                        date: "2026-12-09".into(),
                        athlete_id: "i900002".into(),
                        event_id: 9001,
                        state: deletion_state::COMPLETE.into(),
                        accepted: Vec::new(),
                    },
                ),
                (
                    3002,
                    DeletedWorkoutRecord {
                        date: "2026-12-10".into(),
                        athlete_id: "i900002".into(),
                        event_id: 9002,
                        state: deletion_state::PENDING.into(),
                        accepted: Vec::new(),
                    },
                ),
            ]),
            ..Default::default()
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([("720".to_string(), record.clone())]),
            ..Default::default()
        };
        let loaded = load(&save(&prefs));
        assert_eq!(
            record,
            loaded.plans.get("720").expect("720 is stored").clone()
        );

        let raw = r#"{"plans": {
          "700": {"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS"},
          "720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "origin": "GENERATED",
            "deletedWorkouts": {
              "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "EVENT_REMOVED"},
              "x": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "COMPLETE"},
              "3002": {"date": "2026-12-10", "athleteId": "i900002", "eventId": "9002", "state": "COMPLETE"},
              "3003": {"date": "2026-12-11", "athleteId": "i900002", "eventId": 9003, "state": "GONE"},
              "3004": {"date": "2026-12-12", "eventId": 9004, "state": "COMPLETE"},
              "3005": "not a deletion"
            }}},
         "athleteNames": {"i900002": "Bea"}}"#;

        let prefs = load(raw);

        assert!(prefs
            .plans
            .get("700")
            .expect("700 is stored")
            .deleted_workouts
            .is_empty());
        assert_eq!(
            IndexMap::from([(
                3001,
                DeletedWorkoutRecord {
                    date: "2026-12-09".into(),
                    athlete_id: "i900002".into(),
                    event_id: 9001,
                    state: deletion_state::EVENT_REMOVED.into(),
                    accepted: Vec::new(),
                }
            )]),
            prefs
                .plans
                .get("720")
                .expect("720 is stored")
                .deleted_workouts
        );
        assert_eq!(
            Some("Bea".to_string()),
            prefs.athlete_names.get("i900002").cloned()
        );
    }

    /// `PreferencesTest.availability SEC-2 a deletion whose date does not read as one is dropped, as is a malformed deviation it accepts`.
    #[test]
    fn availability_sec_2_a_deletion_whose_date_does_not_read_as_one_is_dropped_as_is_a_malformed_deviation_it_accepts(
    ) {
        let raw = r#"{"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "origin": "GENERATED",
          "deletedWorkouts": {
            "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "PENDING",
              "accepted": [
                {"workoutId": 3002, "date": "2026-12-10", "label": "Limited day", "reason": "Deleted workout"},
                {"workoutId": "3003", "date": "2026-12-10", "label": "Limited day", "reason": "Id as text"}
              ]},
            "3002": {"date": "", "athleteId": "i900002", "eventId": 9002, "state": "EVENT_REMOVED"},
            "3003": {"date": "2026-13-40", "athleteId": "i900002", "eventId": 9003, "state": "EVENT_REMOVED"},
            "3004": {"date": "2026-12-12", "athleteId": "i900002", "eventId": 9004, "state": "PENDING", "accepted": "none"}
          }}},
         "athleteNames": {"i900002": "Bea"}}"#;

        let prefs = load(raw);

        assert_eq!(
            IndexMap::from([(
                3001,
                DeletedWorkoutRecord {
                    date: "2026-12-09".into(),
                    athlete_id: "i900002".into(),
                    event_id: 9001,
                    state: deletion_state::PENDING.into(),
                    accepted: vec![AcceptedDeviationRecord {
                        workout_id: 3002,
                        date: "2026-12-10".into(),
                        label: "Limited day".into(),
                        week_monday: None,
                        reason: "Deleted workout".into(),
                        targets: IndexMap::new(),
                    }],
                }
            )]),
            prefs
                .plans
                .get("720")
                .expect("720 is stored")
                .deleted_workouts
        );
        assert_eq!(
            Some("Bea".to_string()),
            prefs.athlete_names.get("i900002").cloned()
        );
    }

    /// `PreferencesTest.a malformed moved workout or accepted deviation is left out, and the rest of the file loads`.
    #[test]
    fn a_malformed_moved_workout_or_accepted_deviation_is_left_out_and_the_rest_of_the_file_loads()
    {
        let raw = r#"{"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
          "origin": "GENERATED", "movedWorkouts": {"3001": "2026-12-09", "x": "2026-12-10", "3003": 4},
          "acceptedDeviations": [
            {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short"},
            {"workoutId": "3002", "date": "2026-12-09", "label": "Limited day", "reason": "Id as text"},
            {"workoutId": 3003, "date": "2026-12-09", "label": "Limited day"},
            {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad week", "weekMonday": 7},
            "not a deviation"
          ]}},
         "athleteNames": {"i900002": "Bea"}}"#;

        let prefs = load(raw);
        let record = prefs.plans.get("720").expect("720 is stored");

        assert_eq!(
            IndexMap::from([(3001, "2026-12-09".to_string())]),
            record.moved_workouts
        );
        assert_eq!(
            vec![AcceptedDeviationRecord {
                workout_id: 3001,
                date: "2026-12-09".into(),
                label: "Limited day".into(),
                week_monday: None,
                reason: "Kept short".into(),
                targets: IndexMap::new(),
            }],
            record.accepted_deviations
        );
        assert_eq!(
            Some("Bea".to_string()),
            prefs.athlete_names.get("i900002").cloned()
        );
    }

    /// `PreferencesTest.move C a deviation's rule targets load back as saved, and one with malformed targets is left out`.
    #[test]
    fn move_c_a_deviation_s_rule_targets_load_back_as_saved_and_one_with_malformed_targets_is_left_out(
    ) {
        let targeted = AcceptedDeviationRecord {
            workout_id: 3001,
            date: "2026-12-09".into(),
            label: "Limited day".into(),
            week_monday: None,
            reason: "Kept short".into(),
            targets: IndexMap::from([(3003, "2026-12-13".to_string())]),
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([(
                "720".to_string(),
                PlanRecord {
                    folder_id: 720,
                    owner_id: "i900001".into(),
                    athlete_id: "i900002".into(),
                    method: "DANIELS".into(),
                    accepted_deviations: vec![targeted.clone()],
                    ..Default::default()
                },
            )]),
            ..Default::default()
        };
        let saved = save(&prefs);
        assert_eq!(
            vec![targeted.clone()],
            load(&saved)
                .plans
                .get("720")
                .expect("720 is stored")
                .accepted_deviations
        );

        let raw = r#"{"plans": {"720": {"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS",
          "origin": "GENERATED", "acceptedDeviations": [
            {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short", "targets": {"3003": "2026-12-13"}},
            {"workoutId": 3002, "date": "2026-12-09", "label": "Limited day", "reason": "Bad id", "targets": {"x": "2026-12-13"}},
            {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad date", "targets": {"3003": 13}},
            {"workoutId": 3005, "date": "2026-12-09", "label": "Limited day", "reason": "Not a map", "targets": [3003]}
          ]}}}"#;
        assert_eq!(
            vec![targeted],
            load(raw)
                .plans
                .get("720")
                .expect("720 is stored")
                .accepted_deviations
        );
    }

    /// `PreferencesTest.a stored origin is always written and read back as stored, whatever the record's other fields`.
    #[test]
    fn a_stored_origin_is_always_written_and_read_back_as_stored_whatever_the_record_s_other_fields(
    ) {
        let generated = PlanRecord {
            folder_id: 710,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            ..Default::default()
        };
        let external = PlanRecord {
            folder_id: 711,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            requested_start_date: Some("2026-01-05".into()),
            origin: plan_origin::EXTERNAL.into(),
            ..Default::default()
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([
                ("710".to_string(), generated.clone()),
                ("711".to_string(), external.clone()),
            ]),
            ..Default::default()
        };
        let saved = save(&prefs);
        assert_eq!(2, saved.matches("\"origin\"").count(), "{saved}");
        assert_eq!(
            IndexMap::from([
                ("710".to_string(), generated),
                ("711".to_string(), external),
            ]),
            load(&saved).plans
        );
    }

    /// `PreferencesTest.the preferences model has no field that could hold the api key or a raw payload`
    /// (AC 19, preferences half). Kotlin walks the serializer descriptors and asserts every field name
    /// and every descriptor kind; Rust has no reflection, so the mirror encodes a fully populated
    /// preference tree and collects every JSON key it writes. The kind check is structurally
    /// guaranteed: every field of every record is a concrete `String`, number, `bool`, `Option`,
    /// `Vec`, `IndexMap`, `IndexSet` or nested record, so no field can hold arbitrary JSON.
    #[test]
    fn the_preferences_model_has_no_field_that_could_hold_the_api_key_or_a_raw_payload() {
        let encoded =
            serde_json::to_value(fully_populated_preferences()).expect("every field encodes");
        let mut field_names = Vec::new();
        collect_keys(&encoded, &mut field_names);
        for required in ["ownerAthleteId", "rejectedFingerprints"] {
            assert!(
                field_names.contains(&required.to_string()),
                "{field_names:?}"
            );
        }
        for name in &field_names {
            let lower = name.to_lowercase();
            for secret in ["api", "key", "secret", "token", "credential"] {
                assert!(!lower.contains(secret), "{name} could hold the {secret}");
            }
        }
    }

    /// A preference tree with every field of every record set to a value its `skip_serializing_if`
    /// does not skip, so the encoded JSON holds every declared field name.
    fn fully_populated_preferences() -> AppPreferences {
        AppPreferences {
            owner_athlete_id: Some("i900001".into()),
            coached_athlete_ids: vec!["i900002".to_string()],
            athletes: IndexMap::from([(
                "i900002".to_string(),
                AthleteSettings {
                    volume_ceiling_meters: Some(30_000.0),
                    volume_ceiling_seconds: Some(3_600.0),
                    hard_effort_activity_ids: IndexSet::from(["act-1".to_string()]),
                    manual_race_results: vec![ManualRaceRecord {
                        date: "2026-10-17".into(),
                        distance_meters: 10_000.0,
                        time_seconds: 3_602.0,
                    }],
                    injury_reports: vec![InjuryReportRecord {
                        start_date: "2026-11-01".into(),
                        note: "Arch".into(),
                        resolved_on: Some("2026-11-10".into()),
                    }],
                    rejected_fingerprints: IndexSet::from(["rule-3:abc123".to_string()]),
                    away_periods: vec![AwayPeriodRecord {
                        first: "2027-03-10".into(),
                        last: "2027-03-12".into(),
                        availability: "LIMITED".into(),
                        max_minutes: Some(45),
                        note: Some("Conference".into()),
                        id: Some("e9238994-b6e5-3254-b8e2-32d8d435cf39".into()),
                    }],
                    race_distance_choice: Some(RaceDistanceChoiceRecord {
                        distance_meters: 5_000.0,
                        event_id: Some(9_001),
                    }),
                },
            )]),
            plans: IndexMap::from([("720".to_string(), fully_populated_plan())]),
            athlete_names: IndexMap::from([("i900002".to_string(), "Bea".to_string())]),
            display: DisplayPrefs {
                units: Some("MILES".into()),
                theme: "LIGHT".into(),
                form_display: "ABSOLUTE".into(),
            },
            oauth_sign_in: true,
        }
    }

    /// [`fully_populated_preferences`]'s plan: every [`PlanRecord`] field at a value its
    /// `skip_serializing_if` does not skip.
    fn fully_populated_plan() -> PlanRecord {
        PlanRecord {
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            race_date: Some("2027-03-28".into()),
            race_distance_meters: Some(21_097.5),
            requested_start_date: Some("2026-12-09".into()),
            runs_per_week: Some(5),
            peak_ceiling: Some(30.0),
            basis: Some(ProgressionBasisRecord {
                current_volume: 16_000.0,
                recent_longest_run: Some(6_000.0),
                current_volume_edited: true,
                recent_runs: vec![RunVolumeRecord {
                    date: "2026-11-20".into(),
                    volume: 8_000.0,
                }],
            }),
            goal_time_sec: Some(3_300),
            goal_before_layoff: Some(GoalBeforeLayoffRecord {
                layoff_start: "2026-12-07".into(),
                goal_time_sec: 3_300,
                layoff_last: Some("2026-12-13".into()),
            }),
            origin: plan_origin::EXTERNAL.into(),
            plan_type: "BASE".into(),
            taper_weeks: Some(3),
            down_week_every: Some(2),
            down_week_indexes: vec![3],
            replaced_longest_runs: IndexMap::from([(1, 10_000.0)]),
            replaced_volumes: IndexMap::from([(1, 20_000.0)]),
            stretches: vec![StretchRecord {
                first: "2027-03-10".into(),
                last: "2027-03-12".into(),
                availability: "LIMITED".into(),
                cap_sec: Some(2_700),
            }],
            limited_weekdays: IndexMap::from([("SAT".to_string(), Some(1))]),
            run_caps: Some(IndexMap::from([("TUE".to_string(), 10.0)])),
            run_days: Some(vec!["TUE".to_string()]),
            long_run_day: Some("SAT".to_string()),
            levels: Some(WeekLevelsRecord {
                before_week_1: 20.0,
                weeks: vec![21.0],
                lead_in: Some(19.0),
                before_lead_in: Some(18.0),
            }),
            revised_from: Some(719),
            realigned_layoff: Some(DateRangeRecord {
                first: "2026-12-07".into(),
                last: "2026-12-13".into(),
            }),
            post_race_volume: Some(5_000.0),
            moved_events: IndexMap::from([(
                1,
                MovedEventRecord {
                    workout_id: 10,
                    athlete_id: "i900002".into(),
                },
            )]),
            moved_workouts: IndexMap::from([(3_001, "2026-12-09".to_string())]),
            accepted_deviations: vec![AcceptedDeviationRecord {
                workout_id: 3_001,
                date: "2026-12-09".into(),
                label: "Limited day".into(),
                week_monday: Some("2026-12-07".into()),
                reason: "Kept short".into(),
                targets: IndexMap::from([(3_003, "2026-12-13".to_string())]),
            }],
            build_peak_week: Some(64_373.76),
            built_on: Some("2026-12-01".into()),
            paces_estimated: true,
            distance_unit: Some("KM".into()),
            walks_counted: Some(false),
            deleted_workouts: IndexMap::from([(
                3_001,
                DeletedWorkoutRecord {
                    date: "2026-12-09".into(),
                    athlete_id: "i900002".into(),
                    event_id: 9_001,
                    state: deletion_state::PENDING.into(),
                    accepted: vec![AcceptedDeviationRecord {
                        workout_id: 3_002,
                        date: "2026-12-10".into(),
                        label: "Limited day".into(),
                        week_monday: None,
                        reason: "Deleted workout".into(),
                        targets: IndexMap::new(),
                    }],
                },
            )]),
            daniels_max_run_meters: Some(21_097.5),
            guard_held_weeks: vec![3],
            volume_ceiling_meters: Some(30_000.0),
            volume_ceiling_seconds: Some(3_600.0),
            volume_ceiling_meters_configured: true,
            volume_ceiling_seconds_configured: true,
            fitness_anchor: Some(FitnessAnchorRecord {
                source: "race".into(),
                date: "2026-10-17".into(),
                distance_meters: 10_000.0,
                time_seconds: 3_602.0,
                vdot: 32.3,
                activity_id: Some("act-9".into()),
                projected: true,
            }),
            shared_details_pending: IndexSet::from(["goal".to_string()]),
            shared_details_baseline: Some(SharedPlanDetailsBaseline {
                goal_time_sec: Some(3_300),
                goal_before_layoff: Some(GoalBeforeLayoffRecord {
                    layoff_start: "2026-12-07".into(),
                    goal_time_sec: 3_300,
                    layoff_last: None,
                }),
                volume_ceiling_meters: Some(30_000.0),
                volume_ceiling_meters_configured: true,
                volume_ceiling_seconds: Some(3_600.0),
                volume_ceiling_seconds_configured: true,
            }),
            shared_details_notice: true,
            browser_history_started_on: Some("2026-12-01".into()),
        }
    }

    /// Every object key at any depth of `value`, as Kotlin's descriptor walk collects element names.
    fn collect_keys(value: &Value, out: &mut Vec<String>) {
        match value {
            Value::Object(fields) => {
                for (key, value) in fields {
                    out.push(key.clone());
                    collect_keys(value, out);
                }
            }
            Value::Array(items) => {
                for item in items {
                    collect_keys(item, out);
                }
            }
            _ => {}
        }
    }
}
