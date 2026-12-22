//! Daniels distance-based weeks, the structure of `R/scripts/build_feb_direct_plan.py` without its athlete numbers:
//! base, R, I and T phases in that order; volume rising along the progression rule to a peak before the race
//! distance's taper, then descending; one quality session a week sized to the per-session caps; strides on one easy
//! run as the second stimulus. A Base plan adds hill sprints and keeps its T sessions to its later weeks; a
//! Maintenance plan alternates T and R weeks (Daniels' Running Formula ch. 13). Ported from `DanielsPlanBuilder.kt`.

use crate::num::KotlinSum;
use std::collections::BTreeSet;

use crate::constants::METERS_PER_MILE;
use crate::daniels_bands;
use crate::plan_generator::{self, DayNum, MethodPlanBuilder, PlanContext};
use crate::plan_type::PlanType;
use crate::progression_rule;
use crate::training_method::MethodBands;
use crate::volume_math;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
    VolumeUnit, Zone,
};

/// Training phase of a Daniels week, in plan order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Phase {
    Base,
    R,
    I,
    T,
}

// Threshold work is race-specific, so when weeks are short I is cut before T (AGENTS.md §6 rule 4); three T weeks
// also keep I out of the last 3 weeks before race week.
const MIN_T_WEEKS: i32 = 3;

const MAX_REPS: i32 = 8;
const STRIDE_REPS: i32 = 6;
const STRIDE_SEC: i32 = 20;
const WALK_BACK_SEC: i32 = 60;
const HILL_SPRINT_SEC: i32 = 10;
const HILL_WALK_BACK_SEC: i32 = 90;

// A Base plan's strides start in full week 2 (SPEC AC 114).
const FIRST_BASE_STRIDES_WEEK: i32 = 2;

// A Base plan's hill sprints (SPEC AC 115): from full week 3, on a week of at least two easy runs besides the long
// run, 2 reps the first hill week and one more each later one, at most 6.
const FIRST_HILL_WEEK: i32 = 3;
const MIN_HILL_EASY_RUNS: i32 = 2;
const FIRST_HILL_REPS: i32 = 2;
const MAX_HILL_REPS: i32 = 6;

pub struct DanielsPlanBuilder;

/// A rep option: its distance and the unit its plan writes it in.
#[derive(Debug, Clone, Copy)]
struct Rep {
    distance_m: f64,
    unit: DistanceUnit,
}

/// A phase's quality session: rep options longest first, the jog between reps, and the zone's band.
struct Session {
    zone: Zone,
    label: &'static str,
    reps: Vec<Rep>,
    jog_sec: i32,
    band: fn(&MethodBands) -> Option<PaceBand>,
}

fn km(distance_m: f64) -> Rep {
    Rep {
        distance_m,
        unit: DistanceUnit::KM,
    }
}

// The warm-up, the cool-down and the longer threshold rep are a mile, or 1.6 km in a plan written in kilometres
// (QA-6).
fn mile_for(unit: DistanceUnit) -> Rep {
    match unit {
        DistanceUnit::MI => Rep {
            distance_m: METERS_PER_MILE,
            unit: DistanceUnit::MI,
        },
        DistanceUnit::KM => km(1600.0),
    }
}

// Rep options longest first: reps get longer, not more numerous, when the cap is tight (AGENTS.md §6 rule 3).
// The map has no Base entry: a Base-phase week plans no session (Kotlin's `SESSIONS[Phase.BASE]` is null).
fn sessions_for(phase: Phase) -> Option<Session> {
    match phase {
        Phase::Base => None,
        Phase::R => Some(Session {
            zone: Zone::R,
            label: step_labels::R,
            reps: vec![km(400.0), km(200.0)],
            jog_sec: 120,
            band: |b| b.r,
        }),
        Phase::I => Some(Session {
            zone: Zone::I,
            label: step_labels::I,
            reps: vec![km(1000.0), km(800.0)],
            jog_sec: 180,
            band: |b| b.i,
        }),
        Phase::T => Some(Session {
            zone: Zone::T,
            label: step_labels::T,
            reps: vec![mile_for(DistanceUnit::MI), km(1000.0)],
            jog_sec: 60,
            band: |b| b.t,
        }),
    }
}

impl MethodPlanBuilder for DanielsPlanBuilder {
    fn easy_note(&self) -> Option<&'static str> {
        None
    }

    fn easy(&self, units: i32, plan: &PlanContext) -> LeafStep {
        // `units` tenths of the plan's unit, in that unit (QA-6).
        LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(units as f64 * plan.unit),
            Some(plan.spec.distance_unit),
            Some(plan.bands.e),
            StepIntensity::Active,
        )
    }

    fn sessions(
        &self,
        plan: &PlanContext,
        full_week: i32,
        count: i32,
        target: f64,
    ) -> Option<Vec<Vec<StepNode>>> {
        let session = match plan.spec.goal.r#type() {
            // Race week keeps a T session (Daniels' Running Formula ch. 13's race weeks), the last phase's.
            PlanType::Race => sessions_for(
                phases(plan.spec.full_weeks() - 1)
                    .get((full_week - 1) as usize)
                    .copied()
                    .unwrap_or(Phase::T),
            ),
            PlanType::Base => plan
                .base_quality_week(full_week)
                .then(|| sessions_for(Phase::T).expect("the T session always exists")),
            // T in weeks 1 and 3 of each 4-week block, R in weeks 2 and 4 (SPEC AC 120).
            PlanType::Maintenance => sessions_for(if full_week % 2 == 1 {
                Phase::T
            } else {
                Phase::R
            }),
            // A recovery plan holds no session (SPEC AC 126).
            PlanType::PostRace => None,
        };
        let Some(session) = session else {
            return Some(Vec::new());
        };
        let steps = quality(&session, plan, target)?;
        Some((0..count).map(|_| steps.clone()).collect())
    }

    /// A Starter week's T session short of Daniels' minimum of T work ([`daniels_bands::MIN_T_WORK_M`]) run easy
    /// instead, at the session's own volume: the week keeps its shape, long run and volume, with no T work in it.
    fn as_easy(
        &self,
        plan: &PlanContext,
        full_week: i32,
        steps: &[StepNode],
    ) -> Option<Vec<StepNode>> {
        let t = steps.iter().any(|node| match node {
            StepNode::Repeat(block) => block
                .steps
                .iter()
                .any(|s| s.label.as_deref() == Some(step_labels::T)),
            _ => false,
        });
        if !t
            || !plan.starter_week(full_week)
            || work_of(steps) >= daniels_bands::MIN_T_WORK_M - volume_math::VOLUME_EPSILON
        {
            return None;
        }
        let volume = plan_generator::volume_of(steps, VolumeUnit::DistanceM, false);
        Some(vec![StepNode::Leaf(LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(volume),
            Some(plan.spec.distance_unit),
            Some(plan.bands.e),
            StepIntensity::Active,
        ))])
    }

    /// Strides on the easy run spaced furthest from the long run and the quality day; a Base plan's from full week 2.
    fn extra(&self, plan: &PlanContext, full_week: Option<i32>) -> Option<(DayNum, StepNode)> {
        let first_week = match plan.spec.goal.r#type() {
            PlanType::Base => Some(FIRST_BASE_STRIDES_WEEK),
            PlanType::Race | PlanType::Maintenance | PlanType::PostRace => None,
        };
        if let Some(fw) = first_week {
            if full_week.unwrap_or(0) < fw {
                return None;
            }
        }
        let schedule = &plan.schedule;
        let mut fixed: BTreeSet<DayNum> = BTreeSet::new();
        fixed.insert(plan.spec.long_run_day);
        for &day in &schedule.quality_days {
            fixed.insert(day);
        }
        let candidates: Vec<DayNum> = schedule
            .run_days
            .iter()
            .filter(|d| !fixed.contains(d))
            .copied()
            .collect();
        let day = plan_generator::pick_spaced(&candidates, 1, &fixed)
            .first()
            .copied()
            .expect("a run day outside the fixed days remains for the strides");
        Some((
            day,
            self.strides(&plan.bands)
                .expect("Daniels strides are always built"),
        ))
    }

    /// Strictly below the last training week, race week judged by its training, the race left out
    /// ([`shape_volume`]).
    fn race_week_bound(
        &self,
        plan: &PlanContext,
        _peak_volume: f64,
        last_week_volume: f64,
        _race_volume: f64,
    ) -> f64 {
        last_week_volume - plan.unit
    }

    /// SPEC AC 53: the peak week, the one before the taper weeks, is at least every other week, and each later week
    /// strictly less. An exempt week is neither compared nor compared against (AC 182).
    fn shape_holds(&self, week_volumes: &[f64], peak: i32, exempt: &BTreeSet<i32>) -> bool {
        peak_shape_breaks(week_volumes, peak, exempt, 0.0).holds()
    }

    /// 10 s hill sprints at the R band, each with a 90 s walk back down (SPEC AC 115), from full week
    /// [`FIRST_HILL_WEEK`] on a week of at least [`MIN_HILL_EASY_RUNS`] easy runs besides the long run:
    /// [`FIRST_HILL_REPS`] reps the first hill week and one more each later one, at most [`MAX_HILL_REPS`].
    fn hill_sprints(
        &self,
        full_week: i32,
        hill_week: i32,
        easy_runs: i32,
        bands: &MethodBands,
    ) -> Option<StepNode> {
        if full_week < FIRST_HILL_WEEK || easy_runs < MIN_HILL_EASY_RUNS {
            return None;
        }
        Some(StepNode::Repeat(RepeatBlock {
            reps: (FIRST_HILL_REPS + hill_week).min(MAX_HILL_REPS),
            steps: vec![
                LeafStep::new(
                    Some(step_labels::HILL_SPRINTS),
                    Some(HILL_SPRINT_SEC),
                    None,
                    None,
                    Some(bands.r.expect("Daniels bands carry the R band")),
                    StepIntensity::Active,
                ),
                LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(HILL_WALK_BACK_SEC),
                    None,
                    None,
                    Some(bands.rest),
                    StepIntensity::Rest,
                ),
            ],
        }))
    }

    fn strides(&self, bands: &MethodBands) -> Option<StepNode> {
        Some(StepNode::Repeat(RepeatBlock {
            reps: STRIDE_REPS,
            steps: vec![
                LeafStep::new(
                    Some(step_labels::STRIDES),
                    Some(STRIDE_SEC),
                    None,
                    None,
                    Some(bands.r.expect("Daniels bands carry the R band")),
                    StepIntensity::Active,
                ),
                LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(WALK_BACK_SEC),
                    None,
                    None,
                    Some(bands.rest),
                    StepIntensity::Rest,
                ),
            ],
        }))
    }
}

/// Base, R, I and T weeks: T takes what quarters leave (at least [`MIN_T_WEEKS`]), then I, R and base shrink to fit.
fn phases(training_weeks: i32) -> Vec<Phase> {
    let quarter = training_weeks / 4;
    let t = MIN_T_WEEKS.max(training_weeks - 3 * quarter);
    let i = quarter.min(training_weeks - t);
    let r = quarter.min(training_weeks - t - i);
    let base = training_weeks - t - i - r;
    let mut out = Vec::new();
    for _ in 0..base {
        out.push(Phase::Base);
    }
    for _ in 0..r {
        out.push(Phase::R);
    }
    for _ in 0..i {
        out.push(Phase::I);
    }
    for _ in 0..t {
        out.push(Phase::T);
    }
    out
}

/// The distance a session's reps cover, warm-up, jogs and cool-down left out.
fn work_of(steps: &[StepNode]) -> f64 {
    steps
        .iter()
        .filter_map(|node| match node {
            StepNode::Repeat(block) => Some(block),
            _ => None,
        })
        .map(|block| {
            block.reps as f64
                * block
                    .steps
                    .iter()
                    .filter(|s| s.intensity == StepIntensity::Interval)
                    .map(|s| s.distance_m.unwrap_or(0.0))
                    .kotlin_sum()
        })
        .kotlin_sum()
}

/// Warm-up, reps and cool-down. The rep option covering the most distance wins, with reps limited so the session's
/// zone distance stays within its cap of the week (AC 62-64) and threshold time within the ceiling (AC 65); null
/// when no rep fits.
fn quality(session: &Session, plan: &PlanContext, target: f64) -> Option<Vec<StepNode>> {
    let method = &plan.spec.method;
    let bands = &plan.bands;
    let band = (session.band)(bands).expect("Daniels bands lack the session's zone");
    let mile = mile_for(plan.spec.distance_unit);
    // Against the least the week can come to, so the cap holds on the built week.
    let zone_budget = method
        .session_zone_caps()
        .get(&session.zone)
        .copied()
        .expect("the method caps the session's zone")
        * (target - plan.rounding_loss);
    let threshold_sec = method.threshold_max_sec_per_session() as f64;
    // Kotlin's `maxByOrNull` keeps the first maximum; Rust's `max_by` keeps the last, so the scan compares with a
    // strict `>`.
    let mut best: Option<(Rep, i32)> = None;
    for rep in &session.reps {
        // A mile rep is run as 1.6 km in a plan written in kilometres.
        let rep = if rep.unit == DistanceUnit::MI {
            mile
        } else {
            *rep
        };
        let by_cap = MAX_REPS.min(volume_math::floor_units(zone_budget, rep.distance_m));
        // The band's slow end gives the longest a rep can take.
        let rep_sec = rep.distance_m / METERS_PER_MILE * band.slow_sec_per_mi;
        let count = if session.zone == method.threshold_zone() {
            by_cap.min(volume_math::floor_units(threshold_sec, rep_sec))
        } else {
            by_cap
        };
        if count <= 0 {
            continue;
        }
        let better = match best {
            None => true,
            Some((b_rep, b_count)) => {
                rep.distance_m * count as f64 > b_rep.distance_m * b_count as f64
            }
        };
        if better {
            best = Some((rep, count));
        }
    }
    let (rep, count) = best?;
    let work = LeafStep::new(
        Some(session.label),
        None,
        Some(rep.distance_m),
        Some(rep.unit),
        Some(band),
        StepIntensity::Interval,
    );
    let jog = LeafStep::new(
        Some(step_labels::JOG),
        Some(session.jog_sec),
        None,
        None,
        Some(bands.rest),
        StepIntensity::Rest,
    );
    Some(vec![
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::WARM_UP),
            None,
            Some(mile.distance_m),
            Some(mile.unit),
            Some(bands.e),
            StepIntensity::Warmup,
        )),
        StepNode::Repeat(RepeatBlock {
            reps: count,
            steps: vec![work, jog],
        }),
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::COOL_DOWN),
            None,
            Some(mile.distance_m),
            Some(mile.unit),
            Some(bands.e),
            StepIntensity::Cooldown,
        )),
    ])
}

/// Where weekly volumes break Daniels' peak-then-fall shape: the weeks [`PeakShapeBreaks::above`] the peak and those
/// after it that do not fall ([`PeakShapeBreaks::flat`]).
#[derive(Debug, Clone, PartialEq)]
pub struct PeakShapeBreaks {
    pub above: Vec<i32>,
    pub flat: Vec<i32>,
}

impl PeakShapeBreaks {
    pub fn holds(&self) -> bool {
        self.above.is_empty() && self.flat.is_empty()
    }
}

/// A week's volume of `volume` as the peak-then-fall shape judges it, the generator's check and rule 5 alike: less
/// the `races` it leaves out, each a race's volume and whether it is the plan's goal race. The goal race is always
/// left out, so race week is judged by its training, as Faster Road Racing Table 6.1 and Advanced Marathoning ch. 6
/// cut training volume; another race only when it is longer than the athlete's `currentVolume` week
/// ([`progression_rule::race_left_out_of_volume`]).
pub fn shape_volume(volume: f64, races: &[(f64, bool)], current_volume: Option<f64>) -> f64 {
    volume
        - races
            .iter()
            .filter(|(race, goal)| {
                *goal || progression_rule::race_left_out_of_volume(*race, current_volume)
            })
            .map(|(race, _)| *race)
            .kotlin_sum()
}

/// Daniels' peak-then-fall shape (Daniels' Running Formula ch. 13; SPEC AC 53, 57, 181, 182) over `volumes`: the
/// weeks above the `peak` week by more than `epsilon`, and the weeks after it not below the week before by more than
/// `epsilon`; a week merely equal to the peak is fine. An `exempt` week is neither compared nor compared against, so
/// with an exempt peak no week is above it. Shared by the generator's own check and rule 5.
pub fn peak_shape_breaks(
    volumes: &[f64],
    peak: i32,
    exempt: &BTreeSet<i32>,
    epsilon: f64,
) -> PeakShapeBreaks {
    let above = if exempt.contains(&peak) {
        Vec::new()
    } else {
        volumes
            .iter()
            .enumerate()
            .filter(|(i, _)| !exempt.contains(&(*i as i32)))
            .filter(|(_, v)| **v > volumes[peak as usize] + epsilon)
            .map(|(i, _)| i as i32)
            .collect()
    };
    let flat = ((peak + 1)..volumes.len() as i32)
        .filter(|i| !exempt.contains(i))
        .filter(|i| !exempt.contains(&(i - 1)))
        .filter(|i| volumes[*i as usize] >= volumes[(*i - 1) as usize] - epsilon)
        .collect();
    PeakShapeBreaks { above, flat }
}
