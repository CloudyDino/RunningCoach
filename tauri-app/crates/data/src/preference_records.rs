//! The stored-preference records: everything the app persists locally, read and written as one
//! JSON document inside a [`crate::stored_state::StoredState`] envelope. The API key is never part
//! of it (it lives in the app layer's secret store), and no field here can hold one (pinned by the
//! mirrored model test).
//!
//! The formats are the new app's own, with no compatibility with anything the Kotlin app stored
//! (slice 11 K1). There is one serde policy: every field is written, a null one as `null`, and an
//! absent optional field reads as `None`; persisted dates are `NaiveDate` values whose serde form is
//! canonical ISO text. Every float is written through [`crate::finite`],
//! refusing NaN and the infinities rather than serde_json's silent `null`.
//!
//! The records decode with derived serde. A malformed nested `movedEvents`, `movedWorkouts`,
//! `acceptedDeviations` or `deletedWorkouts` entry is an error, not dropped: the whole record is
//! [`crate::stored_state::StoreError::Corrupt`], so a corrupt safety record routes to recovery
//! rather than being silently repaired.
//!
//! Kotlin's `Map`/`Set` are insertion-ordered (`LinkedHashMap`/`LinkedHashSet`); the mirrors are
//! [`IndexMap`]/[`IndexSet`], so a record re-encodes its maps and sets in the order it read or
//! built them. Remove entries with `shift_remove`, which keeps the rest in order as Kotlin's
//! `map - key` does.

use chrono::NaiveDate;
use indexmap::{IndexMap, IndexSet};

use serde::{Deserialize, Serialize};

use crate::finite;

/// Everything the app persists locally; the API key is never part of it (it lives in the app
/// layer's secret store). `Default` is derived: every Kotlin data-class default here (null, empty
/// list/map, `DisplayPrefs()`, false) is exactly the field type's own default.
#[derive(Clone, Debug, PartialEq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppPreferences {
    #[serde(default)]
    pub owner_athlete_id: Option<String>,
    #[serde(default)]
    pub coached_athlete_ids: Vec<String>,
    /// Keyed by athlete id.
    #[serde(default)]
    pub athletes: IndexMap<String, AthleteSettings>,
    /// Keyed by plan folder id.
    #[serde(default)]
    pub plans: IndexMap<String, PlanRecord>,
    /// Athlete display names from `GET /athlete/{id}`, keyed by athlete id; a cache, refreshed on
    /// every connect.
    #[serde(default)]
    pub athlete_names: IndexMap<String, String>,
    #[serde(default)]
    pub display: DisplayPrefs,
    #[serde(default)]
    pub oauth_sign_in: bool,
}

impl AppPreferences {
    /// [`AppPreferences::athletes`]'s stored settings for `athlete_id`, the defaults when none are
    /// stored.
    pub fn settings(&self, athlete_id: &str) -> AthleteSettings {
        self.athletes.get(athlete_id).cloned().unwrap_or_default()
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
    #[serde(default)]
    pub units: Option<String>,
    #[serde(default = "default_system_theme")]
    pub theme: String,
    #[serde(default = "default_follow_intervals")]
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
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_meters: Option<f64>,
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_seconds: Option<f64>,
    #[serde(default)]
    pub hard_effort_activity_ids: IndexSet<String>,
    #[serde(default)]
    pub manual_race_results: Vec<ManualRaceRecord>,
    #[serde(default)]
    pub rejected_fingerprints: IndexSet<String>,
    #[serde(default)]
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
    #[serde(default)]
    pub event_id: Option<i64>,
}

/// A race result entered by hand; `date` is `YYYY-MM-DD`.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManualRaceRecord {
    pub date: NaiveDate,
    #[serde(serialize_with = "finite::value")]
    pub distance_meters: f64,
    #[serde(serialize_with = "finite::value")]
    pub time_seconds: f64,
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

fn default_system_theme() -> String {
    "SYSTEM".to_string()
}

fn default_follow_intervals() -> String {
    "FOLLOW_INTERVALS".to_string()
}

fn default_plan_origin() -> String {
    plan_origin::GENERATED.to_string()
}

fn default_race_plan_type() -> String {
    PlanRecord::RACE_PLAN_TYPE.to_string()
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
/// record from before it reads as: a Race plan with down weeks Off and nothing else (AC 187). A
/// malformed nested entry is an error, not dropped ([`crate::stored_state::StoreError::Corrupt`]).
/// `moved_events` maps each calendar event a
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
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PlanRecord {
    #[serde(rename = "recordSchemaVersion")]
    pub record_schema_version: u32,
    pub folder_id: i64,
    pub owner_id: String,
    pub athlete_id: String,
    pub method: String,
    #[serde(default)]
    pub race_date: Option<NaiveDate>,
    #[serde(serialize_with = "finite::option", default)]
    pub race_distance_meters: Option<f64>,
    #[serde(default)]
    pub requested_start_date: Option<NaiveDate>,
    #[serde(default)]
    pub runs_per_week: Option<i32>,
    #[serde(serialize_with = "finite::option", default)]
    pub peak_ceiling: Option<f64>,
    #[serde(default)]
    pub basis: Option<ProgressionBasisRecord>,
    #[serde(default)]
    pub goal_time_sec: Option<i32>,
    #[serde(default)]
    pub goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    #[serde(default = "default_plan_origin")]
    pub origin: String,
    #[serde(default = "default_race_plan_type")]
    pub plan_type: String,
    #[serde(default)]
    pub taper_weeks: Option<i32>,
    #[serde(default)]
    pub down_week_every: Option<i32>,
    #[serde(default)]
    pub down_week_indexes: Vec<i32>,
    #[serde(serialize_with = "finite::map", default)]
    pub replaced_longest_runs: IndexMap<i64, f64>,
    #[serde(serialize_with = "finite::map", default)]
    pub replaced_volumes: IndexMap<i64, f64>,
    #[serde(default)]
    pub stretches: Vec<StretchRecord>,
    #[serde(default)]
    pub limited_weekdays: IndexMap<String, Option<i32>>,
    #[serde(serialize_with = "finite::option_map", default)]
    pub run_caps: Option<IndexMap<NaiveDate, f64>>,
    #[serde(default)]
    pub run_days: Option<Vec<String>>,
    #[serde(default)]
    pub long_run_day: Option<String>,
    #[serde(default)]
    pub levels: Option<WeekLevelsRecord>,
    #[serde(default)]
    pub revised_from: Option<i64>,
    #[serde(default)]
    pub realigned_layoff: Option<DateRangeRecord>,
    #[serde(serialize_with = "finite::option", default)]
    pub post_race_volume: Option<f64>,
    #[serde(default)]
    pub moved_events: IndexMap<i64, MovedEventRecord>,
    #[serde(default)]
    pub moved_workouts: IndexMap<i64, NaiveDate>,
    #[serde(default)]
    pub accepted_deviations: Vec<AcceptedDeviationRecord>,
    #[serde(serialize_with = "finite::option", default)]
    pub build_peak_week: Option<f64>,
    #[serde(default)]
    pub built_on: Option<NaiveDate>,
    #[serde(default)]
    pub paces_estimated: bool,
    /// The unit the plan is written in (QA-6): `KM`, or null for miles, as every plan written before
    /// units were stored is.
    #[serde(default)]
    pub distance_unit: Option<String>,
    /// Whether the plan's volume counts its walks' distance (COR-1): `false` for a plan generated
    /// since QA-24, sized in running distance; null in a record from before, whose runs were sized
    /// with their walk backs counted, as they are read. A revised or shifted plan keeps its replaced
    /// plan's, as it keeps its workouts.
    #[serde(default)]
    pub walks_counted: Option<bool>,
    #[serde(default)]
    pub deleted_workouts: IndexMap<i64, DeletedWorkoutRecord>,
    /// A Daniels plan's longest run in metres, which rule 2 judges its long runs by
    /// (`PlanIntent.danielsMaxRun`); null for every other plan and in a record from before it.
    #[serde(serialize_with = "finite::option", default)]
    pub daniels_max_run_meters: Option<f64>,
    /// The weeks the spike guard held under their build (`PlanIntent.guardHeldWeeks`); absent when
    /// none, so a record of a plan the guard held no week of reads as one from before it.
    #[serde(default)]
    pub guard_held_weeks: Vec<i32>,
    /// A plan-specific override, shared in folder details; null for the method's default.
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_meters: Option<f64>,
    /// A plan-specific override, shared in folder details; null for the method's default.
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_seconds: Option<f64>,
    /// Distinguishes an explicitly cleared plan override from an older plan with no shared setting.
    pub volume_ceiling_meters_configured: bool,
    /// Distinguishes an explicitly cleared plan override from an older plan with no shared setting.
    pub volume_ceiling_seconds_configured: bool,
    /// The fitness anchor whose VDOT supplied this plan's paces; null in older and external plans.
    #[serde(default)]
    pub fitness_anchor: Option<FitnessAnchorRecord>,
    /// Shared-field edits not yet confirmed in the folder; device-local and never copied into the
    /// shared block.
    #[serde(default)]
    pub shared_details_pending: IndexSet<String>,
    /// Last shared goal and ceiling values seen on this device, for detecting remote and local edits.
    #[serde(default)]
    pub shared_details_baseline: Option<SharedPlanDetailsBaseline>,
    /// Whether shared details conflict with pending local changes.
    #[serde(default)]
    pub shared_details_notice: bool,
}

/// The Kotlin data class's defaults: every optional field null or empty, `origin` [`plan_origin::GENERATED`]
/// and `plan_type` [`PlanRecord::RACE_PLAN_TYPE`], so a record constructed with a few fields reads
/// as the tests' `PlanRecord(folderId = ..., ownerId = ..., athleteId = ..., method = ..., ...)`.
impl Default for PlanRecord {
    fn default() -> Self {
        Self {
            record_schema_version: Self::RECORD_SCHEMA_VERSION,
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
        }
    }
}

impl PlanRecord {
    /// The independently versioned local record embedded in [`AppPreferences::plans`].
    pub const RECORD_SCHEMA_VERSION: u32 = 1;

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

    /// Structural and safety invariants owned by the local record schema. Domain-specific
    /// interpretation remains in `runningcoach-app`.
    pub fn validate_schema(&self) -> Result<(), String> {
        if self.record_schema_version != Self::RECORD_SCHEMA_VERSION {
            return Err("the plan record uses an unsupported schema".to_string());
        }
        if self.folder_id <= 0
            || self.owner_id.trim().is_empty()
            || self.athlete_id.trim().is_empty()
            || !matches!(self.method.as_str(), "DANIELS" | "SINGLES")
            || !matches!(
                self.origin.as_str(),
                plan_origin::GENERATED | plan_origin::EXTERNAL
            )
            || !matches!(
                self.plan_type.as_str(),
                "RACE" | "BASE" | "MAINTENANCE" | "POST_RACE"
            )
            || self
                .distance_unit
                .as_deref()
                .is_some_and(|unit| !matches!(unit, "MI" | "KM"))
        {
            return Err("the plan record identity or intent is invalid".to_string());
        }
        let finite_nonnegative =
            |value: Option<f64>| value.is_none_or(|value| value.is_finite() && value >= 0.0);
        if !finite_nonnegative(self.race_distance_meters)
            || !finite_nonnegative(self.peak_ceiling)
            || !finite_nonnegative(self.volume_ceiling_meters)
            || !finite_nonnegative(self.volume_ceiling_seconds)
            || !finite_nonnegative(self.post_race_volume)
            || !finite_nonnegative(self.build_peak_week)
            || self
                .daniels_max_run_meters
                .is_some_and(|value| !value.is_finite() || value <= 0.0)
            || self.goal_time_sec.is_some_and(|value| value <= 0)
            || self.volume_ceiling_meters.is_some() && !self.volume_ceiling_meters_configured
            || self.volume_ceiling_seconds.is_some() && !self.volume_ceiling_seconds_configured
            || self.fitness_anchor.as_ref().is_some_and(|anchor| {
                anchor.source.trim().is_empty()
                    || anchor.distance_meters <= 0.0
                    || !anchor.distance_meters.is_finite()
                    || anchor.time_seconds <= 0.0
                    || !anchor.time_seconds.is_finite()
                    || anchor.vdot <= 0.0
                    || !anchor.vdot.is_finite()
                    || anchor.activity_id.as_deref().is_some_and(str::is_empty)
            })
        {
            return Err("the plan record value is invalid".to_string());
        }
        if self.stretches.iter().any(|stretch| {
            stretch.first > stretch.last
                || !matches!(stretch.availability.as_str(), "LIMITED" | "UNAVAILABLE")
                || stretch.cap_sec.is_some_and(|cap| cap < 0)
        }) || self
            .realigned_layoff
            .as_ref()
            .is_some_and(|range| range.first > range.last)
            || self.goal_before_layoff.as_ref().is_some_and(|goal| {
                goal.goal_time_sec <= 0
                    || goal
                        .layoff_last
                        .is_some_and(|last| last < goal.layoff_start)
            })
            || self.basis.as_ref().is_some_and(|basis| {
                !basis.current_volume.is_finite()
                    || basis.current_volume < 0.0
                    || basis
                        .recent_longest_run
                        .is_some_and(|value| !value.is_finite() || value < 0.0)
                    || basis
                        .recent_runs
                        .iter()
                        .any(|run| !run.volume.is_finite() || run.volume <= 0.0)
            })
            || self.levels.as_ref().is_some_and(|levels| {
                [
                    Some(levels.before_week_1),
                    levels.lead_in,
                    levels.before_lead_in,
                ]
                .into_iter()
                .flatten()
                .chain(levels.weeks.iter().copied())
                .any(|value| !value.is_finite() || value < 0.0)
            })
            || self.run_caps.as_ref().is_some_and(|caps| {
                caps.values()
                    .any(|value| !value.is_finite() || *value < 0.0)
            })
            || self
                .moved_events
                .values()
                .any(|moved| moved.athlete_id.trim().is_empty() || moved.workout_id <= 0)
            || self.accepted_deviations.iter().any(|deviation| {
                deviation.workout_id <= 0
                    || deviation.label.trim().is_empty()
                    || deviation
                        .week_monday
                        .is_some_and(|week| week > deviation.date)
            })
            || self.deleted_workouts.values().any(|deleted| {
                deleted.athlete_id.trim().is_empty()
                    || deleted.event_id <= 0
                    || !deletion_state::ALL.contains(&deleted.state.as_str())
            })
        {
            return Err("the plan record contains an invalid value".to_string());
        }
        Ok(())
    }

    /// Whether the folder is verified as an external plan (rule differences INFO); any origin but
    /// [`plan_origin::GENERATED`] is.
    pub fn external(&self) -> bool {
        self.origin != plan_origin::GENERATED
    }

    /// The goal race's date: a Race plan's `race_date`; null for any other plan, a Post-race plan's
    /// being the race behind it.
    pub fn goal_race_date(&self) -> Option<NaiveDate> {
        if self.plan_type == Self::RACE_PLAN_TYPE {
            self.race_date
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
    pub date: NaiveDate,
    #[serde(serialize_with = "finite::value")]
    pub distance_meters: f64,
    #[serde(serialize_with = "finite::value")]
    pub time_seconds: f64,
    #[serde(serialize_with = "finite::value")]
    pub vdot: f64,
    #[serde(default)]
    pub activity_id: Option<String>,
    #[serde(default)]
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
    pub date: NaiveDate,
    pub label: String,
    #[serde(default)]
    pub week_monday: Option<NaiveDate>,
    pub reason: String,
    #[serde(default)]
    pub targets: IndexMap<i64, NaiveDate>,
}

/// A deleted workout of [`PlanRecord::deleted_workouts`]: dated `date` (`YYYY-MM-DD`) on athlete
/// `athlete_id`'s calendar, whose calendar event was `event_id`, and how far its deletion got
/// (`state`). A [`deletion_state::PENDING`] one holds the deviations its confirmed check accepts
/// (`accepted`, AC 110), stored with the plan's once the event is gone, whichever read finds that out
/// (COR-3); a later state holds none.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeletedWorkoutRecord {
    pub date: NaiveDate,
    pub athlete_id: String,
    pub event_id: i64,
    pub state: String,
    #[serde(default)]
    pub accepted: Vec<AcceptedDeviationRecord>,
}

/// The days `first` through `last` (`YYYY-MM-DD`), as `DateStretch` holds them.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DateRangeRecord {
    pub first: NaiveDate,
    pub last: NaiveDate,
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
    #[serde(serialize_with = "finite::option", default)]
    pub lead_in: Option<f64>,
    #[serde(serialize_with = "finite::option", default)]
    pub before_lead_in: Option<f64>,
}

/// A dated stretch of availability a generated plan was built around, away or limited: `first`
/// through `last` (`YYYY-MM-DD`), `availability` `UNAVAILABLE` or `LIMITED`, and a limited span's cap
/// in seconds, null for none (SPEC AC 185).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StretchRecord {
    pub first: NaiveDate,
    pub last: NaiveDate,
    pub availability: String,
    #[serde(default)]
    pub cap_sec: Option<i32>,
}

/// The goal in seconds from before the layoff of `layoff_start` through `layoff_last`
/// (`YYYY-MM-DD`) moved it (`GoalBeforeLayoff`); a record without `layoff_last` stands for its first
/// day only.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GoalBeforeLayoffRecord {
    pub layoff_start: NaiveDate,
    pub goal_time_sec: i32,
    #[serde(default)]
    pub layoff_last: Option<NaiveDate>,
}

/// Last shared goal and ceiling values seen by this device; never copied to the plan folder.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SharedPlanDetailsBaseline {
    #[serde(default)]
    pub goal_time_sec: Option<i32>,
    #[serde(default)]
    pub goal_before_layoff: Option<GoalBeforeLayoffRecord>,
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_meters: Option<f64>,
    pub volume_ceiling_meters_configured: bool,
    #[serde(serialize_with = "finite::option", default)]
    pub volume_ceiling_seconds: Option<f64>,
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
/// a current volume the user typed.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProgressionBasisRecord {
    #[serde(serialize_with = "finite::value")]
    pub current_volume: f64,
    #[serde(serialize_with = "finite::option", default)]
    pub recent_longest_run: Option<f64>,
    #[serde(default)]
    pub current_volume_edited: bool,
    #[serde(default)]
    pub recent_runs: Vec<RunVolumeRecord>,
}

/// One comparable completed run retained for the generated plan's initial rolling spike window.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RunVolumeRecord {
    pub date: NaiveDate,
    #[serde(serialize_with = "finite::value")]
    pub volume: f64,
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn date(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).expect("a real date")
    }

    fn stored_date(text: &str) -> NaiveDate {
        text.parse().expect("a valid stored date")
    }

    /// The store's write encoding.
    fn save(prefs: &AppPreferences) -> String {
        serde_json::to_string_pretty(prefs).expect("a record always encodes")
    }

    /// `PreferencesStore.load`: decodes `text`.
    fn load(text: &str) -> AppPreferences {
        serde_json::from_str(text).expect("a stored record always decodes")
    }

    /// Every field of `expected`, at any depth, is in `actual` with the same value (PreferencesTest's
    /// `assertContainsAll`). Arrays recurse element-wise when they hold the same number of items, so
    /// a saved record that writes a field the legacy one left out (a `null` the new policy always
    /// writes) still counts as containing every field the legacy one had.
    fn assert_contains_all(expected: &Value, actual: Option<&Value>, path: &str) {
        match (expected, actual) {
            (Value::Object(expected_fields), Some(Value::Object(actual_fields))) => {
                for (key, value) in expected_fields {
                    assert_contains_all(value, actual_fields.get(key), &format!("{path}.{key}"));
                }
            }
            (Value::Array(expected_items), Some(Value::Array(actual_items)))
                if expected_items.len() == actual_items.len() =>
            {
                for (expected_item, actual_item) in expected_items.iter().zip(actual_items) {
                    assert_contains_all(expected_item, Some(actual_item), path);
                }
            }
            _ => assert_eq!(Some(expected), actual, "{path}"),
        }
    }

    #[test]
    fn configured_bools_are_required_while_anchor_and_guard_keep_their_product_defaults() {
        let valid = r#"{"recordSchemaVersion":1,"folderId":700,"ownerId":"owner","athleteId":"athlete","method":"DANIELS",
          "volumeCeilingMetersConfigured":false,"volumeCeilingSecondsConfigured":false}"#;
        let plan: PlanRecord =
            serde_json::from_str(valid).expect("the configured flags are present");
        assert_eq!(None, plan.fitness_anchor);
        assert!(plan.guard_held_weeks.is_empty());

        for invalid in [
            r#"{"recordSchemaVersion":1,"folderId":700,"ownerId":"owner","athleteId":"athlete","method":"DANIELS","volumeCeilingSecondsConfigured":false}"#,
            r#"{"recordSchemaVersion":1,"folderId":700,"ownerId":"owner","athleteId":"athlete","method":"DANIELS","volumeCeilingMetersConfigured":false}"#,
        ] {
            assert!(serde_json::from_str::<PlanRecord>(invalid).is_err());
        }

        let baseline =
            r#"{"volumeCeilingMetersConfigured":false,"volumeCeilingSecondsConfigured":false}"#;
        let baseline: SharedPlanDetailsBaseline =
            serde_json::from_str(baseline).expect("the baseline flags are present");
        assert_eq!(None, baseline.goal_time_sec);
        for invalid in [
            r#"{"volumeCeilingSecondsConfigured":false}"#,
            r#"{"volumeCeilingMetersConfigured":false}"#,
        ] {
            assert!(serde_json::from_str::<SharedPlanDetailsBaseline>(invalid).is_err());
        }
    }

    /// The durable move and deletion safety records round-trip.
    #[test]
    fn safety_records_round_trip() {
        let preferences = AppPreferences {
            owner_athlete_id: Some("i1".into()),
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
                    moved_workouts: IndexMap::from([(10, date(2026, 2, 1))]),
                    accepted_deviations: vec![AcceptedDeviationRecord {
                        workout_id: 10,
                        date: date(2026, 2, 1),
                        label: "rule".into(),
                        week_monday: None,
                        reason: "reason".into(),
                        targets: IndexMap::new(),
                    }],
                    deleted_workouts: IndexMap::from([(
                        11,
                        DeletedWorkoutRecord {
                            date: date(2026, 2, 2),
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
        };
        let encoded = save(&preferences);
        assert_eq!(preferences, load(&encoded));
    }

    /// A mixed legacy-shaped record keeps its current fields through save and load.
    #[test]
    fn a_mixed_record_round_trips_and_keeps_every_current_field() {
        let legacy = r#"{"ownerAthleteId": "i900001", "coachedAthleteIds": ["i900002"],
         "athletes": {"i900002": {"volumeCeilingMeters": 80000.0, "hardEffortActivityIds": ["a17"],
                                  "rejectedFingerprints": ["rule-3:abc123"]}},
         "plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
                           "requestedStartDate": "2026-01-05", "goalTimeSec": 3151, "origin": "GENERATED"
                           }},
         "athleteNames": {"i900002": "Sam"},
         "display": {"units": "KILOMETRES", "theme": "DARK"}}"#;
        let loaded = load(legacy);
        let saved = save(&loaded);
        let settings = loaded.athletes.get("i900002").expect("i900002 is stored");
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
            requested_start_date: Some(stored_date("2027-03-10")),
            runs_per_week: Some(5),
            race_date: Some(stored_date("2027-03-07")),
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
                    first: stored_date("2027-03-20"),
                    last: stored_date("2027-03-26"),
                    availability: "UNAVAILABLE".into(),
                    cap_sec: None,
                },
                StretchRecord {
                    first: stored_date("2027-04-02"),
                    last: stored_date("2027-04-03"),
                    availability: "LIMITED".into(),
                    cap_sec: Some(2_700),
                },
                StretchRecord {
                    first: stored_date("2027-04-04"),
                    last: stored_date("2027-04-04"),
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
                first: stored_date("2027-03-20"),
                last: stored_date("2027-03-26"),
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
         "plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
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
                race_date: Some(stored_date("2026-05-03")),
                race_distance_meters: Some(21_097.5),
                requested_start_date: Some(stored_date("2026-01-05")),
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

    /// Slice 11 K1 (C8): a moved event stored with no athlete, by a development build, is no longer
    /// dropped. The derived decoder refuses the whole record, so the malformed entry routes to
    /// recovery instead of silently disappearing.
    #[test]
    fn a_moved_event_stored_with_no_athlete_by_a_development_build_is_rejected() {
        let raw = r#"{"plans": {"720": {"recordSchemaVersion":1,"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
          "origin": "GENERATED", "movedEvents": {"9002": 3002, "9003": {"workoutId": 3003, "athleteId": "i900002"}}}}}"#;
        assert!(
            serde_json::from_str::<AppPreferences>(raw).is_err(),
            "a bare workout id where a moved event belongs is corrupt"
        );
    }

    /// `PreferencesTest.move AC 112 a record from before moves loads with no moved workouts, deviations or events, and saves every field again`.
    #[test]
    fn move_ac_112_a_record_from_before_moves_loads_with_no_moved_workouts_deviations_or_events_and_saves_every_field_again(
    ) {
        let legacy = r#"{"plans": {
          "700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
                  "raceDate": "2027-03-28", "raceDistanceMeters": 21097.5, "requestedStartDate": "2026-12-09",
                  "runsPerWeek": 5, "origin": "GENERATED", "taperWeeks": 3, "downWeekIndexes": [3]},
          "701": {"recordSchemaVersion":1,"folderId": 701, "ownerId": "i900001", "athleteId": "i900003", "method": "SINGLES", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "origin": "EXTERNAL"}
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
        let raw = r#"{"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false}}}"#;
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
        let raw = r#"{"plans": {"700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "basis": {"currentVolume": 16000.0, "establishedVolume": 20000.0, "recentInjury": true, "recentLongestRun": 6000.0}}}}"#;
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
                (3001, stored_date("2026-12-09")),
                (3002, stored_date("2026-12-08")),
            ]),
            accepted_deviations: vec![
                AcceptedDeviationRecord {
                    workout_id: 3001,
                    date: stored_date("2026-12-09"),
                    label: "Back-to-back hard days".into(),
                    week_monday: None,
                    reason: "Track night moved".into(),
                    targets: IndexMap::new(),
                },
                AcceptedDeviationRecord {
                    workout_id: 3002,
                    date: stored_date("2026-12-08"),
                    label: "Long run within its share of each week".into(),
                    week_monday: Some(stored_date("2026-12-07")),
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

    /// `PreferencesTest.availability AC 106 and 107 a record's deletions load back as saved`, and
    /// slice 11 K1 (C8): a malformed deletion entry is no longer dropped, it makes the whole record
    /// corrupt.
    #[test]
    fn availability_ac_106_and_107_a_record_s_deletions_load_back_as_saved_and_a_malformed_one_is_rejected(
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
                        date: stored_date("2026-12-09"),
                        athlete_id: "i900002".into(),
                        event_id: 9001,
                        state: deletion_state::COMPLETE.into(),
                        accepted: Vec::new(),
                    },
                ),
                (
                    3002,
                    DeletedWorkoutRecord {
                        date: stored_date("2026-12-10"),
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

        // A non-numeric key, an event id held as text, a deletion with no athlete and a deletion
        // that is not an object each refuse the record the old reader dropped.
        let raw = r#"{"plans": {
          "700": {"recordSchemaVersion":1,"folderId": 700, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false},
          "720": {"recordSchemaVersion":1,"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "origin": "GENERATED",
            "deletedWorkouts": {
              "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "EVENT_REMOVED"},
              "x": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "COMPLETE"},
              "3002": {"date": "2026-12-10", "athleteId": "i900002", "eventId": "9002", "state": "COMPLETE"},
              "3003": {"date": "2026-12-11", "athleteId": "i900002", "eventId": 9003, "state": "GONE"},
              "3004": {"date": "2026-12-12", "eventId": 9004, "state": "COMPLETE"},
              "3005": "not a deletion"
            }}},
         "athleteNames": {"i900002": "Bea"}}"#;
        assert!(
            serde_json::from_str::<AppPreferences>(raw).is_err(),
            "a malformed deletion entry is corrupt, not dropped"
        );
    }

    /// `PreferencesTest.availability SEC-2 a malformed deviation a deletion accepts is refused`. The
    /// companion case — a deletion whose date does not read as one — is no longer a decode concern:
    /// a date is stored as text and [`crate::stored_state::StoredState::validate`] judges it, so it
    /// is covered there. Slice 11 K1 (C8): the malformed deviation makes the whole record corrupt
    /// instead of being dropped.
    #[test]
    fn availability_sec_2_a_malformed_deviation_a_deletion_accepts_is_refused() {
        let raw = r#"{"plans": {"720": {"recordSchemaVersion":1,"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false, "origin": "GENERATED",
          "deletedWorkouts": {
            "3001": {"date": "2026-12-09", "athleteId": "i900002", "eventId": 9001, "state": "PENDING",
              "accepted": [
                {"workoutId": 3002, "date": "2026-12-10", "label": "Limited day", "reason": "Deleted workout"},
                {"workoutId": "3003", "date": "2026-12-10", "label": "Limited day", "reason": "Id as text"}
              ]},
            "3004": {"date": "2026-12-12", "athleteId": "i900002", "eventId": 9004, "state": "PENDING", "accepted": "none"}
          }}},
         "athleteNames": {"i900002": "Bea"}}"#;

        assert!(
            serde_json::from_str::<AppPreferences>(raw).is_err(),
            "a deviation whose id is text, and an accepted list that is not a list, are corrupt"
        );
    }

    /// Slice 11 K1 (C8): a malformed moved workout or accepted deviation is no longer left out, it
    /// makes the whole record corrupt instead.
    #[test]
    fn a_malformed_moved_workout_or_accepted_deviation_is_rejected() {
        let raw = r#"{"plans": {"720": {"recordSchemaVersion":1,"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
          "origin": "GENERATED", "movedWorkouts": {"3001": "2026-12-09", "x": "2026-12-10", "3003": 4},
          "acceptedDeviations": [
            {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short"},
            {"workoutId": "3002", "date": "2026-12-09", "label": "Limited day", "reason": "Id as text"},
            {"workoutId": 3003, "date": "2026-12-09", "label": "Limited day"},
            {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad week", "weekMonday": 7},
            "not a deviation"
          ]}},
         "athleteNames": {"i900002": "Bea"}}"#;

        assert!(
            serde_json::from_str::<AppPreferences>(raw).is_err(),
            "a non-numeric moved-workout key, a non-text date, a deviation with no reason and one that is not an object are corrupt"
        );
    }

    /// `PreferencesTest.move C a deviation's rule targets load back as saved`, and slice 11 K1 (C8):
    /// one with malformed targets is no longer left out, it makes the whole record corrupt.
    #[test]
    fn move_c_a_deviation_s_rule_targets_load_back_as_saved_and_one_with_malformed_targets_is_rejected(
    ) {
        let targeted = AcceptedDeviationRecord {
            workout_id: 3001,
            date: stored_date("2026-12-09"),
            label: "Limited day".into(),
            week_monday: None,
            reason: "Kept short".into(),
            targets: IndexMap::from([(3003, stored_date("2026-12-13"))]),
        };
        let prefs = AppPreferences {
            plans: IndexMap::from([(
                "720".to_string(),
                PlanRecord {
                    record_schema_version: PlanRecord::RECORD_SCHEMA_VERSION,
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

        let raw = r#"{"plans": {"720": {"recordSchemaVersion":1,"folderId": 720, "ownerId": "i900001", "athleteId": "i900002", "method": "DANIELS", "volumeCeilingMetersConfigured": false, "volumeCeilingSecondsConfigured": false,
          "origin": "GENERATED", "acceptedDeviations": [
            {"workoutId": 3001, "date": "2026-12-09", "label": "Limited day", "reason": "Kept short", "targets": {"3003": "2026-12-13"}},
            {"workoutId": 3002, "date": "2026-12-09", "label": "Limited day", "reason": "Bad id", "targets": {"x": "2026-12-13"}},
            {"workoutId": 3004, "date": "2026-12-09", "label": "Limited day", "reason": "Bad date", "targets": {"3003": 13}},
            {"workoutId": 3005, "date": "2026-12-09", "label": "Limited day", "reason": "Not a map", "targets": [3003]}
          ]}}}"#;
        assert!(
            serde_json::from_str::<AppPreferences>(raw).is_err(),
            "a target with a non-numeric key, a non-text date and a non-map targets are corrupt"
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
            requested_start_date: Some(stored_date("2026-01-05")),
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
    /// guaranteed: every field of every record is a concrete date, `String`, number, `bool`,
    /// `Option`, `Vec`, `IndexMap`, `IndexSet` or nested record, so no field can hold arbitrary JSON.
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
                        date: stored_date("2026-10-17"),
                        distance_meters: 10_000.0,
                        time_seconds: 3_602.0,
                    }],
                    rejected_fingerprints: IndexSet::from(["rule-3:abc123".to_string()]),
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
            record_schema_version: PlanRecord::RECORD_SCHEMA_VERSION,
            folder_id: 720,
            owner_id: "i900001".into(),
            athlete_id: "i900002".into(),
            method: "DANIELS".into(),
            race_date: Some(stored_date("2027-03-28")),
            race_distance_meters: Some(21_097.5),
            requested_start_date: Some(stored_date("2026-12-09")),
            runs_per_week: Some(5),
            peak_ceiling: Some(30.0),
            basis: Some(ProgressionBasisRecord {
                current_volume: 16_000.0,
                recent_longest_run: Some(6_000.0),
                current_volume_edited: true,
                recent_runs: vec![RunVolumeRecord {
                    date: stored_date("2026-11-20"),
                    volume: 8_000.0,
                }],
            }),
            goal_time_sec: Some(3_300),
            goal_before_layoff: Some(GoalBeforeLayoffRecord {
                layoff_start: stored_date("2026-12-07"),
                goal_time_sec: 3_300,
                layoff_last: Some(stored_date("2026-12-13")),
            }),
            origin: plan_origin::EXTERNAL.into(),
            plan_type: "BASE".into(),
            taper_weeks: Some(3),
            down_week_every: Some(2),
            down_week_indexes: vec![3],
            replaced_longest_runs: IndexMap::from([(1, 10_000.0)]),
            replaced_volumes: IndexMap::from([(1, 20_000.0)]),
            stretches: vec![StretchRecord {
                first: stored_date("2027-03-10"),
                last: stored_date("2027-03-12"),
                availability: "LIMITED".into(),
                cap_sec: Some(2_700),
            }],
            limited_weekdays: IndexMap::from([("SAT".to_string(), Some(1))]),
            run_caps: Some(IndexMap::from([(stored_date("2026-12-08"), 10.0)])),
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
                first: stored_date("2026-12-07"),
                last: stored_date("2026-12-13"),
            }),
            post_race_volume: Some(5_000.0),
            moved_events: IndexMap::from([(
                1,
                MovedEventRecord {
                    workout_id: 10,
                    athlete_id: "i900002".into(),
                },
            )]),
            moved_workouts: IndexMap::from([(3_001, stored_date("2026-12-09"))]),
            accepted_deviations: vec![AcceptedDeviationRecord {
                workout_id: 3_001,
                date: stored_date("2026-12-09"),
                label: "Limited day".into(),
                week_monday: Some(stored_date("2026-12-07")),
                reason: "Kept short".into(),
                targets: IndexMap::from([(3_003, stored_date("2026-12-13"))]),
            }],
            build_peak_week: Some(64_373.76),
            built_on: Some(stored_date("2026-12-01")),
            paces_estimated: true,
            distance_unit: Some("KM".into()),
            walks_counted: Some(false),
            deleted_workouts: IndexMap::from([(
                3_001,
                DeletedWorkoutRecord {
                    date: stored_date("2026-12-09"),
                    athlete_id: "i900002".into(),
                    event_id: 9_001,
                    state: deletion_state::PENDING.into(),
                    accepted: vec![AcceptedDeviationRecord {
                        workout_id: 3_002,
                        date: stored_date("2026-12-10"),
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
                date: stored_date("2026-10-17"),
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
                    layoff_start: stored_date("2026-12-07"),
                    goal_time_sec: 3_300,
                    layoff_last: None,
                }),
                volume_ceiling_meters: Some(30_000.0),
                volume_ceiling_meters_configured: true,
                volume_ceiling_seconds: Some(3_600.0),
                volume_ceiling_seconds_configured: true,
            }),
            shared_details_notice: true,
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
