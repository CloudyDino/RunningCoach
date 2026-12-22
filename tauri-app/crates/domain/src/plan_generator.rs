//! Deterministic plan generation from a validated spec, ported from `PlanGenerator.kt`. Every week reads the same
//! method bands (AC 75, 155).
//!
//! A weekday is its `Weekday::num_days_from_monday()` (`Mon = 0 .. Sun = 6`), which equals Kotlin's
//! `DayOfWeek.ordinal`; chrono's `Weekday` is not `Ord`, so the generator's sets, sorts and comparisons run on the
//! number. The one place a real `Weekday` is needed — `TaperShape::for_race_on` — is passed `date.weekday()`.
//!
//! Kotlin's mutable `PlanContext` state (the pass scratch maps, the guard flags) is interior-mutable (`RefCell` /
//! `Cell`) so the build closures can capture `&self`; Kotlin's `by lazy` taper recomputes per call here (see
//! DECISIONS.md). Kotlin's `object PlanGenerator` functions are module functions.

use crate::num::KotlinSum;
use std::cell::{Cell, RefCell};
use std::cmp::Ordering;
use std::collections::{BTreeMap, BTreeSet};
use std::rc::Rc;

use chrono::{Datelike, Duration, NaiveDate};

use crate::availability::Availability;
use crate::calendar_math;
use crate::daniels_bands;
use crate::daniels_plan_builder::{self, DanielsPlanBuilder};
use crate::date_stretch;
use crate::down_week_math::DownWeekSize;
use crate::down_weeks;
use crate::folder_snapshot::FolderSnapshot;
use crate::folder_workout::FolderWorkout;
use crate::graded_return::ReturnWindow;
use crate::hard_days::{self, WorkoutKind};
use crate::held_days::{self, Held, HeldDays};
use crate::later_race_note::LaterRaceNote;
use crate::plan_availability::PlanAvailability;
use crate::plan_goal::{PlanGoal, RecoveryRace};
use crate::plan_intent::PlanIntent;
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::plan_workout::PlanWorkout;
use crate::planned_week::{PlanPhaseName, PlannedWeek};
use crate::planned_workout::PlannedWorkout;
use crate::progression_rule;
use crate::run_spike_guard::{self, RunVolume};
use crate::singles_plan_builder::SinglesPlanBuilder;
use crate::taper_shape::{RaceWeekShape, Sharpener, TaperShape};
use crate::training_method::{MethodBands, MethodId};
use crate::volume_math;
use crate::week_levels::WeekLevels;
use crate::workout_encoder;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, StepIntensity, StepNode, VolumeUnit, WorkoutDoc,
};

pub const LARGEST_CEILING: f64 = 1.0e6;
const MIN_NON_QUALITY_RUNS: i32 = 2;
const HALF_UNIT: f64 = 0.5;
pub const LONG_RUN_SHARE: f64 = 0.30;
pub const PREVIEW_FOLDER_ID: i64 = 0;

/// A weekday as `Weekday::num_days_from_monday()`: `Mon = 0 .. Sun = 6`, equal to Kotlin's `DayOfWeek.ordinal`.
pub type DayNum = u32;
pub const MON: DayNum = 0;
pub const TUE: DayNum = 1;
pub const WED: DayNum = 2;
pub const THU: DayNum = 3;
pub const FRI: DayNum = 4;
pub const SAT: DayNum = 5;
pub const SUN: DayNum = 6;

/// `date`'s weekday as a `DayNum`.
pub fn day_num(date: NaiveDate) -> DayNum {
    date.weekday().num_days_from_monday()
}

/// The Kotlin `require` that a plan whose start, race date and length disagree throws.
#[derive(Debug, Clone, PartialEq)]
pub struct GenerateError(pub String);

impl std::fmt::Display for GenerateError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for GenerateError {}

/// A generated plan, workouts in day order; every pace is from `bands` except the race's
/// [`TrainingMethod::race_band`]. `weeks` lists every week through race week; `longest_week1_run` is full week 1's
/// longest run when the per-run guard shortened a week-1 run (SPEC AC 61), else None. `intent` is what the plan
/// meant its weeks to be, which the rules judge it by (SPEC AC 178). `later_race_note` is set when a return from
/// time away runs into the peak and taper (AC 46).
#[derive(Debug, Clone, PartialEq)]
pub struct GeneratedPlan {
    pub spec: PlanSpec,
    pub bands: MethodBands,
    pub workouts: Vec<PlannedWorkout>,
    pub weeks: Vec<PlannedWeek>,
    pub longest_week1_run: Option<f64>,
    pub intent: PlanIntent,
    pub later_race_note: Option<LaterRaceNote>,
}

impl GeneratedPlan {
    pub fn week_volume(&self, week_index: i32) -> f64 {
        volume_in(&self.workouts, week_index)
    }

    /// The folder the plan will be written to, as the preview reads it before any folder exists.
    pub fn preview_folder(&self) -> FolderSnapshot {
        FolderSnapshot {
            id: PREVIEW_FOLDER_ID,
            name: self.spec.name.clone(),
            start_date: Some(self.spec.folder_start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    /// This generated plan's workouts as its folder holds them, in its order (`GeneratedFolderWorkouts.kt`).
    pub fn folder_workouts(&self) -> Vec<FolderWorkout> {
        self.workouts
            .iter()
            .map(|w| FolderWorkout {
                day: w.day,
                date: w.date,
                name: w.name.clone(),
                description: w.description.clone(),
            })
            .collect()
    }

    /// The workouts as `preview_folder` holds them once written: ids from 1 in day order.
    pub fn written(&self) -> Vec<PlanWorkout> {
        self.workouts
            .iter()
            .enumerate()
            .map(|(i, w)| PlanWorkout {
                id: i as i64 + 1,
                folder_id: PREVIEW_FOLDER_ID,
                day: w.day,
                name: w.name.clone(),
                description: Some(w.description.clone()),
                doc: Some(WorkoutDoc {
                    steps: w.steps.clone(),
                }),
            })
            .collect()
    }
}

fn volume_in(workouts: &[PlannedWorkout], week_index: i32) -> f64 {
    workouts
        .iter()
        .filter(|w| w.week_index == week_index)
        .map(|w| w.volume)
        .kotlin_sum()
}

/// Weekdays every training week runs on, the quality days among them, and the race week's easy days before the
/// race.
#[derive(Debug, Clone, PartialEq)]
pub struct Schedule {
    pub run_days: Vec<DayNum>,
    pub quality_days: Vec<DayNum>,
    pub race_week_easy_days: Vec<DayNum>,
}

/// A workout before it is titled and encoded; `session` marks a session its method runs easy
/// ([`MethodPlanBuilder::as_easy`]).
#[derive(Debug, Clone, PartialEq)]
pub struct Draft {
    pub date: NaiveDate,
    pub kind: WorkoutKind,
    pub steps: Vec<StepNode>,
    pub note: Option<String>,
    pub volume: f64,
    pub session: bool,
}

/// A built training week. `quality_days` are the days that got a session; `run_limit` is the per-run guard it was
/// built under, or None; `down_week` marks a placed down week. `unscaled` is the week as built before its away and
/// held days changed it, the week itself when none did.
#[derive(Debug, Clone, PartialEq)]
pub struct Week {
    pub index: i32,
    pub workouts: Vec<Draft>,
    pub quality_days: Vec<DayNum>,
    pub run_limit: Option<f64>,
    pub down_week: bool,
    before_away: Option<Box<Week>>,
    volume: f64,
}

impl Week {
    pub fn new(
        index: i32,
        workouts: Vec<Draft>,
        quality_days: Vec<DayNum>,
        run_limit: Option<f64>,
    ) -> Week {
        let volume: f64 = workouts.iter().map(|w| w.volume).kotlin_sum();
        Week {
            index,
            workouts,
            quality_days,
            run_limit,
            down_week: false,
            before_away: None,
            volume,
        }
    }

    pub fn with_down_week(mut self) -> Week {
        self.down_week = true;
        self
    }

    pub fn with_before_away(mut self, before: Week) -> Week {
        self.before_away = Some(Box::new(before));
        self
    }

    pub fn volume(&self) -> f64 {
        self.volume
    }

    pub fn unscaled(&self) -> &Week {
        self.before_away.as_deref().unwrap_or(self)
    }
}

/// Which days of a week carry the long run (None: none), the quality sessions and the pre-race shakeouts; `run_cap`
/// in whole units caps every run instead of the long-run share of the week (the taper week, the lead-in, race week).
/// `race_week_days` are race week's easy days, in weekday order: a week given them runs only on them and keeps those
/// nearest the race when it keeps fewer. `long_cap` in whole units caps the long run on top of every other cap (a
/// down week's). `held` keeps the week's runs off its skipped days, caps its held days' runs and keeps their extra
/// off its plain days ([`HeldDays`]).
#[derive(Debug, Clone, PartialEq)]
pub struct Roles {
    pub long: Option<DayNum>,
    pub quality: Vec<DayNum>,
    pub shakeouts: Vec<DayNum>,
    pub run_cap: Option<i32>,
    pub race_week_days: Option<Vec<DayNum>>,
    pub long_cap: Option<i32>,
    pub held: Held,
}

impl Roles {
    pub fn new(long: Option<DayNum>, quality: Vec<DayNum>) -> Roles {
        Roles {
            long,
            quality,
            shakeouts: Vec::new(),
            run_cap: None,
            race_week_days: None,
            long_cap: None,
            held: Held::NONE,
        }
    }
}

/// A week's runs in whole units, chosen before any is built: `sessions` on `quality_days`, the `long` run's day and
/// units (None: none) and each kept `easy` day's units. `spare` units pad the sessions, none past `run_cap`. `holds`
/// when every run keeps the method minimum. `capped` units are what the held days' caps took off their easy runs.
/// `cap_bound` when a Daniels cap, its longest run or the Upper band's share, is what holds the long run
/// ([`daniels_bands`]).
#[derive(Debug, Clone)]
struct Shape {
    sessions: Vec<Vec<StepNode>>,
    quality_days: Vec<DayNum>,
    long: Option<(DayNum, i32)>,
    easy: Vec<(DayNum, i32)>,
    spare: i32,
    run_cap: i32,
    holds: bool,
    capped: i32,
    cap_bound: bool,
}

/// One method's part of plan construction: its quality sessions, race-week budget and easy step. The volume curve,
/// week skeleton, rounding unit ([`PlanContext::unit`]), the taper before the race and race week are shared
/// ([`PlanContext`]).
pub trait MethodPlanBuilder {
    /// Text line above every easy and long run, or None.
    fn easy_note(&self) -> Option<&'static str>;

    /// An easy step of `units` whole rounding units ([`PlanContext::unit`]) of `plan`, at its easy band.
    fn easy(&self, units: i32, plan: &PlanContext) -> LeafStep;

    /// `count` quality sessions, at least one, for full week `full_week` (week 1 is the first), sized for `target`:
    /// None when the method plans none that week… (Kotlin: empty when the method plans none that week, None when it
    /// plans some but none fits).
    fn sessions(
        &self,
        plan: &PlanContext,
        full_week: i32,
        count: i32,
        target: f64,
    ) -> Option<Vec<Vec<StepNode>>>;

    /// Steps added to one easy run of full week `full_week` (None: the lead-in), and that run's day; None for none.
    fn extra(&self, _plan: &PlanContext, _full_week: Option<i32>) -> Option<(DayNum, StepNode)> {
        None
    }

    /// The hill sprints one easy run of a Base plan's full week `full_week` carries (SPEC AC 115), the week being
    /// its `hill_week`th to carry them (0: the first) and holding `easy_runs` easy runs besides the long run; None
    /// for a week that carries none, and for a method without them (AC 117).
    fn hill_sprints(
        &self,
        _full_week: i32,
        _hill_week: i32,
        _easy_runs: i32,
        _bands: &MethodBands,
    ) -> Option<StepNode> {
        None
    }

    /// The strides one easy run of a Post-race plan's last recovery week carries (SPEC AC 126); None for a method
    /// without them.
    fn strides(&self, _bands: &MethodBands) -> Option<StepNode> {
        None
    }

    /// `steps`, a session of full week `full_week` as built, run easy instead when the method holds no such session
    /// that week; None to keep it a session.
    fn as_easy(
        &self,
        _plan: &PlanContext,
        _full_week: i32,
        _steps: &[StepNode],
    ) -> Option<Vec<StepNode>> {
        None
    }

    /// The most race week's runs before the race may total by the method's own shape, given the plan's peak, the
    /// last training week's and the race's volume; every race week is also held to the ceiling and to its
    /// [`MethodPlanBuilder::race_week_budget`].
    fn race_week_bound(
        &self,
        _plan: &PlanContext,
        _peak_volume: f64,
        _last_week_volume: f64,
        _race_volume: f64,
    ) -> f64;

    /// What race week's runs before the race total at most, within `race_week_bound`, given the plan's `peak` week
    /// and the race's volume: by default (Daniels, after Pfitzinger) its share of the peak counts its race (AC 55),
    /// so its runs take what the race leaves of `race_week_share` of the peak.
    fn race_week_budget(&self, plan: &PlanContext, peak: &Week, race_volume: f64) -> f64 {
        plan.taper().race_week_share * peak.volume() - race_volume
    }

    /// The steps of a race-week `sharpener` whose last reps run at `goal_band`; None for a method without one.
    fn sharpener(
        &self,
        _plan: &PlanContext,
        _sharpener: &Sharpener,
        _goal_band: &PaceBand,
    ) -> Option<Vec<StepNode>> {
        None
    }

    /// Whether the method's own weekly-volume shape holds; `week_volumes` ends with race week, `peak` is the peak
    /// week's position in it, and the weeks at the `exempt` positions, which are built around time away, are left
    /// out of it (SPEC AC 182).
    fn shape_holds(&self, _week_volumes: &[f64], _peak: i32, _exempt: &BTreeSet<i32>) -> bool {
        true
    }
}

/// One spec's plan under construction: the shared week skeleton, taper and race week around a method's builder,
/// keeping the single-run spike guard ([`run_spike_guard`]) unless `spike_guard` is off, to see what a plan would
/// be without it.
pub struct PlanContext {
    pub spec: PlanSpec,
    pub bands: MethodBands,
    pub schedule: Schedule,
    builder: Box<dyn MethodPlanBuilder>,
    volume_unit: VolumeUnit,
    /// Whole amount every run is sized in: a tenth of the plan's distance unit, or a minute
    /// ([`progression_rule::rounding_unit`]).
    pub unit: f64,
    /// How far a week's floored runs may fall short of its target, the tolerance rule 1 allows too.
    pub rounding_loss: f64,
    shakeout_units: i32,
    /// The plan's intent before its down weeks are placed: the away and limited stretches it is built around.
    pub intent: PlanIntent,
    held_weeks: BTreeSet<i32>,
    return_windows: Vec<ReturnWindow>,
    /// Each full week's volume as the last pass of [`PlanContext::progression_weeks`] builds it, a down week's the
    /// week it replaced, and the last training week's once tapered: what V_pre reads (AC 35). Shared with
    /// [`HeldDays`].
    pub built_volumes: Rc<RefCell<BTreeMap<i32, f64>>>,
    /// Each full week's longest run as the progression builds it, before down weeks replace any: what guards the
    /// runs after a down week, which a plan's intent keeps for rule 1 (AC 95, 99).
    built_longest_runs: RefCell<BTreeMap<i32, f64>>,
    /// The weeks, holding no day `held_weeks` holds, that the spike guard held under their build because time away
    /// or a down week left the runs before them shorter.
    spike_held_weeks: RefCell<BTreeSet<i32>>,
    /// Whether the last `guarded` call built its week again under a limit the guard lowered.
    guard_lowered: Cell<bool>,
    /// Whether `guarded` folds the guard in: off while the progression's shape bounds are first settled without it.
    guarding: Cell<bool>,
    spike_guard: bool,
    full_week_roles: Roles,
    /// One run's share of a build rise and of the per-run guard's headroom (SPEC AC 48, 56).
    pub per_session_step: f64,
    /// The progression rule's unguarded levels for every full week, from the spec's current volume (SPEC AC 144).
    pub levels: Vec<f64>,
    baseline_run: f64,
    /// Daniels' mileage bands ([`daniels_bands`]); every other method builds as it is.
    daniels_bands: bool,
    /// The longest run a Daniels week holds, in whole units ([`daniels_bands::max_run`]).
    max_run_units: i32,
    /// The weekly target each full week's band is read from, by week index: a build week's, a taper week the peak's.
    band_volumes: RefCell<BTreeMap<i32, f64>>,
    /// The runs completed before the plan that the spike guard compares a run with ([`run_spike_guard`]).
    completed_runs: Vec<RunVolume>,
    // The progression passes' scratch: the run volumes of every full week before the one being built, the runs
    // dated before it as the plan would hold them without time away or down weeks, and the runs dated before it as
    // the plan holds them. Kotlin holds these as locals of `progressionWeeks`; they are interior-mutable here so
    // the build closures can capture `&self`.
    progress_runs: RefCell<Vec<f64>>,
    progress_planned: RefCell<Vec<RunVolume>>,
    progress_history: RefCell<Vec<RunVolume>>,
}

impl PlanContext {
    pub fn new(
        spec: PlanSpec,
        bands: MethodBands,
        schedule: Schedule,
        builder: Box<dyn MethodPlanBuilder>,
        spike_guard: bool,
    ) -> PlanContext {
        let volume_unit = spec.method.volume_unit();
        let unit = progression_rule::rounding_unit(volume_unit, spec.distance_unit);
        let rounding_loss = progression_rule::rounding_tolerance(volume_unit);
        let shakeout_units = volume_math::ceil_units(spec.method.easy_run_minimum(), unit);

        let capped_dates: Vec<NaiveDate> = spec
            .availability
            .days
            .iter()
            .filter(|(_, d)| d.availability == Availability::Limited && d.cap_sec.is_some())
            .map(|(k, _)| *k)
            .collect();
        let intent = PlanIntent {
            away_stretches: spec.availability.away_stretches(),
            limited_stretches: spec.availability.limited_stretches(),
            capped_stretches: date_stretch::stretches_of(&capped_dates),
            ..PlanIntent::NONE
        };
        let held_weeks = intent.held_week_indexes(spec.folder_start(), Some(spec.start_date));
        let return_windows = intent.return_windows(Some(spec.start_date));

        let built_volumes = Rc::new(RefCell::new(BTreeMap::new()));
        let held_days = HeldDays::new(
            &spec,
            &schedule,
            &return_windows,
            &held_weeks,
            Rc::clone(&built_volumes),
            shakeout_units,
            bands.e.slow_sec_per_mi,
        );
        let full_week_roles = if spec.limited_weekdays.is_empty() {
            Roles::new(Some(spec.long_run_day), schedule.quality_days.clone())
        } else {
            roles_around(&spec, &schedule, &held_days.weekdays())
        };

        let per_session_step =
            progression_rule::per_session_step(volume_unit, Some(bands.e.fast_sec_per_mi));
        let levels = if spec.goal.r#type().rises() {
            progression_rule::levels_with(
                spec.current_volume,
                spec.runs_per_week,
                per_session_step,
                spec.full_weeks(),
                spec.build_hold_weeks,
                crate::new_territory::peak_week(&spec),
                // A Post-race plan's rebuild after its recovery is exempt from the build-rise cap.
                progression_rule::rise_capping() && spec.goal.r#type() != PlanType::PostRace,
            )
        } else {
            vec![spec.current_volume; spec.full_weeks().max(0) as usize]
        };

        let baseline_run = progression_rule::baseline_run(
            spec.basis.recent_longest_run,
            spec.current_volume,
            spec.runs_per_week,
            spec.basis.current_volume_edited,
            progression_rule::volume_step(volume_unit),
            spec.method.easy_run_minimum(),
        );

        let daniels_bands = spec.method.id() == MethodId::Daniels;
        let max_run_units =
            volume_math::whole_units(daniels_bands::pace_max_run(bands.e.slow_sec_per_mi), unit)
                .max(volume_math::ceil_units(
                    spec.current_volume / spec.runs_per_week as f64,
                    unit,
                ));

        let completed_runs = {
            let mut runs = spec.basis.recent_runs.clone();
            if let PlanGoal::PostRace { race } = &spec.goal {
                if volume_unit == VolumeUnit::DistanceM {
                    runs.push(RunVolume {
                        date: race.race_date,
                        volume: race.race_distance_m,
                    });
                }
            }
            runs
        };

        PlanContext {
            spec,
            bands,
            schedule,
            builder,
            volume_unit,
            unit,
            rounding_loss,
            shakeout_units,
            intent,
            held_weeks,
            return_windows,
            built_volumes,
            built_longest_runs: RefCell::new(BTreeMap::new()),
            spike_held_weeks: RefCell::new(BTreeSet::new()),
            guard_lowered: Cell::new(false),
            guarding: Cell::new(spike_guard),
            spike_guard,
            full_week_roles,
            per_session_step,
            levels,
            baseline_run,
            daniels_bands,
            max_run_units,
            band_volumes: RefCell::new(BTreeMap::new()),
            completed_runs,
            progress_runs: RefCell::new(Vec::new()),
            progress_planned: RefCell::new(Vec::new()),
            progress_history: RefCell::new(Vec::new()),
        }
    }

    /// The race plan's taper ([`PlanSpec::taper`]); only a plan with a race reads it.
    pub fn taper(&self) -> TaperShape {
        self.spec
            .taper()
            .expect("A plan without a race has no taper")
    }

    /// [`spike_held_weeks`] once the plan is built, which its intent stores so the analysis leaves them out as
    /// [`PlanContext::fits`] does.
    pub fn guard_held_weeks(&self) -> BTreeSet<i32> {
        self.spike_held_weeks.borrow().clone()
    }

    fn held_days(&self) -> HeldDays<'_> {
        HeldDays::new(
            &self.spec,
            &self.schedule,
            &self.return_windows,
            &self.held_weeks,
            Rc::clone(&self.built_volumes),
            self.shakeout_units,
            self.bands.e.slow_sec_per_mi,
        )
    }

    /// A Daniels plan's longest run in metres ([`daniels_bands::max_run`]), which its intent keeps; None for
    /// another method.
    pub fn daniels_max_run(&self) -> Option<f64> {
        if self.daniels_bands {
            Some(self.max_run_units as f64 * self.unit)
        } else {
            None
        }
    }

    /// The weekly volume week `index`'s Daniels band is read from: its own target, the lead-in full week 1's, race
    /// week the peak's; None for a plan that builds no week to a target (Post-race).
    fn band_volume(&self, index: i32) -> Option<f64> {
        let volumes = self.band_volumes.borrow();
        volumes
            .get(&index)
            .copied()
            .or_else(|| {
                if index < self.spec.lead_in_weeks() {
                    volumes.get(&self.spec.week_index(1)).copied()
                } else {
                    None
                }
            })
            .or_else(|| volumes.get(&self.spec.peak_week_index()).copied())
    }

    /// Whether week `index` of a Daniels plan is in the Upper band ([`daniels_bands::UPPER_FROM_M`] and more).
    fn upper_week(&self, index: i32) -> bool {
        self.daniels_bands
            && (self.band_volume(index).unwrap_or(0.0)
                >= daniels_bands::UPPER_FROM_M - volume_math::VOLUME_EPSILON)
    }

    /// Whether full week `full_week` of a Daniels plan is in the Starter band (under
    /// [`daniels_bands::STARTER_BELOW_M`]).
    pub fn starter_week(&self, full_week: i32) -> bool {
        self.daniels_bands
            && self
                .band_volume(self.spec.week_index(full_week))
                .is_some_and(|v| v < daniels_bands::STARTER_BELOW_M - volume_math::VOLUME_EPSILON)
    }

    /// The most a week's runs reach, each at `limit` in whole units: `target`'s per-run term under the spike guard.
    fn reachable(&self, limit: f64) -> f64 {
        self.spec.runs_per_week as f64 * self.whole_units(limit) as f64 * self.unit
    }

    /// The longest any run may be, given `previous_runs`, the run volumes of every earlier plan week (SPEC AC 56).
    pub fn per_run_limit(&self, previous_runs: &[f64]) -> f64 {
        progression_rule::per_run_limit(
            self.baseline_run,
            previous_runs.iter().copied().fold(0.0, f64::max),
            self.per_session_step,
        )
    }

    /// Full week `full_week`'s target, for weeks 1..B: the least of the ceiling, the week's [`PlanContext::levels`]
    /// and the week's runs each at [`PlanContext::per_run_limit`] after `previous_runs` (SPEC AC 44, 52, 119, 144).
    pub fn target(&self, full_week: i32, previous_runs: &[f64]) -> f64 {
        let target = self
            .spec
            .volume_ceiling
            .min(self.levels[(full_week - 1) as usize])
            .min(self.spec.runs_per_week as f64 * self.per_run_limit(previous_runs));
        // Too few runs to keep each under 25% of an Upper week: a Daniels plan of them stays under the band, or
        // holds at a current volume already in it ([`daniels_bands`]).
        if !self.daniels_bands || self.spec.runs_per_week >= daniels_bands::UPPER_SHARE_MIN_RUNS {
            return target;
        }
        target.min((daniels_bands::UPPER_FROM_M - self.unit).max(self.spec.current_volume))
    }

    /// The most full week `full_week` may land at after `previous`, the full week before it as built without down
    /// weeks, so a week after a down week rises from the week the down week replaced
    /// ([`progression_rule::rise_cap`] of its volume). It bounds the week rather than lowering its target. Unbounded
    /// for full week 1, which rises from no full week; for a week holding or following a held day (time away, a
    /// limited day or a return window), or following a week the spike guard held after one; and for a plan that does
    /// not build, a Maintenance plan's flat weeks or a Post-race plan's recovery.
    fn rise_cap(&self, full_week: i32, previous: Option<&Week>) -> f64 {
        if !progression_rule::rise_capping() {
            return f64::INFINITY;
        }
        let previous = match previous {
            Some(p) => p,
            None => return f64::INFINITY,
        };
        if self.spec.goal.r#type() != PlanType::Race && self.spec.goal.r#type() != PlanType::Base {
            return f64::INFINITY;
        }
        let index = self.spec.week_index(full_week);
        if self.held_weeks.contains(&index)
            || self.held_weeks.contains(&previous.index)
            || self.spike_held_weeks.borrow().contains(&previous.index)
        {
            return f64::INFINITY;
        }
        // Float headroom, so a week whose target is exactly the cap is built at its target.
        progression_rule::rise_cap(previous.volume()) + volume_math::VOLUME_EPSILON
    }

    /// The spike guard's limit on the first of `drafts` over it after [`PlanContext::completed_runs`]; None when
    /// every one keeps it.
    pub fn first_spike(&self, drafts: &[Draft]) -> Option<f64> {
        run_spike_guard::first_over(&self.dated(drafts), &self.completed_runs)
    }

    /// [`PlanContext::completed_runs`] and the dated runs of `weeks`, every week before the one the guard is read
    /// for.
    fn runs_before(&self, weeks: &[Week]) -> Vec<RunVolume> {
        let mut runs = self.completed_runs.clone();
        for week in weeks {
            runs.extend(self.dated(&week.workouts));
        }
        runs
    }

    /// `drafts` as the spike guard reads them: every run but a race, by date.
    fn dated(&self, drafts: &[Draft]) -> Vec<RunVolume> {
        drafts
            .iter()
            .filter(|d| d.kind != WorkoutKind::Race)
            .map(|d| RunVolume {
                date: d.date,
                volume: d.volume,
            })
            .collect()
    }

    /// The spike guard's limit on the first day week `index` may run on after `history`, the runs dated before the
    /// week ([`run_spike_guard`]): 1.3 times the longest run in the 30 days before it, None when none is.
    fn spike_cap(&self, index: i32, history: &[RunVolume]) -> Option<f64> {
        let mut days = self.schedule.run_days.clone();
        days.extend(self.schedule.race_week_easy_days.iter().copied());
        days.iter()
            .map(|&d| self.date_in(index, d))
            .filter(|dt| *dt >= self.spec.start_date)
            .min()
            .and_then(|dt| run_spike_guard::limit(dt, history))
    }

    /// Week `index` as `build` builds it under a per-run limit (SPEC AC 56): under `step_limit`, the progression's
    /// own limit (None: none), when every run then keeps the spike guard after `history`, the runs dated before the
    /// week, and the week's runs before it; a week whose runs keep the guard is built exactly as without it. Else the
    /// guard is folded into the limit, the stricter of the two. Each rebuild lowers the limit by at least a rounding
    /// unit, so the rebuilds end.
    fn guarded<F>(
        &self,
        index: i32,
        history: &[RunVolume],
        step_limit: Option<f64>,
        build: F,
    ) -> Week
    where
        F: Fn(Option<f64>) -> Week,
    {
        self.guard_lowered.set(false);
        let mut week = build(step_limit);
        if !self.guarding.get() {
            return week;
        }
        let mut units = step_limit.map(|l| self.whole_units(l));
        loop {
            let over = match run_spike_guard::first_over(&self.dated(&week.workouts), history) {
                Some(o) => o,
                None => return week,
            };
            let mut bound_candidates = Vec::new();
            if let Some(u) = units {
                bound_candidates.push(u - 1);
            }
            bound_candidates.push(self.whole_units(over));
            let bound = bound_candidates
                .into_iter()
                .min()
                .expect("a bound candidate");
            if bound < self.shakeout_units {
                return week;
            }
            let cap = self
                .spike_cap(index, history)
                .map(|l| self.whole_units(l))
                .filter(|c| *c >= self.shakeout_units);
            let lowered = cap.map(|c| bound.min(c)).unwrap_or(bound);
            units = Some(lowered);
            self.guard_lowered.set(true);
            week = build(Some(lowered as f64 * self.unit));
        }
    }

    /// The [`lead_in`] week, if any, then full weeks 1..B at their [`PlanContext::target`]s, so week B peaks (SPEC
    /// AC 51, 53), then, in a plan with a race, the weeks of its [`PlanContext::taper`] at their shares of that
    /// peak (AC 55), each also a unit under the week before. See the Kotlin class comment for why the passes end.
    fn progression_weeks(&self) -> Vec<Week> {
        // With the guard, the shape's bounds are first settled without it, and the guarded passes start from them:
        // a plan whose runs, so built, all keep the guard is then built exactly as without it, though an earlier
        // pass without the guard may have put a run over it.
        let seed = if self.spike_guard {
            self.guarding.set(false);
            let settled = self.passes(None, &BTreeMap::new());
            self.guarding.set(true);
            settled.2
        } else {
            BTreeMap::new()
        };
        let (lead_in, (build, ramp, _)) = self.settled(&seed);
        if !self.spec.goal.r#type().has_race() {
            let mut weeks = ramp;
            if let Some(l) = lead_in {
                let mut all = vec![l];
                all.append(&mut weeks);
                return all;
            }
            return weeks;
        }
        let peak = build
            .last()
            .expect("a race plan builds at least one full week")
            .clone();
        {
            let mut planned = self.progress_planned.borrow_mut();
            planned.clear();
            let mut seed_weeks: Vec<Week> = Vec::new();
            if let Some(l) = &lead_in {
                seed_weeks.push(l.unscaled().clone());
            }
            seed_weeks.extend(build.iter().map(|w| w.unscaled().clone()));
            planned.extend(self.runs_before(&seed_weeks));
        }
        {
            let mut history = self.progress_history.borrow_mut();
            history.clear();
            let mut seed_weeks: Vec<Week> = Vec::new();
            if let Some(l) = &lead_in {
                seed_weeks.push(l.clone());
            }
            seed_weeks.extend(ramp.iter().cloned());
            history.extend(self.runs_before(&seed_weeks));
        }
        let taper = self.taper();
        let peak_band_volume = *self
            .band_volumes
            .borrow()
            .get(&peak.index)
            .expect("the peak week has a band volume");
        let mut taper_weeks: Vec<Week> = Vec::new();
        let mut previous = peak.clone();
        for &share in &taper.week_shares {
            self.band_volumes
                .borrow_mut()
                .insert(previous.index + 1, peak_band_volume);
            let bound =
                (share * peak.unscaled().volume).min(previous.unscaled().volume - self.unit);
            let week = self.next(previous.index + 1, self.spec.volume_ceiling, bound, false);
            self.progress_history
                .borrow_mut()
                .extend(self.dated(&week.workouts));
            taper_weeks.push(week);
            previous = taper_weeks.last().expect("just pushed").clone();
        }
        let mut weeks = ramp;
        if let Some(l) = lead_in {
            weeks.insert(0, l);
        }
        weeks.extend(taper_weeks);
        weeks
    }

    /// The [lead-in] week, if any, then full weeks 1..B, the passes over them ending as the class comment says; the
    /// weeks as built, with and without down weeks, and the bound each week ended under.
    fn passes(
        &self,
        lead_in: Option<&Week>,
        seed: &BTreeMap<i32, f64>,
    ) -> (Vec<Week>, Vec<Week>, BTreeMap<i32, f64>) {
        let mut under = seed.clone();
        let mut built = self.build_weeks(&under, lead_in);
        loop {
            let above = self.above_shape(&built.0);
            let mut lowered = under.clone();
            for (index, bound) in above {
                let min = bound.min(under.get(&index).copied().unwrap_or(bound));
                lowered.insert(index, min);
            }
            // A week whose sessions alone pass its cap cannot come under it, and keeps the last pass.
            if lowered == under {
                break;
            }
            under = lowered;
            built = self.build_weeks(&under, lead_in);
        }
        (built.0, built.1, under)
    }

    /// Full weeks 1..B after `lead_in`, each week in `under` at most its volume there, each placed down week built
    /// in its week's place; a pass replaces the figures the last one left.
    fn build_weeks(
        &self,
        under: &BTreeMap<i32, f64>,
        lead_in: Option<&Week>,
    ) -> (Vec<Week>, Vec<Week>) {
        self.progress_runs.borrow_mut().clear();
        self.built_volumes.borrow_mut().clear();
        self.built_longest_runs.borrow_mut().clear();
        {
            let mut planned = self.progress_planned.borrow_mut();
            planned.clear();
            let seed: Vec<Week> = lead_in
                .map(|l| vec![l.unscaled().clone()])
                .unwrap_or_default();
            planned.extend(self.runs_before(&seed));
        }
        {
            let mut history = self.progress_history.borrow_mut();
            history.clear();
            let seed: Vec<Week> = lead_in.map(|l| vec![l.clone()]).unwrap_or_default();
            history.extend(self.runs_before(&seed));
        }
        self.spike_held_weeks.borrow_mut().clear();
        let candidates: BTreeSet<i32> = down_weeks::eligible(&self.spec, &self.held_weeks)
            .into_iter()
            .collect();
        let mut build: Vec<Week> = Vec::new();
        let mut ramp: Vec<Week> = Vec::new();
        for full_week in 1..=self.spec.build_weeks() {
            let index = self.spec.week_index(full_week);
            let target = {
                let runs = self.progress_runs.borrow();
                self.target(full_week, &runs)
            };
            self.band_volumes.borrow_mut().insert(index, target);
            let bound = under
                .get(&index)
                .copied()
                .unwrap_or(f64::INFINITY)
                .min(self.rise_cap(full_week, build.last()));
            let week = self.next(index, target, bound, true);
            // A candidate is never full week 1, so its week before is in build.
            let size = build
                .last()
                .filter(|_| candidates.contains(&full_week))
                .and_then(|before| {
                    down_weeks::size(
                        before.volume(),
                        before
                            .workouts
                            .iter()
                            .find(|w| w.kind == WorkoutKind::Long)
                            .map(|w| w.volume),
                        self.unit,
                        self.shakeout_units,
                    )
                });
            let placed = match size {
                Some(sz) => {
                    let w = self.guarded(
                        index,
                        &self.progress_history.borrow(),
                        week.run_limit,
                        |limit| self.down_week(index, limit, sz),
                    );
                    if self.guard_lowered.get() {
                        self.spike_held_weeks.borrow_mut().insert(index);
                    }
                    w
                }
                // Kotlin shares the week between build and ramp; Rust clones it (identity is `before_away`).
                None => week.clone(),
            };
            build.push(week);
            self.progress_history
                .borrow_mut()
                .extend(self.dated(&placed.workouts));
            ramp.push(placed);
        }
        (build, ramp)
    }

    /// The lead-in after full week 1 under `bound` as the progression alone builds it: a week 1 the spike guard
    /// holds short, by the lead-in's own runs among others, does not shrink the lead-in it is sized from.
    fn lead_in_under(&self, bound: Option<f64>) -> Option<Week> {
        if self.spec.lead_in_weeks() == 0 {
            return None;
        }
        let index = self.spec.week_index(1);
        let band = self.band_volumes.borrow().get(&index).copied();
        let target = self.target(1, &[]);
        self.band_volumes.borrow_mut().insert(index, target);
        let week = self.lead_in(&self.raised(
            index,
            target,
            bound.unwrap_or(f64::INFINITY),
            Some(self.per_run_limit(&[])),
        ));
        if let Some(b) = band {
            self.band_volumes.borrow_mut().insert(index, b);
        }
        week
    }

    /// The lead-in and full weeks, each week under `seed` at most; the lead-in sized again as the class comment
    /// says.
    #[allow(clippy::type_complexity)] // Mirrors the Kotlin helper's three-part return value.
    fn settled(
        &self,
        seed: &BTreeMap<i32, f64>,
    ) -> (Option<Week>, (Vec<Week>, Vec<Week>, BTreeMap<i32, f64>)) {
        let mut lead_in = self.lead_in_under(None);
        let mut settled = self.passes(lead_in.as_ref(), seed);
        let resized = self.lead_in_under(settled.2.get(&self.spec.week_index(1)).copied());
        if let Some(resized) = &resized {
            if Some(&resized.workouts) != lead_in.as_ref().map(|l| &l.workouts) {
                lead_in = Some(resized.clone());
                settled = self.passes(lead_in.as_ref(), seed);
            }
        }
        (lead_in, settled)
    }

    /// Week `index` under `limit` at `target`, landing at most `bound`, before its away days scale it. A week whose
    /// capped runs take volume (AC 53) lands short of the target it is built at by what they take, so one built
    /// under a `bound` below its target has the target raised by what it fell short, never past `target`, while it
    /// still lands under `bound`.
    fn raised(&self, index: i32, target: f64, bound: f64, limit: Option<f64>) -> Week {
        let mut t = target.min(bound);
        let mut built = self.week_under(index, t, limit, &self.full_week_roles);
        while built.workouts.iter().any(|w| self.is_capped(w))
            && bound - built.volume() > self.rounding_loss
            && t < target
        {
            t = target.min(t + bound - built.volume());
            let raised = self.week_under(index, t, limit, &self.full_week_roles);
            if raised.volume() > bound + volume_math::VOLUME_EPSILON
                || raised.volume() <= built.volume() + volume_math::VOLUME_EPSILON
            {
                break;
            }
            built = raised;
        }
        built
    }

    /// Week `index` at `target`, landing at most `bound`, under [`PlanContext::per_run_limit`] and the spike guard
    /// ([`PlanContext::guarded`]).
    fn next(&self, index: i32, target: f64, bound: f64, band: bool) -> Week {
        let step = {
            let runs = self.progress_runs.borrow();
            self.per_run_limit(&runs)
        };
        let unscaled = self.guarded(
            index,
            &self.progress_planned.borrow(),
            Some(step),
            |limit| {
                let reachable = if limit == Some(step) {
                    target
                } else {
                    target.min(self.reachable(limit.expect("a per-run limit is set")))
                };
                if band {
                    self.band_volumes.borrow_mut().insert(index, reachable);
                }
                self.raised(index, reachable, bound, limit)
            },
        );
        let built = self.guarded(
            index,
            &self.progress_history.borrow(),
            unscaled.run_limit,
            |limit| self.scaled(&unscaled, limit),
        );
        if self.guard_lowered.get() && !self.held_weeks.contains(&index) {
            self.spike_held_weeks.borrow_mut().insert(index);
        }
        self.progress_runs
            .borrow_mut()
            .extend(built.workouts.iter().map(|w| w.volume));
        self.progress_planned
            .borrow_mut()
            .extend(self.dated(&unscaled.workouts));
        self.built_volumes
            .borrow_mut()
            .insert(index, built.volume());
        if let Some(longest) = built
            .workouts
            .iter()
            .map(|w| w.volume)
            .max_by(f64::total_cmp)
        {
            self.built_longest_runs.borrow_mut().insert(index, longest);
        }
        built
    }

    /// The weeks of `build`, full weeks 1..B as a pass built them, above what the plan's volume shape lets them be,
    /// each with the volume it may take, each read as built before its away days scaled it (AC 29).
    fn above_shape(&self, build: &[Week]) -> BTreeMap<i32, f64> {
        match self.spec.goal.r#type() {
            PlanType::Race => {
                let peak = build
                    .last()
                    .expect("a pass builds weeks")
                    .unscaled()
                    .volume();
                let n = build.len();
                build
                    .iter()
                    .take(n - 1)
                    .filter(|w| w.unscaled().volume() > peak)
                    .map(|w| (w.index, peak))
                    .collect()
            }
            PlanType::Base => {
                let mut out = BTreeMap::new();
                for (i, week) in build.iter().enumerate() {
                    if i + 1 >= build.len() {
                        continue;
                    }
                    let least = build[i + 1..]
                        .iter()
                        .map(|w| w.unscaled().volume())
                        .fold(f64::INFINITY, f64::min);
                    if week.unscaled().volume() > least {
                        out.insert(week.index, least);
                    }
                }
                out
            }
            PlanType::Maintenance | PlanType::PostRace => BTreeMap::new(),
        }
    }

    /// Week `index`'s `days` around time away and limited days ([`HeldDays::held`]).
    fn held(&self, index: i32, days: &[DayNum]) -> Held {
        self.held_days()
            .held(index, days, &|i, d| self.date_in(i, d))
    }

    /// Full week `index`'s roles at `target`: [`PlanContext::full_week_roles`] unless an away day or a dated hold
    /// is among its run days, else [`roles_around`] them.
    fn roles_for(&self, index: i32, target: f64) -> Roles {
        let held = self.held(index, &self.schedule.run_days);
        if !held.dated {
            return self.full_week_roles.clone();
        }
        if self.whole_units(target) < MIN_NON_QUALITY_RUNS * self.shakeout_units {
            return Roles {
                long: None,
                quality: Vec::new(),
                held,
                ..Roles::new(None, Vec::new())
            };
        }
        roles_around(&self.spec, &self.schedule, &held)
    }

    /// What `unscaled`, a full week built as if it had no away day, keeps of its volume: n − k of n with k of its n
    /// run days away (AC 29). A held day counts as available, so only its cap takes volume (AC 53).
    fn scaled_target(&self, unscaled: &Week) -> f64 {
        held_days::kept(
            unscaled.volume(),
            self.schedule.run_days.len() as i32,
            self.held(unscaled.index, &self.schedule.run_days)
                .away
                .len() as i32,
        )
    }

    /// `unscaled`, a full week built as if it had no away or held day, with its away run days dropped and its held
    /// ones capped: rebuilt at its [`PlanContext::scaled_target`] under the same per-run guard (SPEC AC 29, 39, 53),
    /// or a stricter `run_limit`.
    fn scaled(&self, unscaled: &Week, run_limit: Option<f64>) -> Week {
        let run_limit = run_limit.or(unscaled.run_limit);
        if !self.held(unscaled.index, &self.schedule.run_days).dated {
            if run_limit == unscaled.run_limit {
                return unscaled.clone();
            }
            let built = self.week_under(
                unscaled.index,
                unscaled.volume(),
                run_limit,
                &self.full_week_roles,
            );
            return Week::new(
                built.index,
                built.workouts,
                built.quality_days,
                built.run_limit,
            )
            .with_before_away(unscaled.clone());
        }
        let target = self.scaled_target(unscaled);
        let roles = self.roles_for(unscaled.index, target);
        let built = self.keeping_minimum(&roles, |r| {
            self.week_under(unscaled.index, target, run_limit, r)
        });
        Week::new(
            built.index,
            built.workouts,
            built.quality_days,
            built.run_limit,
        )
        .with_before_away(unscaled.clone())
    }

    /// A held week `build`s on `roles`, every run kept at the method minimum: no ceiling the validator checks
    /// reaches a held week (SPEC AC 48), so one whose long run, sessions and easy runs cannot all keep it drops
    /// them as a week left few run days does, keeping as many easy runs as reach the minimum, possibly none (AC 40).
    fn keeping_minimum<F>(&self, roles: &Roles, build: F) -> Week
    where
        F: Fn(&Roles) -> Week,
    {
        let week = build(roles);
        if self.keeps_minimum(&week.workouts) {
            week
        } else {
            build(&Roles {
                long: None,
                quality: Vec::new(),
                ..roles.clone()
            })
        }
    }

    /// Week `index` as close under `bound` as rounding allows: the largest of the weeks built for `bound` and for
    /// up to [`PlanContext::rounding_loss`] above it that lands at or under `bound`, one whose runs all keep the
    /// method minimum first, else the week built for `bound`.
    fn week_under(&self, index: i32, bound: f64, run_limit: Option<f64>, roles: &Roles) -> Week {
        let candidates: Vec<Week> = (0..=(progression_rule::ROUNDING_LOSS_UNITS as i32))
            .map(|it| self.week(index, bound + it as f64 * self.unit, roles, run_limit))
            .collect();
        // Kotlin's `maxWith` keeps the first maximum.
        let mut best: Option<Week> = None;
        for week in candidates.iter().filter(|w| w.volume() <= bound) {
            let greater = match &best {
                None => true,
                Some(b) => {
                    (self.keeps_minimum(&week.workouts), week.volume())
                        > (self.keeps_minimum(&b.workouts), b.volume())
                }
            };
            if greater {
                best = Some(week.clone());
            }
        }
        best.unwrap_or_else(|| candidates.first().expect("a week is built").clone())
    }

    /// Week `index` as a down week of `size` (SPEC AC 91–99): easy running under the week's per-run guard
    /// `run_limit`, no session, its long run capped at [`DownWeekSize::long_cap_units`].
    fn down_week(&self, index: i32, run_limit: Option<f64>, size: DownWeekSize) -> Week {
        let roles = Roles {
            quality: Vec::new(),
            long_cap: Some(size.long_cap_units),
            ..self.roles_for(index, size.target)
        };
        let built = self.week_under(index, size.target, run_limit, &roles);
        Week::new(
            built.index,
            built.workouts,
            built.quality_days,
            built.run_limit,
        )
        .with_down_week()
    }

    /// Week 0 when the plan starts after its folder Monday, else None: easy runs on the schedule's run days from
    /// the start date on, a long run only when its day is one of them, no quality session, and full week 1's
    /// starting volume prorated by its runs (SPEC AC 132-134), as rule 1 prorates it.
    fn lead_in(&self, week1: &Week) -> Option<Week> {
        if self.spec.lead_in_weeks() == 0 {
            return None;
        }
        Some(self.guarded(
            0,
            &self.completed_runs,
            Some(self.per_run_limit(&[])),
            |limit| self.lead_in_from_week1_with(week1, limit),
        ))
    }

    /// The lead-in [`PlanContext::lead_in`] describes, every run within `limit`.
    fn lead_in_from_week1_with(&self, week1: &Week, limit: Option<f64>) -> Week {
        let roles = Roles {
            long: self
                .started(0, self.spec.long_run_day)
                .then_some(self.spec.long_run_day),
            quality: Vec::new(),
            run_cap: Some(self.whole_units(limit.expect("a per-run limit is set"))),
            ..Roles::new(None, Vec::new())
        };
        let week1_target = {
            let t = self.target(1, &[]);
            if week1.unscaled().volume() < t - self.rounding_loss {
                week1.unscaled().volume()
            } else {
                t
            }
        };
        let prorated = |runs: i32| week1_target * runs as f64 / self.spec.runs_per_week as f64;
        let week = self.lead_in_keeping(&roles, &|runs| prorated(runs));
        let week = if week.workouts.is_empty() {
            self.lead_in_keeping(&roles, &|runs| {
                (self.whole_units(prorated(runs)) as f64 + HALF_UNIT) * self.unit
            })
        } else {
            week
        };
        let held = self.held(week.index, &self.schedule.run_days);
        let kept: Vec<Draft> = week
            .workouts
            .iter()
            .filter_map(|d| self.held_run(d, &held))
            .collect();
        let index = week.index;
        let quality_days = week.quality_days.clone();
        let run_limit = week.run_limit;
        let volume: f64 = kept.iter().map(|d| d.volume).kotlin_sum();
        let before_away = if kept != week.workouts {
            Some(Box::new(week))
        } else {
            None
        };
        Week {
            index,
            workouts: kept,
            quality_days,
            run_limit,
            down_week: false,
            before_away,
            volume,
        }
    }

    /// The lead-in built for `volume` of the runs it keeps, from every started run day down until all it keeps fit.
    fn lead_in_keeping(&self, roles: &Roles, volume: &dyn Fn(i32) -> f64) -> Week {
        let mut runs = self
            .schedule
            .run_days
            .iter()
            .filter(|&&d| self.started(0, d))
            .count() as i32;
        loop {
            let week = self.week(0, volume(runs), roles, None);
            if week.workouts.len() as i32 >= runs {
                return week;
            }
            runs = week.workouts.len() as i32;
        }
    }

    /// `draft` as its week's `held` keeps it: none on a skipped day, one easy run of its volume within its cap on
    /// another held day, none under the method minimum; else `draft`.
    fn held_run(&self, draft: &Draft, held: &Held) -> Option<Draft> {
        let day = day_num(draft.date);
        if held.skip.contains(&day) {
            return None;
        }
        if !held.blocked.contains(&day) {
            return Some(draft.clone());
        }
        let units = self
            .whole_units(draft.volume)
            .min(held.caps.get(&day).copied().unwrap_or(i32::MAX));
        if units < self.shakeout_units {
            None
        } else {
            Some(self.easy_run(draft.date, units))
        }
    }

    /// Whether `day` of week `week_index` falls on or after the plan's start date; only the lead-in has days before
    /// it.
    fn started(&self, week_index: i32, day: DayNum) -> bool {
        self.date_in(week_index, day) >= self.spec.start_date
    }

    /// Whole units in `volume`, such as a run limit, an exact multiple kept whole
    /// ([`volume_math::whole_units`]).
    fn whole_units(&self, volume: f64) -> i32 {
        volume_math::whole_units(volume, self.unit)
    }

    /// Whole units strictly inside `volume`, an exact multiple giving one fewer
    /// ([`volume_math::floor_units`]).
    fn floor_units(&self, volume: f64) -> i32 {
        volume_math::floor_units(volume, self.unit)
    }

    /// A normal training week's easy run in whole units: [`Week`]'s longest, the method minimum when it has none. A
    /// Copeland race week (Tables 3.3 and 3.5) runs its easy runs at this length, the last ones cut, and none
    /// longer.
    pub fn normal_easy_units(&self, week: &Week) -> i32 {
        week.workouts
            .iter()
            .filter(|w| w.kind == WorkoutKind::Easy && !w.session)
            .map(|w| self.whole_units(w.volume))
            .max()
            .unwrap_or(self.shakeout_units)
    }

    /// The plan's weeks: a race plan's training weeks, the taper applied to the last of them, then race week
    /// ([`PlanContext::race_layout`]); a Base plan's, its easy runs carrying its hill sprints
    /// ([`PlanContext::with_hill_sprints`]); a Maintenance plan's; a Post-race plan's
    /// [`PlanContext::recovery_weeks`].
    fn layout(&self) -> (Vec<Week>, Vec<Draft>) {
        match &self.spec.goal {
            PlanGoal::Race { date, distance_m } => {
                self.race_layout(&self.progression_weeks(), *date, *distance_m)
            }
            PlanGoal::Base { .. } => (
                self.with_hill_sprints(&self.progression_weeks()),
                Vec::new(),
            ),
            PlanGoal::Maintenance => (self.progression_weeks(), Vec::new()),
            PlanGoal::PostRace { race } => (self.recovery_weeks(race), Vec::new()),
        }
    }

    /// A race plan's training `weeks`, the taper applied to the last of them, then race week with the race `goal`:
    /// its runs before the race as the taper's [`RaceWeekShape`] plans them ([`RaceWeek`]), sessions and easy runs
    /// alike within the method's bound and budget
    /// ([`MethodPlanBuilder::race_week_budget`]) and the ceiling with the race where the race counts toward it. A
    /// race week its time away or limited days hold is easy only, at what that race week keeps of the one planned
    /// without them.
    fn race_layout(
        &self,
        weeks: &[Week],
        race_date: NaiveDate,
        distance_m: f64,
    ) -> (Vec<Week>, Vec<Draft>) {
        let last_week = weeks.last().expect("a race plan has training weeks");
        let tapered = self.guarded(
            last_week.index,
            &self.runs_before(&weeks[..weeks.len() - 1]),
            last_week.run_limit,
            |limit| self.tapered_week(last_week, race_date, limit),
        );
        if self.guard_lowered.get() && !self.held_weeks.contains(&tapered.index) {
            self.spike_held_weeks.borrow_mut().insert(tapered.index);
        }
        let mut training = weeks[..weeks.len() - 1].to_vec();
        training.push(tapered);
        let last = training.last().expect("training is not empty");
        self.built_volumes
            .borrow_mut()
            .insert(last.index, last.volume());
        let race_band = self
            .spec
            .method
            .race_band(self.spec.anchor_vdot, distance_m)
            .expect("the race band derives from the anchor VDOT");
        let race_step = LeafStep {
            label: Some(step_labels::RACE.to_string()),
            duration_sec: None,
            distance_m: Some(distance_m),
            distance_unit: Some(DistanceUnit::KM),
            pace: Some(race_band),
            intensity: StepIntensity::Interval,
            unread_pace_units: None,
            stated_pace: None,
        };
        let race = self.draft(
            race_date,
            WorkoutKind::Race,
            &[StepNode::Leaf(race_step)],
            None,
        );
        let peak = &weeks[self.spec.peak_week_index() as usize];
        let peak = peak.unscaled();
        let counted = if progression_rule::race_left_out_of_volume(
            race.volume,
            Some(self.spec.current_volume),
        ) {
            0.0
        } else {
            race.volume
        };
        let bound = self
            .builder
            .race_week_bound(self, peak.volume(), last.volume(), race.volume)
            .min(self.spec.volume_ceiling - counted);
        // The method's budget: a share of the peak less the race, or a Copeland week's own normal week less its cuts.
        let race_week_budget = bound
            .min(self.builder.race_week_budget(self, peak, race.volume))
            .max(0.0);
        // No run longer than a Copeland week's normal easy run, or else than the last week's longest easy run (its
        // longest run when it has none), so race week reaches its budget (AC 55) without lengthening one.
        let last_easy: Vec<Draft> = {
            let filtered: Vec<Draft> = last
                .workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Easy && !w.session)
                .cloned()
                .collect();
            if filtered.is_empty() {
                last.workouts.clone()
            } else {
                filtered
            }
        };
        let shape_cap = if self.taper().race_week.easy_cuts.is_some() {
            self.normal_easy_units(peak)
        } else {
            self.whole_units(
                last_easy
                    .iter()
                    .map(|w| w.volume)
                    .max_by(f64::total_cmp)
                    .unwrap_or(0.0),
            )
        };
        let share_trim = self.long_run_share_exceeded(&last.workouts, true);
        let days = self.schedule.race_week_easy_days.clone();
        // Its away days drop their runs and scale the rest, and its held days cap theirs, as a training week's do;
        // the race is exempt (AC 29, 50, 208, 209).
        let held = self.held(training.len() as i32, &days);
        // Race week under the spike guard of every run before it ([`PlanContext::guarded`]).
        let history = self.runs_before(&training);
        let race_week_drafts = self
            .guarded(training.len() as i32, &history, None, |limit| {
                let run_cap = limit
                    .map(|it| shape_cap.min(self.whole_units(it)))
                    .unwrap_or(shape_cap);
                let planned = RaceWeek::new(
                    self,
                    training.len() as i32,
                    race_date,
                    race_band,
                    peak,
                    bound,
                    race_week_budget,
                    run_cap,
                    race.volume,
                    share_trim,
                    limit,
                )
                .runs();
                let runs = if held.blocked.is_empty() {
                    planned
                } else {
                    self.race_week_easy_runs(
                        training.len() as i32,
                        run_cap,
                        share_trim,
                        race.volume,
                        held_days::kept(
                            planned.iter().map(|d| d.volume).kotlin_sum(),
                            days.len() as i32,
                            held.away.len() as i32,
                        ),
                        &held,
                    )
                };
                Week::new(training.len() as i32, runs, Vec::new(), limit)
            })
            .workouts;
        let mut all = race_week_drafts;
        all.push(race);
        (training, all)
    }

    /// Race week `index`'s easy days sharing `budget` as a training week's do, around its `held` days: as many as
    /// keep the method minimum each, none past `run_cap`, within the long-run share beside the race of `race_volume`
    /// when `share_trim`.
    fn race_week_easy_runs(
        &self,
        index: i32,
        run_cap: i32,
        share_trim: bool,
        race_volume: f64,
        budget: f64,
        held: &Held,
    ) -> Vec<Draft> {
        let days: Vec<DayNum> = self
            .schedule
            .race_week_easy_days
            .iter()
            .filter(|d| !held.skip.contains(d))
            .copied()
            .collect();
        let roles = Roles {
            long: None,
            quality: Vec::new(),
            run_cap: Some(run_cap),
            race_week_days: Some(days.clone()),
            held: held.clone(),
            ..Roles::new(None, Vec::new())
        };
        let runs = self.shape(index, budget, budget, &roles, None, 0.0).easy;
        let kept = if share_trim {
            self.within_share(&runs, race_volume)
        } else {
            runs
        };
        kept.iter()
            .map(|(day, units)| self.easy_run(self.date_in(index, *day), *units))
            .collect()
    }
}

/// Race week `index`'s runs before the race on `race_date`, as the taper's [`RaceWeekShape`] plans them on the
/// schedule's race-week days: its sharpener, with its last reps at `race_band`, then its sessions, then easy runs,
/// all within `budget`. See the Kotlin `RaceWeek` class comment for the full shape rules.
struct RaceWeek<'a> {
    plan: &'a PlanContext,
    index: i32,
    race_date: NaiveDate,
    race_band: PaceBand,
    peak: &'a Week,
    bound: f64,
    budget: f64,
    run_cap: i32,
    race_volume: f64,
    share_trim: bool,
    planned: RaceWeekShape,
    long: Option<Draft>,
    days: Vec<DayNum>,
}

impl<'a> RaceWeek<'a> {
    #[allow(clippy::too_many_arguments)]
    fn new(
        plan: &'a PlanContext,
        index: i32,
        race_date: NaiveDate,
        race_band: PaceBand,
        peak: &'a Week,
        bound: f64,
        budget: f64,
        run_cap: i32,
        race_volume: f64,
        share_trim: bool,
        long_limit: Option<f64>,
    ) -> RaceWeek<'a> {
        let planned = plan.taper().race_week.clone();
        let long = kept_long_run(plan, index, race_date, &planned, peak, long_limit);
        let days = {
            let all = &plan.schedule.race_week_easy_days;
            match &long {
                Some(l) => {
                    let day = day_num(l.date);
                    if all.contains(&day) {
                        all.iter().filter(|&&d| d != day).copied().collect()
                    } else {
                        // Kotlin's `minWith(compareBy({ abs(it.ordinal - day.ordinal) }, { it.ordinal }))`: the
                        // nearest day, the earlier winning a tie.
                        let nearest = all
                            .iter()
                            .min_by_key(|&&d| ((d as i32 - day as i32).abs(), d as i32))
                            .copied();
                        all.iter()
                            .filter(|&&d| Some(d) != nearest)
                            .copied()
                            .collect()
                    }
                }
                None => all.clone(),
            }
        };
        RaceWeek {
            plan,
            index,
            race_date,
            race_band,
            peak,
            bound,
            budget,
            run_cap,
            race_volume,
            share_trim,
            planned,
            long,
            days,
        }
    }

    fn days_before(&self, day: DayNum) -> i32 {
        day_num(self.race_date) as i32 - day as i32
    }

    fn runs(&self) -> Vec<Draft> {
        let sharpener = self.planned.sharpener.as_ref().and_then(|s| {
            // Kotlin's `maxByOrNull(::daysBefore)` keeps the first maximum.
            let day = self
                .days
                .iter()
                .filter(|&&d| s.days_before.contains(&self.days_before(d)))
                .min_by_key(|&&d| std::cmp::Reverse(self.days_before(d)))
                .copied()?;
            let steps = self.plan.builder.sharpener(self.plan, s, &self.race_band)?;
            Some(self.session(day, &steps))
        });
        let sharpener = sharpener.filter(|d| {
            d.volume
                <= self.budget.min(self.run_cap as f64 * self.plan.unit)
                    + volume_math::VOLUME_EPSILON
        });
        let allowed = self.plan.schedule.quality_days.len() as i32;
        let count = self
            .planned
            .sessions
            .unwrap_or(allowed - 1)
            .min(allowed - if sharpener.is_some() { 1 } else { 0 })
            .max(0);
        let mut session_days: Vec<DayNum> = Vec::new();
        let taken: Vec<DayNum> = [
            sharpener.as_ref().map(|d| day_num(d.date)),
            self.long.as_ref().map(|d| day_num(d.date)),
        ]
        .into_iter()
        .flatten()
        .collect();
        let mut candidates: Vec<DayNum> = self
            .days
            .iter()
            .copied()
            .filter(|&d| {
                !taken.contains(&d)
                    && self.days_before(d) as i64
                        >= self.plan.spec.method.quality_min_days_before_race()
            })
            .collect();
        // Kotlin's `sortedBy(::daysBefore)`: nearest the race first.
        candidates.sort_by_key(|&d| self.days_before(d));
        for day in candidates {
            if session_days.len() as i32 == count {
                break;
            }
            let all: Vec<DayNum> = taken.iter().chain(session_days.iter()).copied().collect();
            if all.iter().all(|&t| (t as i32 - day as i32).abs() > 1) {
                session_days.push(day);
            }
        }
        let fixed: Vec<Draft> = [sharpener, self.long.clone()]
            .into_iter()
            .flatten()
            .collect();
        let easy_days: Vec<DayNum> = self
            .days
            .iter()
            .filter(|&&d| !taken.contains(&d) && !session_days.contains(&d))
            .copied()
            .collect();
        // Keeping its long run, the week runs its race in a session's place, so the race counts against its budget.
        let left = self.budget
            - fixed.iter().map(|d| d.volume).kotlin_sum()
            - if self.long.is_none() {
                0.0
            } else {
                self.race_volume
            };
        let mut session_days_sorted = session_days.clone();
        session_days_sorted.sort();
        let rest = self
            .planned
            .easy_cuts
            .as_ref()
            .and_then(|cuts| self.normal_week(cuts, &session_days_sorted, &easy_days, left))
            .unwrap_or_else(|| self.shared_week(&session_days_sorted, &easy_days, left));
        let mut runs: Vec<Draft> = fixed.into_iter().chain(rest).collect();
        runs.sort_by_key(|d| d.date);
        if runs.is_empty() {
            self.shakeouts()
        } else {
            runs
        }
    }

    /// `sessionDays`' sessions sized as the peak week's, shortened to `run_cap` (none when not one rep fits, its day
    /// then easy), and `easyDays`' runs the peak week's less `cuts`; None past `budget`.
    fn normal_week(
        &self,
        cuts: &[f64],
        session_days: &[DayNum],
        easy_days: &[DayNum],
        budget: f64,
    ) -> Option<Vec<Draft>> {
        let sessions: Vec<Vec<StepNode>> = if session_days.is_empty() {
            Vec::new()
        } else {
            self.plan
                .sessions_within(
                    self.index,
                    self.plan.schedule.quality_days.len() as i32,
                    self.peak.volume(),
                    Some(self.run_cap),
                )
                .unwrap_or_default()
                .into_iter()
                .take(session_days.len())
                .collect()
        };
        let normal = self.plan.normal_easy_units(self.peak);
        let combined: Vec<DayNum> = easy_days
            .iter()
            .chain(session_days.iter().skip(sessions.len()))
            .copied()
            .collect();
        let mut combined_reversed = combined.clone();
        combined_reversed.sort();
        combined_reversed.reverse();
        let mut easy: Vec<(DayNum, i32)> = combined_reversed
            .iter()
            .enumerate()
            .map(|(from_race, &day)| {
                let cut = cuts.get(from_race).copied().unwrap_or(0.0);
                (
                    day,
                    self.run_cap
                        .min((normal as f64 * (1.0 - cut)) as i32)
                        .max(self.plan.shakeout_units),
                )
            })
            .collect();
        easy.reverse();
        let drafts: Vec<Draft> = session_days
            .iter()
            .take(sessions.len())
            .zip(sessions.iter())
            .map(|(&day, steps)| self.session(day, steps))
            .collect();
        let trimmed = self.trimmed(&easy, &drafts);
        let mut runs = drafts.clone();
        runs.extend(trimmed.iter().map(|&(day, units)| {
            self.plan
                .easy_run(self.plan.date_in(self.index, day), units)
        }));
        if runs.iter().map(|d| d.volume).kotlin_sum() <= budget + volume_math::VOLUME_EPSILON
            && trimmed.len() == easy.len()
        {
            Some(runs)
        } else {
            None
        }
    }

    /// `sessionDays`' sessions sized for `budget` and shortened to `run_cap`, fewer when they do not fit, and
    /// `easyDays` sharing what they leave.
    fn shared_week(
        &self,
        session_days: &[DayNum],
        easy_days: &[DayNum],
        budget: f64,
    ) -> Vec<Draft> {
        let target = budget.max(0.0);
        let roles = Roles {
            long: None,
            quality: session_days.to_vec(),
            run_cap: Some(self.run_cap),
            race_week_days: Some(easy_days.to_vec()),
            ..Roles::new(None, Vec::new())
        };
        // Sessions sized for more than the week keeps would pass their caps of it: sized again for what it keeps.
        let mut session_target = target;
        #[allow(unused_assignments)]
        let mut runs: Vec<Draft> = Vec::new();
        loop {
            let built = self.plan.shape(
                self.index,
                target,
                session_target,
                &roles,
                Some(self.run_cap),
                0.0,
            );
            let drafts: Vec<Draft> = built
                .quality_days
                .iter()
                .zip(built.sessions.iter())
                .map(|(&day, steps)| self.session(day, steps))
                .collect();
            let trimmed = self.trimmed(&built.easy, &drafts);
            runs = drafts.clone();
            runs.extend(trimmed.iter().map(|&(day, units)| {
                self.plan
                    .easy_run(self.plan.date_in(self.index, day), units)
            }));
            let kept = runs.iter().map(|d| d.volume).kotlin_sum();
            let sized = session_target;
            session_target = session_target.min(kept);
            if drafts.is_empty()
                || kept
                    .partial_cmp(&(sized - self.plan.rounding_loss))
                    .is_none_or(|ordering| !ordering.is_lt())
            {
                break;
            }
        }
        // Sessions the week cannot hold leave it easy.
        if !session_days.is_empty()
            && runs.iter().map(|d| d.volume).kotlin_sum() > target + volume_math::VOLUME_EPSILON
        {
            let combined: Vec<DayNum> = easy_days
                .iter()
                .chain(session_days.iter())
                .copied()
                .collect();
            let mut combined_sorted = combined;
            combined_sorted.sort();
            return self.shared_week(&[], &combined_sorted, budget);
        }
        runs
    }

    /// A quality session of `steps` on `day` of race week.
    fn session(&self, day: DayNum, steps: &[StepNode]) -> Draft {
        self.plan.session(self.plan.date_in(self.index, day), steps)
    }

    /// `easy` kept within the long-run share beside `sessions` and the race when `share_trim`
    /// ([`PlanContext::within_share`]).
    fn trimmed(&self, easy: &[(DayNum, i32)], sessions: &[Draft]) -> Vec<(DayNum, i32)> {
        if self.share_trim {
            self.plan.within_share(
                easy,
                self.race_volume + sessions.iter().map(|d| d.volume).kotlin_sum(),
            )
        } else {
            easy.to_vec()
        }
    }

    /// Race week's days nearest the race each holding a shakeout at the method minimum, as many as `bound` holds,
    /// none past `run_cap`: race week when its budget holds no run.
    fn shakeouts(&self) -> Vec<Draft> {
        if self.run_cap < self.plan.shakeout_units {
            return Vec::new();
        }
        let count = (self.days.len() as i32)
            .min(self.plan.floor_units(self.bound).max(0) / self.plan.shakeout_units)
            .max(0) as usize;
        let pairs: Vec<(DayNum, i32)> = self
            .days
            .iter()
            .skip(self.days.len() - count)
            .map(|&d| (d, self.plan.shakeout_units))
            .collect();
        let trimmed = self.trimmed(&pairs, &[]);
        trimmed
            .iter()
            .map(|&(day, units)| {
                self.plan
                    .easy_run(self.plan.date_in(self.index, day), units)
            })
            .collect()
    }
}

/// The [`PeakWeekShape`]'s long run as it was built, on its weekday of race week when that is at least
/// [`RaceWeekShape::long_run_days_before`] days before the race; None without one, or for a day nearer the race or
/// after it, or a race week with no run before the race.
fn kept_long_run(
    plan: &PlanContext,
    index: i32,
    race_date: NaiveDate,
    planned: &RaceWeekShape,
    peak: &Week,
    long_limit: Option<f64>,
) -> Option<Draft> {
    planned.long_run_days_before?;
    let run = peak.workouts.iter().find(|w| w.kind == WorkoutKind::Long)?;
    let day = day_num(run.date);
    if plan.schedule.race_week_easy_days.is_empty()
        || (day_num(race_date) as i32 - day as i32)
            < hard_days::long_run_window(&plan.spec.method, Some(planned)) as i32
    {
        return None;
    }
    if let Some(limit) = long_limit {
        if run.volume > limit + volume_math::VOLUME_EPSILON {
            return None;
        }
    }
    Some(plan.draft(
        plan.date_in(index, day),
        WorkoutKind::Long,
        &run.steps,
        run.note.as_deref(),
    ))
}

impl PlanContext {
    /// A Post-race plan's weeks after `post_race` (SPEC AC 122–128). Recovery week r, days 7r − 6 to 7r after race
    /// day, keeps its scheduled run days nearest its end, at most [`post_race::max_runs`]; each kept day from the
    /// start date on that is no rest day holds one easy run of its [`post_race::share`] of V_race, the plan's current
    /// volume, over the days its week keeps, floored to the unit ([`crate::graded_return::cap`]), within the per-run
    /// guard of the full weeks before it (AC 56), and none under the method minimum.
    fn recovery_weeks(&self, post_race: &RecoveryRace) -> Vec<Week> {
        let distance = post_race.race_distance_m;
        let race_date = post_race.race_date;
        let recovery_weeks =
            crate::post_race::recovery_days(distance) / crate::constants::DAYS_PER_WEEK as i32;
        let mut formula: BTreeMap<NaiveDate, i32> = BTreeMap::new();
        for r in 1..=recovery_weeks {
            let scheduled: Vec<(i32, NaiveDate)> =
                ((crate::constants::DAYS_PER_WEEK as i32 * (r - 1) + 1)
                    ..=(crate::constants::DAYS_PER_WEEK as i32 * r))
                    .map(|it| (it, race_date + Duration::days(it as i64)))
                    .filter(|(_, date)| self.schedule.run_days.contains(&day_num(*date)))
                    .collect();
            let kept_count = crate::post_race::max_runs(distance, r)
                .unwrap_or(scheduled.len() as i32)
                .max(0) as usize;
            let kept = &scheduled[scheduled.len() - kept_count.min(scheduled.len())..];
            for &(day, date) in kept {
                let share = match crate::post_race::share(distance, day) {
                    Some(s) if date >= self.spec.start_date => s,
                    _ => continue,
                };
                let units = crate::graded_return::cap_from_share(
                    share,
                    self.spec.current_volume,
                    kept.len() as i32,
                    self.volume_unit,
                    self.spec.distance_unit,
                );
                formula.insert(date, units);
            }
        }
        let mut earlier: Vec<f64> = Vec::new();
        let mut history: Vec<RunVolume> = self.completed_runs.clone();
        let mut week_runs: Vec<Vec<(NaiveDate, i32)>> = Vec::new();
        for index in 0..self.spec.weeks {
            let limit = self.whole_units(self.per_run_limit(&earlier));
            let guarded_week: Vec<(NaiveDate, i32)> = formula
                .iter()
                .filter(|(date, _)| {
                    calendar_math::week_index_from(self.spec.folder_start(), **date) == index
                })
                .map(|(date, units)| (*date, (*units).min(limit)))
                .filter(|(_, units)| *units >= self.shakeout_units)
                .collect();
            // The week's own run days, without time away: a held day caps its run, one capped under the minimum
            // holds none.
            let held = self.held(
                index,
                &guarded_week
                    .iter()
                    .map(|(d, _)| day_num(*d))
                    .collect::<Vec<_>>(),
            );
            let unscaled: Vec<(NaiveDate, i32)> = guarded_week
                .iter()
                .filter(|(date, _)| {
                    !(held.skip.contains(&day_num(*date)) && !held.away.contains(&day_num(*date)))
                })
                .map(|(date, units)| {
                    (
                        *date,
                        (*units).min(held.caps.get(&day_num(*date)).copied().unwrap_or(*units)),
                    )
                })
                .collect();
            let kept_runs: Vec<(NaiveDate, i32)> = unscaled
                .iter()
                .filter(|(date, _)| !held.away.contains(&day_num(*date)))
                .copied()
                .collect();
            let full = index >= self.spec.lead_in_weeks();
            let scaled = if !full || kept_runs.len() == unscaled.len() {
                kept_runs.clone()
            } else {
                self.scaled_under(
                    &kept_runs,
                    held_days::kept(
                        unscaled.iter().map(|(_, u)| *u).sum::<i32>() as f64,
                        unscaled.len() as i32,
                        (unscaled.len() - kept_runs.len()) as i32,
                    ),
                )
            };
            let runs = if self.spike_guard {
                self.spike_guarded(&scaled, &history)
            } else {
                scaled
            };
            history.extend(runs.iter().map(|(date, units)| RunVolume {
                date: *date,
                volume: *units as f64 * self.unit,
            }));
            if full {
                earlier.extend(runs.iter().map(|(_, units)| *units as f64 * self.unit));
                self.built_volumes.borrow_mut().insert(
                    index,
                    runs.iter().map(|(_, u)| *u).sum::<i32>() as f64 * self.unit,
                );
            }
            week_runs.push(runs);
        }
        let strides = self.builder.strides(&self.bands);
        // Kotlin's `lastOrNull`: the last matching day of the last recovery week.
        let strides_on = strides.as_ref().and_then(|step| {
            let last_week =
                post_race.last_recovery_day() - Duration::days(crate::constants::DAYS_PER_WEEK - 1);
            week_runs
                .iter()
                .flatten()
                .filter(|(date, units)| {
                    *date >= last_week
                        && self.held_days().hold(*date).is_none_or(|h| h.extra)
                        && *units - self.units_of(step) >= self.shakeout_units
                })
                .last()
                .map(|(date, _)| *date)
        });
        week_runs
            .iter()
            .enumerate()
            .map(|(index, runs)| {
                Week::new(
                    index as i32,
                    runs.iter()
                        .map(|(date, units)| {
                            self.recovery_run(
                                *date,
                                *units,
                                strides.as_ref().filter(|_| Some(*date) == strides_on),
                            )
                        })
                        .collect(),
                    Vec::new(),
                    None,
                )
            })
            .collect()
    }

    /// `runs` (date, units, in date order) each shortened to the spike guard's limit after `history` and the runs
    /// before it, floored to the unit, one then under the method minimum dropped.
    fn spike_guarded(
        &self,
        runs: &[(NaiveDate, i32)],
        history: &[RunVolume],
    ) -> Vec<(NaiveDate, i32)> {
        let mut seen = history.to_vec();
        let mut out = Vec::new();
        for &(date, units) in runs {
            let kept = run_spike_guard::limit(date, &seen)
                .map(|l| units.min(self.whole_units(l)))
                .unwrap_or(units);
            if kept >= self.shakeout_units {
                seen.push(RunVolume {
                    date,
                    volume: kept as f64 * self.unit,
                });
                out.push((date, kept));
            }
        }
        out
    }

    /// A recovery run of `units` on `date`, `strides` riding inside it when set.
    fn recovery_run(&self, date: NaiveDate, units: i32, strides: Option<&StepNode>) -> Draft {
        match strides {
            Some(s) => self
                .easy_with(date, units, s)
                .unwrap_or_else(|| self.easy_run(date, units)),
            None => self.easy_run(date, units),
        }
    }

    /// `runs` (date, units) each scaled by the same factor to total at most `bound`, floored to the unit with an
    /// exact multiple kept whole, any then under the method minimum dropped.
    fn scaled_under(&self, runs: &[(NaiveDate, i32)], bound: f64) -> Vec<(NaiveDate, i32)> {
        let total: i32 = runs.iter().map(|(_, u)| *u).sum();
        if (total as f64) <= bound {
            return runs.to_vec();
        }
        runs.iter()
            .map(|(date, units)| {
                (
                    *date,
                    volume_math::whole_units(*units as f64 * bound, total as f64),
                )
            })
            .filter(|(_, u)| *u >= self.shakeout_units)
            .collect()
    }

    /// Race week's `runs` (day, units, in weekday order) shortened, longest first, until the longest keeps the
    /// long-run share of race week with the race's `race_volume`: the taper week took AC 61's exception, so race week
    /// may not take a second. A run that would drop under the method minimum is dropped instead, the one furthest
    /// from the race first, so race week keeps the days nearest the race as its budget trim does.
    fn within_share(&self, runs: &[(DayNum, i32)], race_volume: f64) -> Vec<(DayNum, i32)> {
        let mut kept: Vec<(DayNum, i32)> = runs.to_vec();
        let share = self.spec.method.long_run_max_share();
        while !kept.is_empty() {
            let longest = kept
                .iter()
                .map(|(_, u)| *u)
                .max()
                .expect("kept is not empty");
            if (longest as f64) * self.unit
                <= share
                    * (kept.iter().map(|(_, u)| *u).sum::<i32>() as f64 * self.unit + race_volume)
            {
                break;
            }
            if longest > self.shakeout_units {
                let i = kept
                    .iter()
                    .position(|(_, u)| *u == longest)
                    .expect("the longest is in kept");
                kept[i].1 = longest - 1;
            } else {
                kept.remove(0);
            }
        }
        kept
    }

    /// Whether `draft` is an easy or long run, not a session its method runs easy
    /// ([`MethodPlanBuilder::as_easy`]).
    fn easy_or_long(&self, draft: &Draft) -> bool {
        (draft.kind == WorkoutKind::Easy && !draft.session) || draft.kind == WorkoutKind::Long
    }

    /// Whether every easy and long run among `drafts` keeps the method minimum, any extra it carries aside.
    fn keeps_minimum(&self, drafts: &[Draft]) -> bool {
        drafts.iter().filter(|d| self.easy_or_long(d)).all(|d| {
            volume_of(
                &d.steps.iter().take(1).cloned().collect::<Vec<_>>(),
                self.volume_unit,
                false,
            ) >= self.spec.method.easy_run_minimum() - volume_math::VOLUME_EPSILON
        })
    }

    /// Whether a week's longest easy or long run passes the method's long-run share of the week (AC 61), its easy
    /// runs held to a cap ([`HeldDays::hold`]) counted as runs fewer
    /// ([`TrainingMethod::long_run_passes_share`]), as the analysis counts them
    /// ([`PlanIntent::caps_run`](crate::plan_intent::PlanIntent::caps_run)).
    fn long_run_share_exceeded(&self, workouts: &[Draft], upper_share: bool) -> bool {
        let longest = match workouts
            .iter()
            .filter(|d| self.easy_or_long(d))
            .map(|d| d.volume)
            .max_by(f64::total_cmp)
        {
            Some(v) => v,
            None => return false,
        };
        let volumes: Vec<f64> = workouts.iter().map(|d| d.volume).collect();
        let capped = workouts.iter().filter(|d| self.is_capped(d)).count() as i32;
        !self
            .spec
            .method
            .long_run_passes_share(longest, &volumes, capped)
            || !daniels_bands::long_run_keeps_cap(
                longest,
                &volumes,
                capped,
                if self.daniels_bands {
                    Some(self.max_run_units as f64 * self.unit)
                } else {
                    None
                },
                upper_share,
            )
    }

    /// Week `index` at about `target`: the long run, the method's sessions and easy runs sharing the rest, no easy
    /// run longer than the long run, no run above the method's long-run share in a week of enough runs to be held to
    /// it and, with a `run_limit`, no run, session included, above it (SPEC AC 56). A target the week's runs cannot
    /// hold under those caps is lowered until they can, so the week comes in under its target. Its shakeouts sit
    /// outside the target.
    pub fn week(&self, index: i32, target: f64, roles: &Roles, run_limit: Option<f64>) -> Week {
        let limit_units = run_limit.map(|l| self.whole_units(l));
        let shakeouts: Vec<Draft> = roles
            .shakeouts
            .iter()
            .map(|&d| {
                self.draft(
                    self.date_in(index, d),
                    WorkoutKind::Easy,
                    &[StepNode::Leaf(self.builder.easy(self.shakeout_units, self))],
                    self.builder.easy_note(),
                )
            })
            .collect();
        let shakeout_volume: f64 = shakeouts.iter().map(|d| d.volume).kotlin_sum();
        let mut t = target;
        let mut kept: Option<Week> = None;
        // What an Upper week's cap holds it to, its sessions sized for that instead of its target.
        let mut upper_sized: Option<f64> = None;
        loop {
            let mut sized = t.min(upper_sized.unwrap_or(t));
            let mut shaped = self.shape(index, t, sized, roles, limit_units, shakeout_volume);
            // Its sessions are sized for what the week keeps once its caps take their part, so they keep their caps
            // of it.
            while t - shaped.capped as f64 * self.unit < sized {
                sized = t - shaped.capped as f64 * self.unit;
                shaped = self.shape(index, t, sized, roles, limit_units, shakeout_volume);
            }
            // Lowered past what its runs can each hold at the method minimum, the week stays at the last target they
            // could.
            if !shaped.holds {
                if let Some(k) = kept {
                    return k;
                }
            }
            let week = self.build(index, &shaped, &shakeouts, run_limit, roles);
            let structured = week.volume() - shakeout_volume;
            // Only the caps take volume (SPEC AC 53): a week short by what they took holds while its long run keeps
            // the share.
            let held = shaped.capped == 0
                || roles.run_cap.is_some()
                || !self.long_run_share_exceeded(&week.workouts, true);
            if (structured >= t - shaped.capped as f64 * self.unit - self.rounding_loss && held)
                || t <= self.rounding_loss
            {
                return week;
            }
            // A Daniels cap holds the week under its target ([`daniels_bands`]): lowering the target would only
            // lower the cap, so the week keeps it, its sessions sized again for what it holds until they keep their
            // caps of it.
            if shaped.cap_bound && shaped.holds && held {
                if structured >= sized - self.rounding_loss
                    || structured >= upper_sized.unwrap_or(f64::INFINITY)
                {
                    return week;
                }
                upper_sized = Some(structured);
                continue;
            }
            if shaped.holds {
                kept = Some(week);
            }
            t = self.floor_units(structured) as f64 * self.unit;
        }
    }

    /// The runs of week `index` at exactly `target`, in whole units, and the one place a week drops runs: the most
    /// sessions, sized for `session_target`, that fit their caps, then the most easy runs, whose first shape keeps
    /// every run at the method minimum. See the Kotlin `shape` comment for the full ordering.
    fn shape(
        &self,
        index: i32,
        target: f64,
        session_target: f64,
        roles: &Roles,
        limit_units: Option<i32>,
        shakeout_volume: f64,
    ) -> Shape {
        let upper = self.upper_week(index) && roles.run_cap.is_none();
        // No run of a Daniels week, session included, past its longest run ([`daniels_bands`]).
        let run_limit_units = if self.daniels_bands {
            Some(limit_units.unwrap_or(i32::MAX).min(self.max_run_units))
        } else {
            limit_units
        };
        let share_cap = roles.run_cap.unwrap_or_else(|| {
            volume_math::floor_units(
                self.spec.method.long_run_max_share()
                    * (target + shakeout_volume - self.rounding_loss),
                self.unit,
            )
            .max(0)
        });
        let long_days: BTreeSet<DayNum> = roles.long.into_iter().collect();
        let min_easy = if roles.long.is_some() && self.spec.full_week_of(index).is_some() {
            MIN_NON_QUALITY_RUNS - 1
        } else {
            0
        };
        // Every session count that fits its caps, most first; none leaves an easy-only week.
        let mut session_counts: Vec<Vec<Vec<StepNode>>> = Vec::new();
        for count in (1..=roles.quality.len() as i32).rev() {
            if let Some(s) = self.sessions_within(index, count, session_target, run_limit_units) {
                session_counts.push(s);
            }
        }
        session_counts.push(Vec::new());
        let mut first: Option<Shape> = None;
        for sessions in session_counts {
            let quality_days = pick_spaced(&roles.quality, sessions.len() as i32, &long_days);
            let scheduled: Vec<DayNum> = match &roles.race_week_days {
                Some(r) => r.clone(),
                None => self
                    .schedule
                    .run_days
                    .iter()
                    .filter(|&&d| {
                        !long_days.contains(&d)
                            && !quality_days.contains(&d)
                            && !roles.shakeouts.contains(&d)
                            && !roles.held.skip.contains(&d)
                            && self.started(index, d)
                    })
                    .copied()
                    .collect(),
            };
            let available = volume_math::floor_units(
                target
                    - sessions
                        .iter()
                        .map(|s| volume_of(s, self.volume_unit, false))
                        .kotlin_sum(),
                self.unit,
            )
            .max(0);
            for easy_count in (min_easy.min(scheduled.len() as i32)..=scheduled.len() as i32).rev()
            {
                let easy_count = easy_count as usize;
                let runs = long_days.len() + sessions.len() + easy_count + roles.shakeouts.len();
                // A run cap stands in for the share; without one, a week of too few runs to be held to the share
                // splits evenly instead.
                let even =
                    roles.run_cap.is_none() && !self.spec.method.long_run_share_binds(runs as i32);
                // An Upper week of enough runs also holds its long run to the band's share of the week, rounded up
                // when runs held to it rounded down could not carry the week (within the tolerance rule 2 allows).
                let upper_share = if upper && runs as i32 >= daniels_bands::UPPER_SHARE_MIN_RUNS {
                    let share = daniels_bands::UPPER_LONG_RUN_SHARE * (target + shakeout_volume);
                    let whole = volume_math::whole_units(share, self.unit);
                    Some(
                        if whole * (runs as i32) < self.whole_units(target + shakeout_volume) {
                            volume_math::ceil_units(share, self.unit)
                        } else {
                            whole
                        },
                    )
                } else {
                    None
                };
                let cap = if even {
                    available
                } else {
                    share_cap.min(upper_share.unwrap_or(share_cap))
                };
                let max_run = run_limit_units.map(|l| cap.min(l)).unwrap_or(cap);
                // The long run grows past its share only as far as the easy runs need to stay under it.
                let divisor = easy_count as i32 + 1;
                let grown = volume_math::floor_units(LONG_RUN_SHARE * target, self.unit)
                    .max(available / divisor + if available % divisor == 0 { 0 } else { 1 });
                let long_run = roles.long.map(|d| {
                    (
                        d,
                        max_run.min(roles.long_cap.unwrap_or(max_run)).min(if even {
                            available / divisor
                        } else {
                            grown
                        }),
                    )
                });
                let long = long_run.map(|(_, u)| u);
                let run_cap = long.unwrap_or(max_run);
                let easy_days: Vec<DayNum> = match &roles.race_week_days {
                    Some(r) => r
                        .iter()
                        .skip(r.len().saturating_sub(easy_count))
                        .copied()
                        .collect(),
                    None => {
                        let fixed: BTreeSet<DayNum> = long_days
                            .iter()
                            .chain(quality_days.iter())
                            .chain(roles.shakeouts.iter())
                            .copied()
                            .collect();
                        pick_spaced(&scheduled, easy_count as i32, &fixed)
                    }
                };
                let shares: Vec<i32> =
                    distribute((available - long.unwrap_or(0)).max(0), easy_count as i32)
                        .iter()
                        .map(|&u| u.min(run_cap))
                        .collect();
                // A held day's run takes no more than its cap (SPEC AC 33, 34, 50).
                let easy_units: Vec<i32> = easy_days
                    .iter()
                    .zip(shares.iter())
                    .map(|(&day, &units)| {
                        units.min(roles.held.caps.get(&day).copied().unwrap_or(units))
                    })
                    .collect();
                let holds = (long.is_none() || long.expect("some") >= self.shakeout_units)
                    && easy_units.iter().all(|&u| u >= self.shakeout_units);
                if !holds && first.is_some() {
                    continue;
                }
                // What capped easy runs cannot carry lengthens the sessions' warm-up and cool-down, each session
                // still no longer than the long run; the rest is left unplanned.
                let spare = available - long.unwrap_or(0) - easy_units.iter().sum::<i32>();
                let shape = Shape {
                    sessions: sessions.clone(),
                    quality_days: quality_days.clone(),
                    long: long_run,
                    easy: easy_days
                        .iter()
                        .zip(easy_units.iter())
                        .map(|(&d, &u)| (d, u))
                        .collect(),
                    spare,
                    run_cap,
                    holds,
                    capped: shares.iter().sum::<i32>() - easy_units.iter().sum::<i32>(),
                    cap_bound: self.daniels_bands
                        && roles.run_cap.is_none()
                        && long.is_some()
                        && long.expect("some")
                            >= (upper_share.unwrap_or(self.max_run_units)).min(self.max_run_units),
                };
                if holds {
                    return shape;
                }
                first = Some(shape);
            }
        }
        // A lead-in whose long run cannot keep the minimum on its own keeps no run: no other run could be longer.
        if min_easy == 0 && roles.long.is_some() {
            return Shape {
                sessions: Vec::new(),
                quality_days: Vec::new(),
                long: None,
                easy: Vec::new(),
                spare: 0,
                run_cap: 0,
                holds: true,
                capped: 0,
                cap_bound: false,
            };
        }
        first.expect("a shape holds")
    }

    /// Week `index` built from `shape` on `roles`, with its `shakeouts`. The method's extra rides inside its run's
    /// share, so a run with strides is no longer than any other easy run; a run that would fall under the method
    /// minimum beside it goes without.
    fn build(
        &self,
        index: i32,
        shape: &Shape,
        shakeouts: &[Draft],
        run_limit: Option<f64>,
        roles: &Roles,
    ) -> Week {
        let run_days: Vec<DayNum> = self
            .schedule
            .run_days
            .iter()
            .filter(|d| !roles.held.skip.contains(d))
            .copied()
            .collect();
        let extra = self
            .builder
            .extra(self, self.spec.full_week_of(index))
            .filter(|_| run_days.len() as i32 > MIN_NON_QUALITY_RUNS);
        // A week split evenly between its uncapped runs: only a capped run carries it.
        let even_split = self.splits_evenly(&roles.held);
        let padded: Vec<Vec<StepNode>> = shape
            .sessions
            .iter()
            .zip(distribute(shape.spare, shape.sessions.len() as i32))
            .map(|(steps, units)| {
                self.padded(
                    steps,
                    units.min(
                        volume_math::floor_units(
                            shape.run_cap as f64 * self.unit
                                - volume_of(steps, self.volume_unit, false),
                            self.unit,
                        )
                        .max(0),
                    ),
                )
            })
            .collect();
        let mut others: Vec<Draft> = shape
            .quality_days
            .iter()
            .zip(padded.iter())
            .map(|(&day, steps)| self.session(self.date_in(index, day), steps))
            .collect();
        for &(day, units) in &shape.easy {
            let date = self.date_in(index, day);
            let with_extra = extra
                .as_ref()
                .filter(|(d, _)| {
                    *d == day
                        && !roles.held.plain.contains(&day)
                        && (!even_split || roles.held.caps.contains_key(&day))
                })
                .and_then(|(_, step)| self.easy_with(date, units, step));
            others.push(with_extra.unwrap_or_else(|| self.easy_run(date, units)));
        }
        others.extend(shakeouts.iter().cloned());
        let long = shape.long.as_ref().map(|&(day, units)| {
            let mut step = self
                .builder
                .easy(self.even_split_long(units, &others, roles), self);
            step.label = Some(step_labels::LONG.to_string());
            self.draft(
                self.date_in(index, day),
                WorkoutKind::Long,
                &[StepNode::Leaf(step)],
                self.builder.easy_note(),
            )
        });
        let mut workouts: Vec<Draft> = Vec::new();
        if let Some(l) = long {
            workouts.push(l);
        }
        workouts.extend(others);
        workouts.sort_by_key(|d| d.date);
        Week::new(index, workouts, shape.quality_days.clone(), run_limit)
    }

    /// A quality session of `steps` on `date`, or the easy run its method runs instead
    /// ([`MethodPlanBuilder::as_easy`]).
    fn session(&self, date: NaiveDate, steps: &[StepNode]) -> Draft {
        let week_offset = date_stretch::days_between_long(self.spec.folder_start(), date) as i32
            / crate::constants::DAYS_PER_WEEK as i32;
        let easy = self
            .spec
            .full_week_of(week_offset)
            .and_then(|it| self.builder.as_easy(self, it, steps));
        match easy {
            None => self.draft(date, WorkoutKind::Quality, steps, None),
            Some(easy) => {
                let mut d = self.draft(date, WorkoutKind::Easy, &easy, self.builder.easy_note());
                d.session = true;
                d
            }
        }
    }

    /// Whether a week's `held` caps leave it two uncapped run days or fewer, so it is split evenly between them
    /// (AC 39).
    fn splits_evenly(&self, held: &Held) -> bool {
        self.schedule
            .run_days
            .iter()
            .filter(|d| !held.skip.contains(d))
            .filter(|&&d| !held.caps.contains_key(&d))
            .count()
            <= MIN_NON_QUALITY_RUNS as usize
    }

    /// A long run of `units` beside `others`, a week's other workouts: in a week with capped runs that leave it too
    /// few uncapped runs to be held to the long-run share and past the share, no longer than its longest uncapped
    /// other run, as the even split it is judged by needs.
    fn even_split_long(&self, units: i32, others: &[Draft], roles: &Roles) -> i32 {
        let capped: Vec<&Draft> = others.iter().filter(|d| self.is_capped(d)).collect();
        if roles.run_cap.is_some() || capped.is_empty() {
            return units;
        }
        let share = self.spec.method.long_run_max_share()
            * (units as f64 * self.unit + others.iter().map(|d| d.volume).kotlin_sum());
        if self
            .spec
            .method
            .long_run_share_binds(others.len() as i32 + 1 - capped.len() as i32)
            || (units as f64) * self.unit <= share + volume_math::VOLUME_EPSILON
        {
            return units;
        }
        let next = match others
            .iter()
            .filter(|d| !capped.contains(d))
            .map(|d| d.volume)
            .max_by(f64::total_cmp)
        {
            Some(v) => v,
            None => return units,
        };
        units.min(self.whole_units(next))
    }

    /// Each plan day's run cap in the method's unit, as [`PlanIntent::run_caps`] records it
    /// ([`HeldDays::hold`]).
    pub fn run_caps(&self) -> BTreeMap<NaiveDate, f64> {
        let mut out = BTreeMap::new();
        let mut date = self.spec.start_date;
        while date <= self.spec.end_date() {
            if let Some(h) = self.held_days().hold(date) {
                if let Some(cap_units) = h.cap_units {
                    out.insert(date, cap_units as f64 * self.unit);
                }
            }
            date += Duration::days(1);
        }
        out
    }

    /// Whether `draft` is an easy run its day holds to a cap (SPEC AC 33, 34, 51, 58;
    /// [`PlanIntent::caps_run`](crate::plan_intent::PlanIntent::caps_run)).
    fn is_capped(&self, draft: &Draft) -> bool {
        draft.kind == WorkoutKind::Easy
            && self
                .held_days()
                .hold(draft.date)
                .is_some_and(|h| h.cap_units.is_some())
    }

    /// The whole units `step` takes out of the run it rides in.
    fn units_of(&self, step: &StepNode) -> i32 {
        volume_math::ceil_units(
            volume_of(std::slice::from_ref(step), self.volume_unit, false),
            self.unit,
        )
    }

    /// An easy run of `units` on `date`.
    fn easy_run(&self, date: NaiveDate, units: i32) -> Draft {
        self.draft(
            date,
            WorkoutKind::Easy,
            &[StepNode::Leaf(self.builder.easy(units, self))],
            self.builder.easy_note(),
        )
    }

    /// An easy run of `units` on `date`, the method's `extra` (strides, hill sprints) riding inside its whole
    /// units, so it is no longer than without; None when what is left beside `extra` falls under the method
    /// minimum.
    fn easy_with(&self, date: NaiveDate, units: i32, extra: &StepNode) -> Option<Draft> {
        let left = units - self.units_of(extra);
        if left < self.shakeout_units {
            return None;
        }
        Some(self.draft(
            date,
            WorkoutKind::Easy,
            &[StepNode::Leaf(self.builder.easy(left, self)), extra.clone()],
            self.builder.easy_note(),
        ))
    }

    /// Whether a Base plan's full week `full_week` holds a session: from week ⌊N/2⌋ on, every other week (SPEC AC
    /// 116).
    pub fn base_quality_week(&self, full_week: i32) -> bool {
        let first = self.spec.build_weeks() / 2;
        full_week >= first && (full_week - first) % 2 == 0
    }

    /// A Base plan's `weeks` with the builder's hill sprints (SPEC AC 115) on a plain easy run of each full week
    /// that is no down week, on a day its time away and limited days leave alone, spread furthest from the week's
    /// other runs. The reps ride inside the run's whole units ([`PlanContext::easy_with`]), so a week whose run would
    /// fall under the method minimum, or whose long run they would take past the share, carries none; the builder's
    /// count goes on from the last week that carried them.
    fn with_hill_sprints(&self, weeks: &[Week]) -> Vec<Week> {
        let mut hill_weeks = 0;
        let mut result = weeks.to_vec();
        let all: Vec<Draft> = weeks.iter().flat_map(|w| w.workouts.clone()).collect();
        let keep_guard = self.spike_guard && self.first_spike(&all).is_none();
        for i in 0..weeks.len() {
            let with_hills = match self.hilled(&weeks[i], hill_weeks) {
                Some(w) => w,
                None => continue,
            };
            if keep_guard {
                let probe: Vec<Draft> = result
                    .iter()
                    .enumerate()
                    .flat_map(|(j, w)| {
                        if j == i {
                            with_hills.workouts.clone()
                        } else {
                            w.workouts.clone()
                        }
                    })
                    .collect();
                if self.first_spike(&probe).is_some() {
                    continue;
                }
            }
            hill_weeks += 1;
            result[i] = with_hills;
        }
        result
    }

    /// `week` with its hill sprints, or None when it carries none.
    fn hilled(&self, week: &Week, hill_weeks: i32) -> Option<Week> {
        let full_week = self.spec.full_week_of(week.index)?;
        if week.down_week {
            return None;
        }
        let easy: Vec<usize> = week
            .workouts
            .iter()
            .enumerate()
            .filter(|(_, w)| w.kind == WorkoutKind::Easy && !w.session)
            .map(|(i, _)| i)
            .collect();
        let hills =
            self.builder
                .hill_sprints(full_week, hill_weeks, easy.len() as i32, &self.bands)?;
        let held = self.held(week.index, &self.schedule.run_days);
        if self.splits_evenly(&held) {
            return None;
        }
        // Kotlin filters `easy` (a filter of `week.workouts`) to plain single-step runs on unblocked days, then
        // replaces the one on the picked day by identity; the index track is that identity.
        let plain: Vec<usize> = easy
            .into_iter()
            .filter(|&i| {
                week.workouts[i].steps.len() == 1
                    && !held.blocked.contains(&day_num(week.workouts[i].date))
            })
            .collect();
        if plain.is_empty() {
            return None;
        }
        let others: BTreeSet<DayNum> = week
            .workouts
            .iter()
            .enumerate()
            .filter(|(i, _)| !plain.contains(i))
            .map(|(_, w)| day_num(w.date))
            .collect();
        let plain_days: Vec<DayNum> = plain
            .iter()
            .map(|&i| day_num(week.workouts[i].date))
            .collect();
        let day = *pick_spaced(&plain_days, 1, &others).first()?;
        let run_idx = *plain
            .iter()
            .find(|&&i| day_num(week.workouts[i].date) == day)?;
        let run = &week.workouts[run_idx];
        let hill_run = self.easy_with(run.date, self.whole_units(run.volume), &hills)?;
        let mut workouts = week.workouts.clone();
        workouts[run_idx] = hill_run;
        let with_hills = Week::new(
            week.index,
            workouts,
            week.quality_days.clone(),
            week.run_limit,
        )
        .with_before_away(week.unscaled().clone());
        let with_hills = if week.down_week {
            with_hills.with_down_week()
        } else {
            with_hills
        };
        if self.long_run_share_exceeded(&with_hills.workouts, true) {
            return None;
        }
        Some(with_hills)
    }

    /// The builder's sessions for `target` in week `index`, their reps shrunk by sizing them for a lower target
    /// until each fits in `limit_units` (a quality session is a run for the per-run guard); None when none fits.
    fn sessions_within(
        &self,
        index: i32,
        count: i32,
        target: f64,
        limit_units: Option<i32>,
    ) -> Option<Vec<Vec<StepNode>>> {
        // Only full weeks plan sessions; the lead-in plans none.
        let full_week = self
            .spec
            .full_week_of(index)
            .expect("week plans sessions but is no full week");
        let limit_units = match limit_units {
            None => return self.builder.sessions(self, full_week, count, target),
            Some(l) => l,
        };
        let limit = limit_units as f64 * self.unit;
        let mut t = target;
        loop {
            let sessions = self.builder.sessions(self, full_week, count, t);
            let longest = sessions
                .as_ref()
                .map(|s| {
                    s.iter()
                        .map(|it| volume_of(it, self.volume_unit, false))
                        .fold(0.0, f64::max)
                })
                .unwrap_or(0.0);
            if longest <= limit + volume_math::VOLUME_EPSILON {
                return sessions;
            }
            if t <= 0.0 {
                return None;
            }
            // Scaling the target by the overshoot jumps close; the unit step guarantees progress.
            t = (t - self.unit).min(t * limit / longest).max(0.0);
        }
    }

    /// `planned`'s longest run when its per-run guard shortened it: built to the same target without the guard, the
    /// week's longest run would be longer. None for a week built without a guard or one the guard left alone.
    pub fn guarded_longest_run(&self, planned: &Week) -> Option<f64> {
        // The guard shortens the week as built, before its away days scale it.
        let week = planned.unscaled();
        week.run_limit?;
        let longest = week
            .workouts
            .iter()
            .map(|w| w.volume)
            .fold(f64::NEG_INFINITY, |acc, v| if v > acc { v } else { acc });
        let full_week = self.spec.full_week_of(week.index).expect("no full week");
        let unguarded = self.week(
            week.index,
            self.spec
                .volume_ceiling
                .min(self.levels[(full_week - 1) as usize]),
            &self.full_week_roles,
            None,
        );
        let unguarded_longest = unguarded
            .workouts
            .iter()
            .map(|w| w.volume)
            .fold(f64::NEG_INFINITY, |acc, v| if v > acc { v } else { acc });
        if unguarded_longest > longest + volume_math::VOLUME_EPSILON {
            Some(longest)
        } else {
            None
        }
    }

    /// `steps` with `units` more easy running split over the warm-up and cool-down. Each method writes these steps
    /// in its volume unit (Daniels a distance in metres, Singles a time in seconds), so a unit adds to that amount.
    fn padded(&self, steps: &[StepNode], units: i32) -> Vec<StepNode> {
        if units == 0 {
            return steps.to_vec();
        }
        let warmup = (units + 1) / 2;
        let cooldown = units / 2;
        steps
            .iter()
            .map(|node| match node {
                StepNode::Leaf(leaf) => {
                    let add = match leaf.intensity {
                        StepIntensity::Warmup => Some(warmup),
                        StepIntensity::Cooldown => Some(cooldown),
                        _ => None,
                    };
                    match add {
                        None => node.clone(),
                        Some(add) => {
                            let mut leaf2 = leaf.clone();
                            if let Some(distance_m) = leaf.distance_m {
                                leaf2.distance_m = Some(distance_m + add as f64 * self.unit);
                            } else {
                                leaf2.duration_sec = Some(
                                    leaf.duration_sec.expect("a timed step")
                                        + crate::num::kotlin_round(add as f64 * self.unit) as i32,
                                );
                            }
                            StepNode::Leaf(leaf2)
                        }
                    }
                }
                other => other.clone(),
            })
            .collect()
    }

    /// The last training week with every long run and quality session inside its taper window before the race
    /// turned into a shakeout at the method minimum. The rest of the week keeps its volume less what the cut runs
    /// carried, so an early-week race (Monday to Wednesday) tapers from the days before it instead of following a
    /// long run.
    fn tapered_week(&self, week: &Week, race_date: NaiveDate, run_limit: Option<f64>) -> Week {
        let unscaled = self.taper_on(
            week.unscaled(),
            &self.full_week_roles,
            f64::INFINITY,
            race_date,
            run_limit,
        );
        if week.before_away.is_none() {
            return unscaled;
        }
        let bound = self.scaled_target(&unscaled);
        self.keeping_minimum(&self.roles_for(week.index, bound), |roles| {
            self.taper_on(week, roles, bound, race_date, run_limit)
        })
    }

    /// `week` tapered on `roles` before the race on `race_date`, in all at most `bound`, no run past `run_limit`.
    fn taper_on(
        &self,
        week: &Week,
        roles: &Roles,
        bound: f64,
        race_date: NaiveDate,
        run_limit: Option<f64>,
    ) -> Week {
        let days_before =
            |day: DayNum| date_stretch::days_between_long(self.date_in(week.index, day), race_date);
        let long_out = roles.long.filter(|&d| {
            days_before(d)
                < hard_days::long_run_window(&self.spec.method, Some(&self.taper().race_week))
        });
        let quality_out: Vec<DayNum> = week
            .quality_days
            .iter()
            .copied()
            .filter(|&d| days_before(d) < self.spec.method.quality_min_days_before_race())
            .collect();
        let mut out: Vec<DayNum> = Vec::new();
        if let Some(l) = long_out {
            out.push(l);
        }
        out.extend(quality_out.iter().copied());
        if out.is_empty() {
            if week.volume() <= bound + volume_math::VOLUME_EPSILON && run_limit == week.run_limit {
                return week.clone();
            }
            return self.week_under(week.index, bound.min(week.volume()), run_limit, roles);
        }
        let cut: f64 = week
            .workouts
            .iter()
            .filter(|w| out.contains(&day_num(w.date)))
            .map(|w| w.volume)
            .kotlin_sum();
        let long_units = self.whole_units(
            week.workouts
                .iter()
                .filter(|w| w.kind == WorkoutKind::Long)
                .map(|w| w.volume)
                .kotlin_sum(),
        );
        let taper_roles = Roles {
            long: roles.long.filter(|d| long_out != Some(*d)),
            quality: roles
                .quality
                .iter()
                .copied()
                .filter(|d| !quality_out.contains(d))
                .collect(),
            shakeouts: out.clone(),
            run_cap: Some(long_units),
            ..roles.clone()
        };
        // The shakeouts sit outside the target, so the bound leaves room for them.
        let shakeouts = out.len() as f64
            * volume_of(
                &[StepNode::Leaf(self.builder.easy(self.shakeout_units, self))],
                self.volume_unit,
                false,
            );
        self.week(
            week.index,
            (week.volume() - cut).min(bound - shakeouts),
            &taper_roles,
            run_limit,
        )
    }

    pub fn date_in(&self, week_index: i32, day: DayNum) -> NaiveDate {
        self.spec.folder_start() + Duration::weeks(week_index as i64) + Duration::days(day as i64)
    }

    fn draft(
        &self,
        date: NaiveDate,
        kind: WorkoutKind,
        steps: &[StepNode],
        note: Option<&str>,
    ) -> Draft {
        Draft {
            date,
            kind,
            steps: steps.to_vec(),
            note: note.map(|n| n.to_string()),
            volume: volume_of(steps, self.volume_unit, false),
            session: false,
        }
    }

    /// `draft` titled, encoded and dated against the folder Monday, as intervals.icu dates it (SPEC AC 131).
    pub fn planned(&self, draft: &Draft) -> PlannedWorkout {
        let encoded = workout_encoder::encode(&draft.steps, self.spec.distance_unit)
            .expect("generated steps encode");
        let days = date_stretch::days_between_long(self.spec.folder_start(), draft.date);
        PlannedWorkout {
            day: days as i32,
            date: draft.date,
            week_index: (days / crate::constants::DAYS_PER_WEEK) as i32,
            kind: draft.kind,
            steps: draft.steps.clone(),
            name: crate::title_deriver::derive(
                &WorkoutDoc {
                    steps: draft.steps.clone(),
                },
                None,
                self.spec.method.title_style(),
                self.spec.distance_unit,
            )
            .expect("titles derive"),
            description: match &draft.note {
                None => encoded,
                Some(note) => format!("{note}\n\n{encoded}"),
            },
            volume: draft.volume,
        }
    }

    /// Whether `training` and `race_week` keep the plan's invariants: every run keeps the method minimum and the
    /// spike guard ([`run_spike_guard`]), no week passes the ceiling, the longest easy or long run passes the
    /// long-run share in no more than the allowed, non-consecutive full weeks (AC 61, 134), and the method's shape
    /// holds over the full weeks, the weeks built around time away ([`PlanIntent::held_week_indexes`]) left out of
    /// the share and shape checks they cannot keep (AC 39, 182).
    pub fn fits(&self, training: &[Week], race_week: &[Draft]) -> bool {
        let method = &self.spec.method;
        // A race longer than the athlete's current week is left out of the ceiling where rule 1 leaves it out.
        let race_week_kept: f64 = race_week
            .iter()
            .filter(|d| {
                !(d.kind == WorkoutKind::Race
                    && progression_rule::race_left_out_of_volume(
                        d.volume,
                        Some(self.spec.current_volume),
                    ))
            })
            .map(|d| d.volume)
            .kotlin_sum();
        let mut volumes: Vec<f64> = training.iter().map(|w| w.volume()).collect();
        volumes.push(race_week_kept);
        // The shape judges race week by its training, as rule 5 does ([`crate::daniels_plan_builder::shape_volume`]).
        let races: Vec<(f64, bool)> = race_week
            .iter()
            .filter(|d| d.kind == WorkoutKind::Race)
            .map(|d| (d.volume, Some(d.date) == self.spec.race_date()))
            .collect();
        let mut shape_volumes: Vec<f64> = training.iter().map(|w| w.volume()).collect();
        shape_volumes.push(daniels_plan_builder::shape_volume(
            race_week.iter().map(|d| d.volume).kotlin_sum(),
            &races,
            Some(self.spec.current_volume),
        ));
        // Full-week positions of the weeks built around time away, race week included.
        let away: BTreeSet<i32> = self
            .held_weeks
            .iter()
            .chain(self.spike_held_weeks.borrow().iter())
            .filter(|&&it| it >= self.spec.lead_in_weeks())
            .map(|&it| it - self.spec.lead_in_weeks())
            .collect();
        let recovery = !self.spec.goal.r#type().has_long_runs();
        let mut combined: Vec<(i32, Vec<Draft>)> = Vec::new();
        for w in training
            .iter()
            .skip(self.spec.lead_in_weeks().max(0) as usize)
        {
            combined.push((combined.len() as i32, w.workouts.clone()));
        }
        combined.push((combined.len() as i32, race_week.to_vec()));
        let exceptions: Vec<i32> = combined
            .iter()
            .filter(|&(i, workouts)| {
                // A week without a long run takes no share check: one its away days left without one (AC 39), one
                // its limited weekdays leave too few run days for one (AC 40, 58), and every recovery week (AC 126),
                // which the analysis does not hold to the share either ([`PlanType::has_long_runs`]).
                let skip = (away.contains(i) || self.full_week_roles.long.is_none() || recovery)
                    && workouts.iter().all(|w| w.kind != WorkoutKind::Long);
                !skip
            })
            .filter(|&(i, workouts)| {
                self.long_run_share_exceeded(
                    workouts,
                    !self.spec.goal.r#type().has_race() || *i < self.spec.build_weeks(),
                )
            })
            .map(|&(i, _)| i)
            .collect();
        let all_workouts: Vec<Draft> = training
            .iter()
            .flat_map(|w| w.workouts.clone())
            .chain(race_week.iter().cloned())
            .collect();
        self.keeps_minimum(&all_workouts)
            && (!self.spike_guard || self.first_spike(&all_workouts).is_none())
            && volumes
                .iter()
                .all(|v| *v <= self.spec.volume_ceiling + volume_math::VOLUME_EPSILON)
            && exceptions.len() as i32 <= method.long_run_exception_allowance()
            && !exceptions.windows(2).any(|pair| pair[1] == pair[0] + 1)
            && match self.spec.goal.r#type() {
                PlanType::Race => self.builder.shape_holds(
                    &shape_volumes[self.spec.lead_in_weeks().max(0) as usize..],
                    self.spec.build_weeks() - 1,
                    &away,
                ),
                PlanType::Base => self.base_shape_holds(training),
                PlanType::Maintenance | PlanType::PostRace => true,
            }
    }

    /// AC 112 on a Base plan's `training` weeks: among the full weeks that are no down week, hold no away, limited
    /// or return-window day and are not [`PlanContext::spike_held_weeks`], the volume never falls from one week to
    /// the next, and the last is the largest. A hill-sprint run counts at the whole units it was planned at, as its
    /// reps ride inside them (AC 115).
    fn base_shape_holds(&self, training: &[Week]) -> bool {
        let clean: Vec<&Week> = training
            .iter()
            .skip(self.spec.lead_in_weeks().max(0) as usize)
            .filter(|w| {
                !w.down_week
                    && !self.held_weeks.contains(&w.index)
                    && !self.spike_held_weeks.borrow().contains(&w.index)
            })
            .collect();
        let last = match clean.last() {
            Some(l) => *l,
            None => return true,
        };
        let vol = |w: &Week| w.unscaled().volume();
        !clean.windows(2).any(|pair| {
            pair[1].index == pair[0].index + 1
                && vol(pair[1]) < vol(pair[0]) - volume_math::VOLUME_EPSILON
        }) && clean
            .iter()
            .all(|w| vol(w) <= vol(last) + volume_math::VOLUME_EPSILON)
    }
}

/// As many of the schedule's sessions as the method allows a week of `runs` run days and as leave its `long` run an
/// easy run, on `candidates`, spaced as the schedule spaces them (SPEC AC 42).
fn quality_on(
    spec: &PlanSpec,
    schedule: &Schedule,
    candidates: &[DayNum],
    runs: i32,
    long: Option<DayNum>,
) -> Vec<DayNum> {
    let count = (schedule.quality_days.len() as i32)
        .min(spec.method.max_quality_sessions_per_week(runs))
        .min(runs - MIN_NON_QUALITY_RUNS)
        .min(candidates.len() as i32);
    pick_spaced(candidates, count.max(0), &long.into_iter().collect())
}

/// A week's roles around its `held` run days (SPEC AC 40-42, 50): no run on a skipped day, and held days capped;
/// the long run on the nearest run day of the week not blocked when its own is, the earlier winning a tie, and none
/// with fewer than two run days left; as many of the schedule's sessions as the method allows the run days left and
/// as leave the long run an easy run, on the other days not blocked, spaced as the schedule spaces them.
fn roles_around(spec: &PlanSpec, schedule: &Schedule, held: &Held) -> Roles {
    let run_days: Vec<DayNum> = schedule
        .run_days
        .iter()
        .filter(|d| !held.skip.contains(d))
        .copied()
        .collect();
    let open: Vec<DayNum> = run_days
        .iter()
        .filter(|d| !held.blocked.contains(d))
        .copied()
        .collect();
    // Kotlin's `minWithOrNull(compareBy({ abs(it.ordinal - spec.longRunDay.ordinal) }, { it.ordinal }))`: the
    // nearest day to the long-run day, the earlier winning a tie; Rust's `min_by` also keeps the first minimum.
    let long = if run_days.len() >= MIN_NON_QUALITY_RUNS as usize {
        open.iter()
            .min_by_key(|&&d| ((d as i32 - spec.long_run_day as i32).abs(), d as i32))
            .copied()
    } else {
        None
    };
    let open_without_long: Vec<DayNum> =
        open.iter().filter(|&&d| Some(d) != long).copied().collect();
    let quality = quality_on(
        spec,
        schedule,
        &open_without_long,
        run_days.len() as i32,
        long,
    );
    Roles {
        long,
        quality,
        held: held.clone(),
        ..Roles::new(None, Vec::new())
    }
}

/// A spec's built plan: its training weeks (taper applied) and race week, race last.
pub struct Layout {
    pub plan: PlanContext,
    pub training: Vec<Week>,
    pub race_week: Vec<Draft>,
}

impl Layout {
    pub fn workouts(&self) -> Vec<Draft> {
        let mut all: Vec<Draft> = self
            .training
            .iter()
            .flat_map(|w| w.workouts.clone())
            .collect();
        all.extend(self.race_week.iter().cloned());
        all
    }

    pub fn fits(&self) -> bool {
        self.plan.fits(&self.training, &self.race_week)
    }
}

/// [`spec`]'s plan when it fits its ceiling ([`fits_at`]), laid out once; else None.
pub fn generate_if_fits(spec: &PlanSpec) -> Result<Option<GeneratedPlan>, GenerateError> {
    let layout = checked_layout(spec)?;
    Ok(if layout.fits() {
        Some(plan_of(spec, &layout))
    } else {
        None
    })
}

/// [`spec`]'s plan, requiring it to fit its ceiling.
pub fn generate(spec: &PlanSpec) -> Result<GeneratedPlan, GenerateError> {
    let layout = checked_layout(spec)?;
    if !layout.fits() {
        return Err(GenerateError(format!(
            "Ceiling {} does not fit the plan; see PlanRequestValidator.minimumCeiling",
            spec.volume_ceiling
        )));
    }
    Ok(plan_of(spec, &layout))
}

/// [`spec`]'s layout; `R/AGENTS.md` §7: a builder refuses a plan whose start, race date and length disagree.
fn checked_layout(spec: &PlanSpec) -> Result<Layout, GenerateError> {
    if let Some(race_date) = spec.race_date() {
        if spec.weeks != calendar_math::plan_weeks(spec.start_date, race_date) {
            return Err(GenerateError(format!(
                "Plan start {}, race {} and {} weeks disagree",
                spec.start_date, race_date, spec.weeks
            )));
        }
    }
    Ok(layout(spec))
}

/// Whether every week of `plan` that its time away touches keeps at most n − k of n of `unheld`'s, the same plan
/// without its time away, k of its n run days away (SPEC AC 29, 209); race week leaves out the race.
pub fn keeps_away_share(plan: &GeneratedPlan, unheld: &GeneratedPlan) -> bool {
    let spec = &plan.spec;
    let days = schedule(spec);
    let away: BTreeSet<NaiveDate> = spec
        .availability
        .away_stretches()
        .iter()
        .flat_map(|s| s.dates().expect("a valid stretch"))
        .collect();
    let race_week = spec.race_date().map(|_| spec.weeks - 1);
    (spec.lead_in_weeks()..spec.weeks).all(|week| {
        let run_days = if race_week == Some(week) {
            &days.race_week_easy_days
        } else {
            &days.run_days
        };
        let away_days = run_days
            .iter()
            .filter(|&&d| {
                away.contains(
                    &(spec.folder_start()
                        + Duration::weeks(week as i64)
                        + Duration::days(d as i64)),
                )
            })
            .count() as i32;
        if away_days == 0 {
            return true;
        }
        let volume = |p: &GeneratedPlan| {
            p.workouts
                .iter()
                .filter(|w| w.week_index == week && w.kind != WorkoutKind::Race)
                .map(|w| w.volume)
                .kotlin_sum()
        };
        volume(plan)
            <= volume(unheld) * (run_days.len() as i32 - away_days) as f64 / run_days.len() as f64
                + volume_math::VOLUME_EPSILON
    })
}

fn plan_of(spec: &PlanSpec, layout: &Layout) -> GeneratedPlan {
    let mut workouts: Vec<PlannedWorkout> = layout
        .workouts()
        .iter()
        .map(|w| layout.plan.planned(w))
        .collect();
    workouts.sort_by_key(|w| w.day);
    let levels = layout.plan.levels.clone();
    let down_weeks: BTreeSet<i32> = layout
        .training
        .iter()
        .filter(|w| w.down_week)
        .map(|w| w.index)
        .collect();
    let weeks: Vec<PlannedWeek> = (0..spec.weeks)
        .map(|index| {
            let full_week = spec.full_week_of(index);
            PlannedWeek {
                index,
                full_week,
                phase: full_week.map(|fw| phase(fw, spec, &levels)),
                down_week: down_weeks.contains(&index),
                volume: volume_in(&workouts, index),
            }
        })
        .collect();
    // A Post-race plan that starts in its last recovery week's partial lead-in has no full week 1.
    let longest_week1_run = layout
        .training
        .get(spec.week_index(1).max(0) as usize)
        .and_then(|w| layout.plan.guarded_longest_run(w));
    let mut intent = layout.plan.intent.clone();
    intent.plan_type = spec.goal.r#type();
    intent.taper_weeks = spec.taper().map(|t| t.weeks() as i32);
    intent.race_week = spec.taper().map(|t| t.race_week);
    intent.down_week_indexes = down_weeks.clone();
    intent.replaced_longest_runs = layout
        .plan
        .built_longest_runs
        .borrow()
        .iter()
        .filter(|(k, _)| down_weeks.contains(k))
        .map(|(k, v)| (*k, *v))
        .collect();
    intent.replaced_volumes = layout
        .plan
        .built_volumes
        .borrow()
        .iter()
        .filter(|(k, _)| down_weeks.contains(k))
        .map(|(k, v)| (*k, *v))
        .collect();
    intent.limited_weekdays = spec.limited_weekdays.clone();
    intent.run_caps = Some(layout.plan.run_caps());
    intent.levels = Some(WeekLevels::new(spec.current_volume, levels));
    intent.built_on = spec.built_on;
    intent.recovery_from = match &spec.goal {
        PlanGoal::PostRace { race } => Some(race.race_date),
        _ => None,
    };
    intent.recovery_distance_m = match &spec.goal {
        PlanGoal::PostRace { race } => Some(race.race_distance_m),
        _ => None,
    };
    intent.daniels_max_run = layout.plan.daniels_max_run();
    intent.guard_held_weeks = layout.plan.guard_held_weeks();
    let later_race_note = spec.race_date().and_then(|race| {
        LaterRaceNote::for_peak(
            race,
            spec.folder_start() + Duration::weeks(spec.peak_week_index() as i64),
            &intent.return_windows(Some(spec.start_date)),
        )
    });
    GeneratedPlan {
        spec: spec.clone(),
        bands: layout.plan.bands.clone(),
        workouts,
        weeks,
        longest_week1_run,
        intent,
        later_race_note,
    }
}

/// In a race plan, BASE before the first level rise, BUILD until the week before the peak, PEAK at week B, TAPER
/// after it; BASE throughout a plan without a race (SPEC AC 111, 118).
fn phase(full_week: i32, spec: &PlanSpec, levels: &[f64]) -> PlanPhaseName {
    if !spec.goal.r#type().has_race() {
        PlanPhaseName::Base
    } else if full_week > spec.build_weeks() {
        PlanPhaseName::Taper
    } else if full_week == spec.build_weeks() {
        PlanPhaseName::Peak
    } else if levels[(full_week - 1) as usize] > levels[0] {
        PlanPhaseName::Build
    } else {
        PlanPhaseName::Base
    }
}

/// The safe-ramp peak: `spec`'s week-B volume before away scaling, built with no effective ceiling, so only the
/// progression rule and the per-run guard bound it (SPEC AC 44, 54, 144).
pub fn safe_ramp_peak(spec: &PlanSpec) -> f64 {
    match spec.goal.r#type() {
        PlanType::Race | PlanType::Base => {
            if spec.build_weeks() == 0 {
                spec.current_volume
            } else {
                let kept = spec.with_taper_kept();
                let bounded = PlanSpec {
                    volume_ceiling: LARGEST_CEILING,
                    ..kept
                };
                layout(&bounded).training[spec.peak_week_index() as usize]
                    .unscaled()
                    .volume()
            }
        }
        PlanType::Maintenance | PlanType::PostRace => spec.current_volume,
    }
}

/// `spec`'s peak, week B's volume before away scaling, as built at its own ceiling; its current volume when it has
/// no build week. A load-following taper is sized from it ([`PlanSpec::taper`]).
pub fn peak_volume(spec: &PlanSpec) -> f64 {
    if spec.build_weeks() == 0 {
        spec.current_volume
    } else {
        layout(spec).training[spec.peak_week_index() as usize]
            .unscaled()
            .volume()
    }
}

/// The ceiling below which [`fits_at`] never holds for `spec`: every full week runs the long run and at least one
/// easy run, each at least the method minimum, so no smaller ceiling holds such a week.
pub fn ceiling_floor(spec: &PlanSpec) -> f64 {
    MIN_NON_QUALITY_RUNS as f64 * spec.method.easy_run_minimum()
}

/// The spike guard's limit on the first run of `spec`'s plan, built at no ceiling and without its time away, that
/// is over it: the athlete's recent runs hold that run under the method's shortest, so no ceiling fits the plan
/// ([`run_spike_guard`]). Null when every run keeps the guard, when the limit is no shorter than the method's
/// shortest run (some other limit keeps the plan from fitting), or when the plan fits at no ceiling without the
/// guard either.
pub fn spike_blocked_limit(spec: &PlanSpec) -> Option<f64> {
    let unbounded = PlanSpec {
        volume_ceiling: LARGEST_CEILING,
        availability: PlanAvailability::none(),
        ..spec.clone()
    };
    if !layout_with(&unbounded, false).fits() {
        return None;
    }
    let bounded = layout_with(&unbounded, run_spike_guard::generating());
    bounded
        .plan
        .first_spike(&bounded.workouts())
        .filter(|it| *it < spec.method.easy_run_minimum())
}

/// Whether `spec`'s plan fits within `ceiling`: every run keeps the method minimum, no run passes the long-run
/// share, sessions fit their caps and race week still tapers.
pub fn fits_at(spec: &PlanSpec, ceiling: f64) -> bool {
    let bounded = PlanSpec {
        volume_ceiling: ceiling,
        ..spec.clone()
    };
    layout(&bounded).fits()
}

fn layout(spec: &PlanSpec) -> Layout {
    layout_with(spec, run_spike_guard::generating())
}

fn layout_with(spec: &PlanSpec, spike_guard: bool) -> Layout {
    let bands = spec
        .method
        .bands(spec.anchor_vdot)
        .expect("the method bands derive from the anchor VDOT");
    let sched = schedule(spec);
    let builder: Box<dyn MethodPlanBuilder> = match spec.method.id() {
        MethodId::Daniels => Box::new(DanielsPlanBuilder),
        MethodId::Singles => Box::new(SinglesPlanBuilder),
    };
    let plan = PlanContext::new(spec.clone(), bands, sched, builder, spike_guard);
    let (training, race_week) = plan.layout();
    Layout {
        plan,
        training,
        race_week,
    }
}

pub fn schedule(spec: &PlanSpec) -> Schedule {
    let available: Vec<DayNum> = (MON..=SUN)
        .into_iter()
        .filter(|d| !spec.unavailable_days.contains(d))
        .collect();
    let long_run_day = spec.long_run_day;
    let long: BTreeSet<DayNum> = BTreeSet::from([long_run_day]);
    let other_available: Vec<DayNum> = available
        .iter()
        .filter(|&&d| d != long_run_day)
        .copied()
        .collect();
    let other_run_days = pick_spaced(&other_available, spec.runs_per_week - 1, &long);
    let quality_count = spec
        .goal
        .r#type()
        .sessions_per_week(
            spec.method
                .max_quality_sessions_per_week(spec.runs_per_week),
        )
        .min(spec.runs_per_week - MIN_NON_QUALITY_RUNS);
    // The race itself is exempt from unavailability; the runs before it are not. A plan without a race has no race
    // week.
    let race_week_easy_days = spec.race_date().map(|race| {
        let race_day = day_num(race);
        let before_race: Vec<DayNum> = available
            .iter()
            .filter(|&&d| d < race_day)
            .copied()
            .collect();
        pick_spaced(
            &before_race,
            (spec.runs_per_week - 1).min(before_race.len() as i32),
            &BTreeSet::from([race_day]),
        )
    });
    let mut run_days = other_run_days.clone();
    run_days.push(long_run_day);
    run_days.sort();
    Schedule {
        run_days,
        quality_days: pick_spaced(&other_run_days, quality_count, &long),
        race_week_easy_days: race_week_easy_days.unwrap_or_default(),
    }
}

/// `units` split over `count` runs as evenly as whole units allow, spare units to the earliest runs.
pub fn distribute(units: i32, count: i32) -> Vec<i32> {
    (0..count)
        .map(|i| units / count + if i < units % count { 1 } else { 0 })
        .collect()
}

/// Total volume of `steps` in `unit`, repeats expanded, walks counted only with `walks_counted`
/// ([`workout_model::LeafStep::volume`]).
pub fn volume_of(steps: &[StepNode], unit: VolumeUnit, walks_counted: bool) -> f64 {
    WorkoutDoc {
        steps: steps.to_vec(),
    }
    .leaves()
    .iter()
    .map(|l| l.volume(unit, walks_counted))
    .kotlin_sum()
}

/// The `count` `candidates` that, with `fixed`, spread most evenly round the week: the smallest gap is maximised,
/// then the next smallest, so a quality day lands away from the long run. Ties go to the earliest weekdays.
pub fn pick_spaced(candidates: &[DayNum], count: i32, fixed: &BTreeSet<DayNum>) -> Vec<DayNum> {
    let k = count.clamp(0, candidates.len() as i32) as usize;
    // Kotlin's `maxWith` keeps the first maximum; Rust's `max_by` keeps the last, so compare and keep the first.
    let mut best: Option<Vec<DayNum>> = None;
    let mut best_gaps: Option<Vec<i32>> = None;
    for combo in combinations(candidates, k) {
        let mut all = combo.clone();
        all.extend(fixed.iter().copied());
        let gaps = gaps(&all);
        let greater = match &best_gaps {
            None => true,
            Some(prev) => cmp_gaps(&gaps, prev) == Ordering::Greater,
        };
        if greater {
            best = Some(combo);
            best_gaps = Some(gaps);
        }
    }
    let mut result = best.unwrap_or_default();
    result.sort();
    result
}

/// Days between consecutive `days` round the week, smallest first.
fn gaps(days: &[DayNum]) -> Vec<i32> {
    // A lead-in with neither a long run nor a session may keep none of its easy days.
    if days.is_empty() {
        return Vec::new();
    }
    let mut sorted: Vec<i32> = days.iter().map(|&d| d as i32).collect();
    sorted.sort();
    let mut result: Vec<i32> = Vec::new();
    for pair in sorted.windows(2) {
        result.push(pair[1] - pair[0]);
    }
    let last = *sorted.last().unwrap();
    let first = sorted[0];
    result.push(crate::constants::DAYS_PER_WEEK as i32 - last + first);
    result.sort();
    result
}

/// Lexicographic order of two gap lists: the first differing gap decides, a prefix comparing equal.
fn cmp_gaps(a: &[i32], b: &[i32]) -> Ordering {
    for (x, y) in a.iter().zip(b.iter()) {
        let order = x.cmp(y);
        if order != Ordering::Equal {
            return order;
        }
    }
    Ordering::Equal
}

/// Every `k`-subset of `items`, in the order Kotlin's `combinations` generates them (so `pick_spaced`'s first-max
/// tie-break agrees).
fn combinations<T: Clone>(items: &[T], k: usize) -> Vec<Vec<T>> {
    if k == 0 {
        return vec![Vec::new()];
    }
    let mut result = Vec::new();
    for i in 0..items.len() {
        for mut combo in combinations(&items[i + 1..], k - 1) {
            let mut head = vec![items[i].clone()];
            head.append(&mut combo);
            result.push(head);
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::availability::DayAvailability;
    use crate::constants::{HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE};
    use crate::plan_spec::PlanSpec;
    use crate::progression_rule::ProgressionBasis;
    use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};

    /// Kotlin's `String.hashCode`: `31 * result + UTF-16 code unit`, wrapping i32.
    fn kotlin_hash(s: &str) -> i32 {
        let mut result: i32 = 0;
        for unit in s.encode_utf16() {
            result = result.wrapping_mul(31).wrapping_add(unit as i32);
        }
        result
    }

    /// A kind as Kotlin interpolates it: the enum's SCREAMING_CASE name.
    fn kind_name(kind: WorkoutKind) -> &'static str {
        match kind {
            WorkoutKind::Easy => "EASY",
            WorkoutKind::Long => "LONG",
            WorkoutKind::Quality => "QUALITY",
            WorkoutKind::Race => "RACE",
        }
    }

    fn date(y: i32, m: u32, d: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
    }

    #[test]
    fn pick_spaced_clamps_corrupt_counts_to_available_days() {
        assert_eq!(
            pick_spaced(&[MON, WED], 4, &BTreeSet::from([SUN])),
            vec![MON, WED]
        );
    }

    #[test]
    fn schedule_clamps_a_stored_run_count_above_available_candidates() {
        let spec = PlanSpec::new(
            "Corrupt stored request".to_string(),
            TrainingMethod::Daniels(DanielsMethod::default()),
            date(2026, 3, 2),
            PlanGoal::Base { weeks: 4 },
            4,
            5,
            (TUE..=SUN).collect(),
            SUN,
            4.0 * METERS_PER_MILE,
            40.0,
            4.0 * METERS_PER_MILE,
            ProgressionBasis {
                current_volume: Some(4.0 * METERS_PER_MILE),
                ..ProgressionBasis::default()
            },
        );

        let sched = schedule(&spec);
        assert_eq!(sched.run_days, vec![MON, SUN]);
        assert_eq!(sched.quality_days, vec![MON]);
    }

    #[test]
    fn every_marathon_taper_share_is_measured_from_the_peak() {
        let start = date(2027, 3, 8);
        let current = 6.0 * METERS_PER_MILE;
        let mut spec = PlanSpec::new(
            "Marathon taper".to_string(),
            TrainingMethod::Daniels(DanielsMethod::default()),
            start,
            PlanGoal::Race {
                date: date(2027, 5, 1),
                distance_m: MARATHON_M,
            },
            8,
            3,
            BTreeSet::new(),
            SUN,
            LARGEST_CEILING,
            33.8,
            current,
            ProgressionBasis {
                current_volume: Some(current),
                recent_longest_run: Some(0.3 * current),
                ..ProgressionBasis::default()
            },
        );
        spec.build_hold_weeks = progression_rule::SHORT_BUILD_HOLD_WEEKS;
        spec.distance_unit = DistanceUnit::KM;

        let plan = generate(&spec).expect("a fitting marathon plan");
        let peak = plan.weeks[spec.peak_week_index() as usize].volume;
        let second_taper = plan.weeks[(spec.peak_week_index() + 2) as usize].volume;
        assert!(
            second_taper > 0.75 * peak,
            "the 76% taper week was compounded from the previous taper: {second_taper} of {peak}"
        );
    }

    #[test]
    fn singles_5k_race_week_keeps_all_easy_days_when_sessions_do_not_fit() {
        let start = date(2027, 3, 8);
        let method = TrainingMethod::Singles(SinglesMethod::default());
        let mile = progression_rule::per_session_step(
            method.volume_unit(),
            method.bands(33.8).unwrap().e.fast_sec_per_mi.into(),
        );
        let current = 6.0 * mile;
        let spec = PlanSpec::new(
            "Singles 5K race week".to_string(),
            method,
            start,
            PlanGoal::Race {
                date: date(2027, 5, 1),
                distance_m: METERS_PER_MILE,
            },
            8,
            4,
            BTreeSet::new(),
            SUN,
            LARGEST_CEILING,
            33.8,
            current,
            ProgressionBasis {
                current_volume: Some(current),
                recent_longest_run: Some(0.3 * current),
                ..ProgressionBasis::default()
            },
        );

        let plan = generate(&spec).expect("a fitting Singles 5K plan");
        let race_week_runs = plan
            .workouts
            .iter()
            .filter(|w| w.week_index == 7 && w.kind != WorkoutKind::Race)
            .count();
        assert_eq!(race_week_runs, 3);
    }

    #[test]
    fn generated_workout_text_matches_desktop_for_both_methods_and_all_plan_types() {
        let start = date(2026, 3, 4);
        let goals = [
            PlanGoal::Race {
                date: date(2026, 5, 23),
                distance_m: 10_000.0,
            },
            PlanGoal::Base { weeks: 10 },
            PlanGoal::Maintenance,
            PlanGoal::PostRace {
                race: RecoveryRace {
                    race_date: date(2026, 3, 3),
                    race_distance_m: HALF_MARATHON_M,
                },
            },
        ];
        let mut fingerprints = Vec::new();
        for method in [
            TrainingMethod::Daniels(DanielsMethod::default()),
            TrainingMethod::Singles(SinglesMethod::default()),
        ] {
            let current = if method.volume_unit() == VolumeUnit::DistanceM {
                40.0 * METERS_PER_MILE
            } else {
                4.0 * 3600.0
            };
            for goal in &goals {
                let mut spec = PlanSpec::new(
                    "Synthetic plan".to_string(),
                    method.clone(),
                    start,
                    *goal,
                    goal.weeks(start),
                    5,
                    BTreeSet::new(),
                    SUN,
                    current * 1.5,
                    40.0,
                    current,
                    ProgressionBasis {
                        current_volume: Some(current),
                        ..ProgressionBasis::default()
                    },
                );
                spec.availability = PlanAvailability {
                    days: [
                        (
                            date(2026, 3, 17),
                            DayAvailability {
                                availability: Availability::Unavailable,
                                cap_sec: None,
                            },
                        ),
                        (
                            date(2026, 3, 19),
                            DayAvailability {
                                availability: Availability::Limited,
                                cap_sec: Some(1800),
                            },
                        ),
                    ]
                    .into_iter()
                    .collect(),
                    ..PlanAvailability::default()
                };
                spec.limited_weekdays = BTreeMap::from([(FRI, Some(2400))]);
                spec.distance_unit = DistanceUnit::KM;
                let plan = generate(&spec).expect("the synthetic plan generates");
                let text: Vec<String> = plan
                    .workouts
                    .iter()
                    .map(|w| {
                        format!(
                            "{}|{}|{}|{}|{}",
                            w.day,
                            w.date,
                            kind_name(w.kind),
                            w.name,
                            w.description
                        )
                    })
                    .collect();
                fingerprints.push(kotlin_hash(&text.join("\n")));
            }
        }
        // The 40 mi Daniels Race, Base and Maintenance plans are in Daniels' Upper band ([daniels_bands]); the Race and
        // Base plans' 4-run weeks round the band's 25% share up so their runs carry the whole week.
        assert_eq!(
            fingerprints,
            vec![
                1706135565,
                558404320,
                -995823312,
                -2077528236,
                -774816490,
                -673453718,
                476789468,
                1506124622
            ]
        );
    }
}
