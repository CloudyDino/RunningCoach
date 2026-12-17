//! Norwegian Singles time-based weeks, the template shape of `R/scripts/build_feb_singles_plan.py` (no Copeland
//! tables): weekly minutes rising along the progression rule to a peak before the race distance's taper, then
//! tapering; sub-threshold sessions rotating 3-, 6- and 10-minute reps with walk recoveries; easy runs and the long
//! run share the rest. Every step is timed except the race. Ported from `SinglesPlanBuilder.kt`.

use crate::constants::SECONDS_PER_MINUTE;
use crate::plan_generator::{MethodPlanBuilder, PlanContext, Week};
use crate::plan_type::PlanType;
use crate::taper_shape::Sharpener;
use crate::training_method::MethodBands;
use crate::workout_model::{
    LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, step_labels,
};

/// First line of every easy and long run: Copeland's easy days are capped by heart rate, not pace.
pub const EASY_NOTE: &str = "Easy: keep heart rate at or below 70% HRmax";

// Sub-T rep time across a week's sessions, as a share of the week (about a quarter in Copeland).
const SUB_T_SHARE: f64 = 0.25;

const WARM_UP_SEC: i32 = 600;

pub struct SinglesPlanBuilder;

/// A rotation's rep: its time, its walk, and the band its pace comes from.
struct RepOption {
    rep_sec: i32,
    walk_sec: i32,
    band: fn(&MethodBands) -> Option<PaceBand>,
}

// 3-, 6- and 10-minute reps with 60, 90 and 120 s walks, rotated session by session.
const ROTATION: [RepOption; 3] = [
    RepOption {
        rep_sec: 180,
        walk_sec: 60,
        band: |b| b.sub_t3,
    },
    RepOption {
        rep_sec: 360,
        walk_sec: 90,
        band: |b| b.sub_t6,
    },
    RepOption {
        rep_sec: 600,
        walk_sec: 120,
        band: |b| b.sub_t10,
    },
];

impl MethodPlanBuilder for SinglesPlanBuilder {
    fn easy_note(&self) -> Option<&'static str> {
        Some(EASY_NOTE)
    }

    /// The week's `count` sessions in rotation, sharing [`SUB_T_SHARE`] of `target` as rep time; null when a rep does
    /// not fit. A Base plan holds them only in its quality weeks (SPEC AC 116; [`PlanType::sessions_per_week`] makes
    /// that one); a Maintenance plan as many as a race plan's build week (AC 121); a Post-race plan none (AC 126).
    fn sessions(
        &self,
        plan: &PlanContext,
        full_week: i32,
        count: i32,
        target: f64,
    ) -> Option<Vec<Vec<StepNode>>> {
        let session_week = match plan.spec.goal.r#type() {
            PlanType::Race | PlanType::Maintenance => true,
            PlanType::Base => plan.base_quality_week(full_week),
            PlanType::PostRace => false,
        };
        if !session_week {
            return Some(Vec::new());
        }
        let rep_budget_sec = plan
            .spec
            .method
            .threshold_max_sec_per_session()
            .min((SUB_T_SHARE * target / count as f64) as i32);
        let rotation_start = (full_week - 1) * plan.schedule.quality_days.len() as i32;
        let mut sessions = Vec::new();
        for j in 0..count {
            let index = ((rotation_start + j) as usize) % ROTATION.len();
            match sub_t(&ROTATION[index], rep_budget_sec, &plan.bands) {
                Some(steps) => sessions.push(steps),
                None => return None,
            }
        }
        Some(sessions)
    }

    /// A Copeland race week ([`crate::taper_shape::RaceWeekShape::easy_cuts`]: Tables 3.3 and 3.5, the 5K's normal
    /// week of ch. 4) is the normal week with the race in the long run's place, so it is not held to the peak with
    /// its race; a marathon's race week is (AC 54).
    fn race_week_bound(
        &self,
        plan: &PlanContext,
        peak_volume: f64,
        _last_week_volume: f64,
        race_volume: f64,
    ) -> f64 {
        if plan.taper().race_week.easy_cuts.is_some() {
            peak_volume
        } else {
            peak_volume - race_volume
        }
    }

    /// A Copeland race week's budget is the normal training week, the `peak`, less its cuts to the last easy runs
    /// before the race, each a share of the normal easy run ([`PlanContext::normal_easy_units`]); its race, in the
    /// long run's place, is not counted. A marathon's race week takes its share of the peak less the race, as
    /// Daniels' does.
    fn race_week_budget(&self, plan: &PlanContext, peak: &Week, race_volume: f64) -> f64 {
        let taper = plan.taper();
        let Some(cuts) = taper.race_week.easy_cuts.clone() else {
            // The interface default (Daniels, after Pfitzinger): its share of the peak counts its race (AC 55).
            return taper.race_week_share * peak.volume() - race_volume;
        };
        peak.volume() - cuts.iter().sum::<f64>() * plan.normal_easy_units(peak) as f64 * plan.unit
    }

    /// Copeland's sharpener (Tables 3.3, 3.5): warm-up, the sharpener's reps at the sub-T band of its rep distance's
    /// race pace, the last of them at `goal_band`, the goal race's pace, each with its walk, then cool-down. Every
    /// rep is labelled sub-T, the method's quality work, so the week counts it among its sessions.
    fn sharpener(
        &self,
        plan: &PlanContext,
        sharpener: &Sharpener,
        goal_band: &PaceBand,
    ) -> Option<Vec<StepNode>> {
        let bands = &plan.bands;
        let sub_t = [bands.sub_t3, bands.sub_t6, bands.sub_t10];
        let index = plan
            .spec
            .method
            .band_race_distances_m()
            .iter()
            .position(|&d| d == sharpener.rep_pace_distance_m)
            .expect("the sharpener's rep distance is one of the method's band race distances");
        let rep_band = sub_t[index].expect("No sub-T band");
        let walk = || {
            LeafStep::new(
                Some(step_labels::WALK),
                Some(sharpener.walk_sec),
                None,
                None,
                Some(bands.rest),
                StepIntensity::Rest,
            )
        };
        let rep = |band: PaceBand| {
            LeafStep::new(
                Some(step_labels::SUB_T),
                Some(sharpener.rep_sec),
                None,
                None,
                Some(band),
                StepIntensity::Interval,
            )
        };
        Some(vec![
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::WARM_UP),
                Some(WARM_UP_SEC),
                None,
                None,
                Some(bands.e),
                StepIntensity::Warmup,
            )),
            StepNode::Repeat(RepeatBlock {
                reps: sharpener.reps - sharpener.goal_pace_reps,
                steps: vec![rep(rep_band), walk()],
            }),
            StepNode::Repeat(RepeatBlock {
                reps: sharpener.goal_pace_reps,
                steps: vec![rep(*goal_band), walk()],
            }),
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::COOL_DOWN),
                Some(WARM_UP_SEC),
                None,
                None,
                Some(bands.e),
                StepIntensity::Cooldown,
            )),
        ])
    }

    fn easy(&self, units: i32, plan: &PlanContext) -> LeafStep {
        LeafStep::new(
            Some(step_labels::EASY),
            Some(units * SECONDS_PER_MINUTE),
            None,
            None,
            Some(plan.bands.e),
            StepIntensity::Active,
        )
    }
}

/// Warm-up, as many reps as `rep_budget_sec` holds (so within
/// [`crate::training_method::TrainingMethod::threshold_max_sec_per_session`] of sub-T, AC 65), cool-down; null when
/// not one rep fits.
fn sub_t(option: &RepOption, rep_budget_sec: i32, bands: &MethodBands) -> Option<Vec<StepNode>> {
    let reps = rep_budget_sec / option.rep_sec;
    if reps == 0 {
        return None;
    }
    let band = (option.band)(bands)
        .expect("Singles bands lack the rep's band");
    let rep = LeafStep::new(
        Some(step_labels::SUB_T),
        Some(option.rep_sec),
        None,
        None,
        Some(band),
        StepIntensity::Interval,
    );
    let walk = LeafStep::new(
        Some(step_labels::WALK),
        Some(option.walk_sec),
        None,
        None,
        Some(bands.rest),
        StepIntensity::Rest,
    );
    Some(vec![
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::WARM_UP),
            Some(WARM_UP_SEC),
            None,
            None,
            Some(bands.e),
            StepIntensity::Warmup,
        )),
        StepNode::Repeat(RepeatBlock {
            reps,
            steps: vec![rep, walk],
        }),
        StepNode::Leaf(LeafStep::new(
            Some(step_labels::COOL_DOWN),
            Some(WARM_UP_SEC),
            None,
            None,
            Some(bands.e),
            StepIntensity::Cooldown,
        )),
    ])
}