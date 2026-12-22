//! One rule's proposal before the engine turns it into a suggestion — rules/RuleDraft.kt.

use crate::num::KotlinSum;
use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::analysed_plan::AnalysedPlan;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::METERS_PER_MILE;
use crate::decimal_format::{ceiling_one_decimal, round_integral_decimal, DecimalRounding};
use crate::hard_days::WorkoutKind;
use crate::num::kotlin_round;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule;
use crate::rule::ProposedChange;
use crate::suggestion_action::SuggestionAction;
use crate::suggestion_diff::PlanDiffLine;
use crate::threshold_basis::ThresholdBasis;
use crate::volume_math;
use crate::week_spread::WeekCut;
use crate::workout_classifier;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, StepAmount, StepIntensity, StepNode, VolumeUnit,
    WorkoutDoc, Zone,
};
use crate::workout_text_editor;

/// One rule's proposal before the engine turns it into a suggestion. `target` and `after_steps`
/// describe a workout edit; an advisory has neither and states `current_value`/`proposed_value`.
/// Drafts of one rule sharing a `group_key` come from one action; `compared_values` are the inputs the
/// rule compared, part of the fingerprint. An untargeted draft states its `action`, if any (a targeted
/// one is a [`SuggestionAction::WorkoutEdit`]); `threshold` is the threshold card's basis. `change`
/// names the edit made when it is not the rule's usual one ([`crate::rule::Rule::change`]). `plan_diff` and `notes`
/// are a plan revision's rows and lines, and `encodable` is false when a workout the revision changes
/// cannot be written, which leaves it advisory. `date` is the day an untargeted draft is about, which
/// places it in its week (`RulesEngine.planFindings`); null for one about the whole plan. `subject` is
/// the workout an advisory that cannot edit it is about, which an accepted move deviation for that
/// workout answers for as it does for a `target` (move SPEC AC 120, 122); it is never written.
/// `problem` names the limit it breaks where its rule's [`Rule::violation`] cannot say which: rule 1's.
/// `title` is the card's own title, as rule 1's week card names its week; `edits` are the workouts such
/// a card changes, with no `target`. `finding` is what a plan check quotes of it when its reason also
/// describes its changes: the problem alone. `uncovered` are the workouts among `edits` whose own cards
/// still show, as the card does not fix their problem.
#[derive(Debug, Clone, PartialEq)]
pub struct RuleDraft {
    pub rule_id: String,
    pub reason: String,
    pub citation: String,
    pub target: Option<ClassifiedWorkout>,
    pub after_steps: Option<Vec<StepNode>>,
    pub current_value: Option<String>,
    pub proposed_value: Option<String>,
    pub group_key: Option<String>,
    pub compared_values: Vec<String>,
    pub action: Option<SuggestionAction>,
    pub threshold: Option<ThresholdBasis>,
    pub change: Option<ProposedChange>,
    pub plan_diff: Vec<PlanDiffLine>,
    pub notes: Vec<String>,
    pub encodable: bool,
    pub date: Option<NaiveDate>,
    pub subject: Option<ClassifiedWorkout>,
    pub problem: Option<String>,
    pub title: Option<String>,
    pub edits: Vec<WeekCut>,
    pub finding: Option<String>,
    pub uncovered: BTreeSet<i64>,
}

impl RuleDraft {
    /// A new draft; the nine required fields are positional, the rest default. Set them with struct
    /// update, as the Kotlin named arguments do.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        rule_id: &str,
        reason: &str,
        citation: &str,
        target: Option<ClassifiedWorkout>,
        after_steps: Option<Vec<StepNode>>,
        current_value: Option<&str>,
        proposed_value: Option<&str>,
        group_key: Option<&str>,
        compared_values: Vec<String>,
    ) -> RuleDraft {
        RuleDraft {
            rule_id: rule_id.to_string(),
            reason: reason.to_string(),
            citation: citation.to_string(),
            target,
            after_steps,
            current_value: current_value.map(str::to_string),
            proposed_value: proposed_value.map(str::to_string),
            group_key: group_key.map(str::to_string),
            compared_values,
            action: None,
            threshold: None,
            change: None,
            plan_diff: Vec::new(),
            notes: Vec::new(),
            encodable: true,
            date: None,
            subject: None,
            problem: None,
            title: None,
            edits: Vec::new(),
            finding: None,
            uncovered: BTreeSet::new(),
        }
    }

    /// The workout the draft is about: its `target`, else its `subject`.
    pub fn about(&self) -> Option<&ClassifiedWorkout> {
        self.target.as_ref().or(self.subject.as_ref())
    }
}

// Below this share of their size left, easy steps are cut away entirely: a ratio, not a volume.
const NEGLIGIBLE_SHARE_LEFT: f64 = 1e-9;

const PERCENT: f64 = 100.0;

const HUNDREDTHS: f64 = 100.0;

/// `share` as a whole percent, rounded half-up, as a reason names a return share ("50%").
pub fn whole_percent(share: f64) -> i32 {
    kotlin_round(share * PERCENT) as i32
}

/// `share` as a whole percent, except when rounding would make a violation equal `limit`; then show
/// one decimal rounded up so the breach remains visible (e.g. 35.4% over a 35% limit).
pub fn percentage_above_limit(share: f64, limit: f64) -> String {
    let percent = share * PERCENT;
    let limit_percent = limit * PERCENT;
    if kotlin_round(percent) as i32 != kotlin_round(limit_percent) as i32 {
        return (kotlin_round(percent) as i32).to_string();
    }

    // Kotlin's `ceilingOneDecimal` is an `expect` that cannot fail on a finite percentage; the Rust
    // port fails the same way (a panic) on a non-finite one.
    ceiling_one_decimal(percent).expect("a finite percentage")
}

/// One easy step of `volume` in `plan`'s method unit (metres for distance, written in the plan's unit,
/// seconds for time) at `pace`, by default the plan's easy pace.
pub fn easy_leaf(plan: &AnalysedPlan, volume: f64) -> LeafStep {
    easy_leaf_at_pace(plan, volume, plan.paces.get(&Zone::E).copied())
}

/// [`easy_leaf`] at an explicit pace.
pub fn easy_leaf_at_pace(plan: &AnalysedPlan, volume: f64, pace: Option<PaceBand>) -> LeafStep {
    match plan.method.volume_unit() {
        VolumeUnit::DistanceM => LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(volume),
            Some(plan.distance_unit),
            pace,
            StepIntensity::Active,
        ),
        VolumeUnit::TimeSec => LeafStep::new(
            Some(step_labels::EASY),
            Some(kotlin_round(volume) as i32),
            None,
            None,
            pace,
            StepIntensity::Active,
        ),
    }
}

/// The easy pace a run edited to easy running keeps: `workout`'s own E-labelled pace, else `plan`'s
/// ("pace bands stay").
pub fn own_easy_pace(plan: &AnalysedPlan, workout: &ClassifiedWorkout) -> Option<PaceBand> {
    workout_classifier::labelled_paces(std::slice::from_ref(&workout.workout))
        .get(&Zone::E)
        .copied()
        .or_else(|| plan.paces.get(&Zone::E).copied())
}

/// One easy step lasting as long as `workout` is planned to, at the plan's easy pace; a timed step
/// without a pace, which cannot be written, when the plan has no labelled easy pace to convert a
/// distance at.
pub fn easy_of_equal_duration(plan: &AnalysedPlan, workout: &ClassifiedWorkout) -> LeafStep {
    let seconds: f64 = workout.zone_time_sec.values().kotlin_sum();
    let easy = plan.paces.get(&Zone::E).copied();
    let Some(easy) = easy else {
        return LeafStep::new(
            Some(step_labels::EASY),
            Some(kotlin_round(seconds) as i32),
            None,
            None,
            None,
            StepIntensity::Active,
        );
    };
    let volume = match plan.method.volume_unit() {
        VolumeUnit::DistanceM => seconds / easy.mid_sec_per_mi() * METERS_PER_MILE,
        VolumeUnit::TimeSec => seconds,
    };
    easy_leaf(plan, volume)
}

/// `steps` of `workout` with their top-level easy-running steps scaled down together so the workout
/// loses at least `reduction` in the plan's unit; walk steps are never eligible, even when active or
/// counted in the plan's volume. Null when it has no easy-running step to take it from or the cut
/// would leave it empty. Repeats, strides and hills keep their size. What the easy steps keep is
/// rounded down to a whole amount ([`progression_rule::rounding_unit`]), and each scaled step is written
/// as its description line states it (in that line's unit) at the precision the encoder writes, its
/// largest step taking off any rounding excess: so the volume the edit writes, read back, is never
/// above that whole amount, and the cut never less than `reduction`.
///
/// Kotlin's `writtenForms` closure looks a leaf up by identity (`===`) among the doc's steps; every
/// caller passes the doc's own steps, so the port looks the written form up by the step's index.
pub fn shortened(
    plan: &AnalysedPlan,
    workout: &ClassifiedWorkout,
    steps: &[StepNode],
    reduction: f64,
) -> Option<Vec<StepNode>> {
    let easy_indices = easy_leaf_indices(plan, steps);
    let easy_volume = easy_volume(plan, steps);
    if easy_volume <= 0.0 {
        return None;
    }
    let written = written_forms(workout);
    let amounts: Vec<(LeafStep, WrittenAmount)> = easy_indices
        .iter()
        .filter_map(|&i| {
            let leaf = leaf_at(steps, i);
            let form = written
                .get(i)
                .cloned()
                .flatten()
                .unwrap_or_else(|| leaf.clone());
            WrittenAmount::of(plan, &form).map(|amount| (leaf.clone(), amount))
        })
        .collect();

    // What the easy steps keep, rounded down to a whole amount when that leaves any (a minute, or a
    // tenth of the unit the steps are written in, else of the plan's), so a single easy step reads as
    // the title states it and the cut is never less than `reduction`.
    let written_unit = if amounts
        .iter()
        .all(|(_, amount)| amount.unit == Some(DistanceUnit::KM))
    {
        DistanceUnit::KM
    } else if amounts
        .iter()
        .all(|(_, amount)| amount.unit == Some(DistanceUnit::MI))
    {
        DistanceUnit::MI
    } else {
        plan.distance_unit
    };
    let unit = progression_rule::rounding_unit(plan.method.volume_unit(), written_unit);
    let exact = easy_volume - reduction;
    let whole = volume_math::whole_units(exact, unit) as f64 * unit;
    let kept = if whole > 0.0 { whole } else { exact };
    // A cut that takes all the easy running drops those steps rather than writing zero-length ones;
    // with nothing else in the workout there is nothing left to propose.
    if kept / easy_volume < NEGLIGIBLE_SHARE_LEFT {
        return if easy_indices.len() < steps.len() {
            Some(
                steps
                    .iter()
                    .enumerate()
                    .filter(|(i, _)| !easy_indices.contains(i))
                    .map(|(_, node)| node.clone())
                    .collect(),
            )
        } else {
            None
        };
    }
    // Each step as it will be written: scaled, then rounded as the encoder rounds it.
    let written_total: f64 = amounts
        .iter()
        .map(|(_, amount)| amount.volume())
        .kotlin_sum();
    let factor = kept / written_total;
    let mut own: Vec<f64> = amounts
        .iter()
        .map(|(_, amount)| amount.nearest(amount.own * factor))
        .collect();
    let over: f64 = amounts
        .iter()
        .enumerate()
        .map(|(i, (_, amount))| amount.volume_of(own[i]))
        .kotlin_sum()
        - kept;
    if over > volume_math::VOLUME_EPSILON {
        // The largest step, the last of equals, gives up the rounding excess, rounded down to what can
        // be written. Kotlin's `indices.reversed().maxBy` keeps the first maximum in reversed order,
        // the last of equals in forward order: a strict-`>` fold over the reversed indices.
        let mut j = 0;
        let mut best = f64::NEG_INFINITY;
        for idx in (0..amounts.len()).rev() {
            let v = amounts[idx].1.volume_of(own[idx]);
            if v > best {
                best = v;
                j = idx;
            }
        }
        let amount = &amounts[j].1;
        own[j] = amount.rounded_down(own[j] - over / amount.per_own);
    }
    // `cut`: each easy step's replacement by its index in `steps`, None when its own scaled to zero
    // (the step is dropped, as Kotlin's `mapNotNull` drops it).
    let mut cut: BTreeMap<usize, Option<LeafStep>> = BTreeMap::new();
    for (i, (_, amount)) in amounts.iter().enumerate() {
        cut.insert(
            easy_indices[i],
            if own[i] > 0.0 {
                Some(amount.with_own(own[i]))
            } else {
                None
            },
        );
    }
    let result: Vec<StepNode> = steps
        .iter()
        .enumerate()
        .filter_map(|(i, node)| match cut.get(&i) {
            Some(Some(replacement)) => Some(StepNode::Leaf(replacement.clone())),
            Some(None) => None,
            None => Some(node.clone()),
        })
        .collect();
    if result.is_empty() {
        None
    } else {
        Some(result)
    }
}

/// `steps` of an easy run with `increase` more easy running, in the method's unit.
pub fn extended(
    plan: &AnalysedPlan,
    workout: &ClassifiedWorkout,
    steps: &[StepNode],
    increase: f64,
) -> Option<Vec<StepNode>> {
    if workout.kind != WorkoutKind::Easy || increase <= volume_math::VOLUME_EPSILON {
        return None;
    }
    let unit = progression_rule::rounding_unit(plan.method.volume_unit(), plan.distance_unit);
    let units = volume_math::whole_units(increase - volume_math::VOLUME_EPSILON, unit);
    if units <= 0 {
        return None;
    }
    let mut result: Vec<StepNode> = steps.to_vec();
    result.push(StepNode::Leaf(easy_leaf_at_pace(
        plan,
        units as f64 * unit,
        own_easy_pace(plan, workout),
    )));
    Some(result)
}

/// How `workout`'s description writes each of its top-level steps, aligned with the doc's steps: the
/// step in its line's unit with that amount alone ([`workout_text_editor::as_written`]), else None,
/// which the encoder writes in its own stated amount.
fn written_forms(workout: &ClassifiedWorkout) -> Vec<Option<LeafStep>> {
    let steps: Vec<StepNode> = workout
        .workout
        .doc
        .as_ref()
        .map(|doc| doc.steps.clone())
        .unwrap_or_default();
    let lines: Vec<Option<LeafStep>> = workout
        .workout
        .description
        .as_deref()
        .and_then(|it| workout_text_editor::as_written(it, &steps))
        .unwrap_or_default();
    steps
        .iter()
        .zip(lines)
        .map(|(node, form)| match (node, form) {
            (StepNode::Leaf(_), Some(form)) => Some(form),
            _ => None,
        })
        .collect()
}

/// A leaf's written amount: `own` metres, in `unit`, or seconds when `unit` is null, whose volume in
/// the plan's unit is `per_own` per unit of `own`. `grid` is the step the encoder writes it in (a
/// hundredth of a mile or kilometre, a second), null for a distance with no unit, which is never
/// written.
pub struct WrittenAmount {
    leaf: LeafStep,
    pub own: f64,
    pub unit: Option<DistanceUnit>,
    pub per_own: f64,
    grid: Option<f64>,
    time: bool,
}

impl WrittenAmount {
    /// The step's volume in the plan's unit: `volume_of(own)`.
    pub fn volume(&self) -> f64 {
        self.volume_of(self.own)
    }

    pub fn volume_of(&self, amount: f64) -> f64 {
        amount * self.per_own
    }

    /// `amount` as the encoder writes it: half-up to a hundredth of the unit, or a whole second.
    pub fn nearest(&self, amount: f64) -> f64 {
        self.on_grid(amount, DecimalRounding::HalfUp)
    }

    /// `amount` rounded down to what the encoder can write.
    pub fn rounded_down(&self, amount: f64) -> f64 {
        self.on_grid(
            amount + self.grid.unwrap_or(0.0) * volume_math::UNIT_SLACK,
            DecimalRounding::Floor,
        )
    }

    fn on_grid(&self, amount: f64, mode: DecimalRounding) -> f64 {
        let Some(step) = self.grid else {
            return amount;
        };
        // Kotlin's `roundIntegralDecimal` is an `expect` that cannot fail on a finite amount; the Rust
        // port fails the same way (a panic) on a non-finite one.
        round_integral_decimal(amount / step, mode).expect("a finite amount") * step
    }

    /// `leaf` with `amount` as its written amount, any other amount it carries scaled alike.
    pub fn with_own(&self, amount: f64) -> LeafStep {
        if self.time {
            LeafStep {
                duration_sec: Some(kotlin_round(amount) as i32),
                distance_m: self.leaf.distance_m.map(|d| d * (amount / self.own)),
                ..self.leaf.clone()
            }
        } else {
            LeafStep {
                distance_m: Some(amount),
                duration_sec: self
                    .leaf
                    .duration_sec
                    .map(|s| kotlin_round(s as f64 * amount / self.own) as i32),
                ..self.leaf.clone()
            }
        }
    }

    /// `leaf`'s written amount in `plan`; null when it has none or no volume to scale.
    pub fn of(plan: &AnalysedPlan, leaf: &LeafStep) -> Option<WrittenAmount> {
        let with_pace = LeafStep {
            pace: leaf.pace.or_else(|| plan.paces.get(&Zone::E).copied()),
            ..leaf.clone()
        };
        let volume = with_pace.volume(plan.method.volume_unit(), false);
        if volume <= 0.0 {
            return None;
        }
        match leaf.stated_amount() {
            Some(StepAmount::Distance { meters, unit }) => Some(WrittenAmount {
                leaf: leaf.clone(),
                own: meters,
                unit,
                per_own: volume / meters,
                grid: unit.map(hundredth),
                time: false,
            }),
            Some(StepAmount::Time { seconds }) => Some(WrittenAmount {
                leaf: leaf.clone(),
                own: seconds as f64,
                unit: None,
                per_own: volume / seconds as f64,
                grid: Some(1.0),
                time: true,
            }),
            None => None,
        }
    }
}

fn hundredth(unit: DistanceUnit) -> f64 {
    unit.metres() / HUNDREDTHS
}

/// The volume of `steps`' top-level easy-running steps in `plan`'s unit: all that [`shortened`] can
/// take a cut from.
pub fn easy_volume(plan: &AnalysedPlan, steps: &[StepNode]) -> f64 {
    easy_leaf_indices(plan, steps)
        .iter()
        .map(|&i| {
            let leaf = leaf_at(steps, i);
            let with_pace = LeafStep {
                pace: leaf.pace.or_else(|| plan.paces.get(&Zone::E).copied()),
                ..leaf.clone()
            };
            with_pace.volume(plan.method.volume_unit(), false)
        })
        .kotlin_sum()
}

/// `steps`' top-level easy-running steps, each step's zone read exactly as `plan` was classified
/// ([`workout_classifier::zone_in`]): on a calendar schedule its label decides, so a T, I, R or sub-T
/// step stays work at any pace and an easy, long, warm-up or cool-down step stays easy running at any
/// pace, and its pace only for an unlabelled step, so an unlabelled tempo is never taken for easy
/// running. Returns the steps' indices, which [`shortened`] needs for its identity comparisons.
fn easy_leaf_indices(plan: &AnalysedPlan, steps: &[StepNode]) -> Vec<usize> {
    steps
        .iter()
        .enumerate()
        .filter(|(_, node)| {
            matches!(node, StepNode::Leaf(_)) && {
                let StepNode::Leaf(leaf) = node else {
                    unreachable!()
                };
                !leaf.is_walk() && workout_classifier::zone_in(plan, leaf) == Zone::E
            }
        })
        .map(|(i, _)| i)
        .collect()
}

fn leaf_at(steps: &[StepNode], i: usize) -> &LeafStep {
    match &steps[i] {
        StepNode::Leaf(leaf) => leaf,
        StepNode::Repeat(_) => unreachable!("an easy leaf index names a leaf"),
    }
}

/// The volume, in `plan`'s unit, of `workout` with `steps`: how the analysis will measure it once
/// edited.
pub fn workout_volume(plan: &AnalysedPlan, workout: &ClassifiedWorkout, steps: &[StepNode]) -> f64 {
    let edited = PlanWorkout {
        doc: Some(WorkoutDoc {
            steps: steps.to_vec(),
        }),
        ..workout.workout.clone()
    };
    workout_classifier::classify(
        &plan.folder,
        std::slice::from_ref(&edited),
        &plan.method,
        None,
        &plan.paces,
        None,
        false,
        plan.distance_unit,
        plan.walks_counted,
    )
    .workouts
    .first()
    .expect("a single workout classifies to itself")
    .volume
}

/// The volume, in `plan`'s unit, of `workout`'s running outside repeat blocks with `steps`: the figure
/// its derived title leads with ("Easy 3.8 mi + 6 Strides"), and so the one a suggestion's title and
/// reason name a cut run by.
pub fn running_volume(plan: &AnalysedPlan, workout: &ClassifiedWorkout, steps: &[StepNode]) -> f64 {
    let leaves: Vec<StepNode> = steps
        .iter()
        .filter(|node| matches!(node, StepNode::Leaf(_)))
        .cloned()
        .collect();
    workout_volume(plan, workout, &leaves)
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use chrono::NaiveDate;

    fn start() -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, 1).expect("a real date")
    }

    fn plan_for(steps: Vec<StepNode>) -> (AnalysedPlan, Vec<StepNode>) {
        let workout = PlanWorkout {
            id: 7,
            folder_id: 10,
            day: 0,
            name: "Easy".to_string(),
            description: None,
            doc: Some(WorkoutDoc {
                steps: steps.clone(),
            }),
        };
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let method = TrainingMethod::Daniels(DanielsMethod::default());
        let paces = workout_classifier::labelled_paces(std::slice::from_ref(&workout));
        let plan = workout_classifier::classify(
            &folder,
            std::slice::from_ref(&workout),
            &method,
            None,
            &paces,
            None,
            false,
            DistanceUnit::MI,
            false,
        );
        (plan, steps)
    }

    /// Mirrors `SharedWrittenCutTest.kt`'s `equal but distinct steps retain their own rounded cuts`.
    #[test]
    fn equal_but_distinct_steps_retain_their_own_rounded_cuts() {
        let first = LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(METERS_PER_MILE),
            Some(DistanceUnit::MI),
            None,
            StepIntensity::Active,
        );
        let steps = vec![
            StepNode::Leaf(first.clone()),
            StepNode::Leaf(first.clone()),
            StepNode::Leaf(LeafStep {
                distance_m: Some(0.7 * METERS_PER_MILE),
                ..first.clone()
            }),
        ];
        let (plan, steps) = plan_for(steps);
        let cut = shortened(
            &plan,
            plan.workouts.first().expect("the plan holds it"),
            &steps,
            0.9 * METERS_PER_MILE,
        )
        .expect("the cut applies");
        let miles: Vec<f64> = cut
            .iter()
            .map(|node| match node {
                StepNode::Leaf(leaf) => leaf.distance_m.expect("a distance") / METERS_PER_MILE,
                StepNode::Repeat(_) => panic!("a leaf"),
            })
            .map(|mi| kotlin_round(mi * 100.0) / 100.0)
            .collect();
        assert_eq!(vec![0.67, 0.66, 0.47], miles);
    }

    /// Mirrors `SharedWrittenCutTest.kt`'s `a repeated reference mapped to a zero cut is removed at
    /// every occurrence`. Kotlin compares the leaves by identity here; the port's per-index cut gives
    /// every occurrence the same value, so a zero cut drops every occurrence the same way.
    #[test]
    fn a_repeated_reference_mapped_to_a_zero_cut_is_removed_at_every_occurrence() {
        let short = LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(0.01 * METERS_PER_MILE),
            Some(DistanceUnit::MI),
            None,
            StepIntensity::Active,
        );
        let long = LeafStep {
            distance_m: Some(10.0 * METERS_PER_MILE),
            ..short.clone()
        };
        let steps = vec![
            StepNode::Leaf(short.clone()),
            StepNode::Leaf(short),
            StepNode::Leaf(long),
        ];
        let (plan, steps) = plan_for(steps);
        let cut = shortened(
            &plan,
            plan.workouts.first().expect("the plan holds it"),
            &steps,
            9.92 * METERS_PER_MILE,
        )
        .expect("the cut applies");
        assert_eq!(1, cut.len());
        let StepNode::Leaf(only) = &cut[0] else {
            panic!("a leaf")
        };
        assert_eq!(
            0.1,
            kotlin_round(only.distance_m.expect("a distance") / METERS_PER_MILE * 100.0) / 100.0
        );
    }

    /// Mirrors `SharedWrittenCutTest.kt`'s `multiple easy steps are cut without exceeding the requested
    /// volume`.
    #[test]
    fn multiple_easy_steps_are_cut_without_exceeding_the_requested_volume() {
        let steps = vec![
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::EASY),
                None,
                Some(0.7 * METERS_PER_MILE),
                Some(DistanceUnit::MI),
                None,
                StepIntensity::Active,
            )),
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::EASY),
                None,
                Some(2.9 * METERS_PER_MILE),
                Some(DistanceUnit::MI),
                None,
                StepIntensity::Active,
            )),
        ];
        let (plan, steps) = plan_for(steps);
        let cut = shortened(
            &plan,
            plan.workouts.first().expect("the plan holds it"),
            &steps,
            0.9 * METERS_PER_MILE,
        )
        .expect("the cut applies");
        let distances: Vec<f64> = cut
            .iter()
            .map(|node| match node {
                StepNode::Leaf(leaf) => leaf.distance_m.expect("a distance") / METERS_PER_MILE,
                StepNode::Repeat(_) => panic!("a leaf"),
            })
            .collect();
        let rounded: Vec<f64> = distances
            .iter()
            .map(|mi| kotlin_round(mi * 100.0) / 100.0)
            .collect();
        assert_eq!(vec![0.53, 2.17], rounded);
        assert!(distances.iter().kotlin_sum() <= 2.7 + 1e-9);
    }

    /// Mirrors `SharedWrittenCutTest.kt`'s `percentage rounding keeps a small violation visible`.
    #[test]
    fn percentage_rounding_keeps_a_small_violation_visible() {
        assert_eq!("35.4", percentage_above_limit(0.3531, 0.35));
        assert_eq!("36", percentage_above_limit(0.358, 0.35));
    }
}
