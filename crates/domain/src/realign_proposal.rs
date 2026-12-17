//! What a realignment writes and proposes — RealignProposal.kt.

use chrono::NaiveDate;

use crate::analysed_plan::AnalysedPlan;
use crate::date_stretch::DateStretch;
use crate::goal_before_layoff::GoalUpdate;
use crate::plan_generator::GeneratedPlan;
use crate::plan_intent::PlanIntent;
use crate::progression_rule::ProgressionBasis;
use crate::realign_input::RealignOption;
use crate::suggestion_diff::PlanDiffLine;

/// What a realignment writes: the plan rebuilt from its first day, or the applied plan's workouts
/// shifted later. Kotlin holds either as an object; the size difference between variants is accepted
/// rather than boxing, which would complicate every match on it.
#[derive(Debug, Clone, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum RealignedPlan {
    Rebuilt { plan: GeneratedPlan },
    Shifted { plan: AnalysedPlan },
}

/// A realigned plan (SPEC AC 133–148), `realigned`: rebuilt from its first day (`plan`), today, or
/// tomorrow once today's run is done, or the applied plan's workouts moved later (`shifted`), with
/// its `intent`; None while there is none to propose. `diff` compares it with the applied plan week by
/// week, and `failing_checks` names each check it fails. A Race plan races on `race_date`; a Base or
/// Maintenance plan offers `options`, `option` the one taken. `notes` are what the card says besides,
/// `goal` the moved goal its record stores, and `layoff` rule 0's layoff it returns from. `basis` is
/// the basis it was built from and judged by, which its record stores, and `limited_spans` the limited
/// days shifted workouts were moved around, each with its cap. Without `encodable`, a workout it
/// changes has no text Accept can write, so it is advisory only. `too_hard` marks one proposed for the
/// too-hard card, with `too_hard_reason`.
#[derive(Debug, Clone, PartialEq)]
pub struct RealignProposal {
    pub realigned: Option<RealignedPlan>,
    pub intent: PlanIntent,
    pub diff: Vec<PlanDiffLine>,
    pub failing_checks: Vec<String>,
    pub options: Vec<RealignOption>,
    pub option: Option<RealignOption>,
    pub race_date: Option<NaiveDate>,
    pub notes: Vec<String>,
    pub goal: Option<GoalUpdate>,
    pub layoff: Option<DateStretch>,
    /// Kotlin's default reads the rebuilt plan's spec basis, else an empty basis; `new` computes it.
    pub basis: ProgressionBasis,
    pub limited_spans: Vec<(DateStretch, Option<i32>)>,
    pub encodable: bool,
    pub too_hard: bool,
    pub too_hard_reason: Option<String>,
}

impl RealignProposal {
    /// A new proposal; `basis` defaults to the rebuilt plan's spec basis (else empty), `limited_spans`
    /// to empty, `encodable` to true, `too_hard` to false and `too_hard_reason` to None. Set the rest
    /// with struct update, as the Kotlin named arguments do.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        realigned: Option<RealignedPlan>,
        intent: PlanIntent,
        diff: Vec<PlanDiffLine>,
        failing_checks: Vec<String>,
        options: Vec<RealignOption>,
        option: Option<RealignOption>,
        race_date: Option<NaiveDate>,
        notes: Vec<String>,
        goal: Option<GoalUpdate>,
        layoff: Option<DateStretch>,
    ) -> RealignProposal {
        let basis = match &realigned {
            Some(RealignedPlan::Rebuilt { plan }) => plan.spec.basis.clone(),
            _ => ProgressionBasis::default(),
        };
        RealignProposal {
            realigned,
            intent,
            diff,
            failing_checks,
            options,
            option,
            race_date,
            notes,
            goal,
            layoff,
            basis,
            limited_spans: Vec::new(),
            encodable: true,
            too_hard: false,
            too_hard_reason: None,
        }
    }

    /// The rebuilt plan, or None when there is none or it is shifted.
    pub fn plan(&self) -> Option<&GeneratedPlan> {
        match &self.realigned {
            Some(RealignedPlan::Rebuilt { plan }) => Some(plan),
            _ => None,
        }
    }

    /// The shifted plan, or None when there is none or it is rebuilt.
    pub fn shifted(&self) -> Option<&AnalysedPlan> {
        match &self.realigned {
            Some(RealignedPlan::Shifted { plan }) => Some(plan),
            _ => None,
        }
    }

    /// Whether Accept may write it: a plan that passes every check, every workout of it written
    /// (SPEC AC 140, 145).
    pub fn acceptable(&self) -> bool {
        self.realigned.is_some() && self.failing_checks.is_empty() && self.encodable
    }
}
