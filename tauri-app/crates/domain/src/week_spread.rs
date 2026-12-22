//! How rule 1 spreads an over-limit week's excess over its runs — rules/WeekSpread.kt.

use crate::num::KotlinSum;
use std::collections::BTreeSet;

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::SECONDS_PER_MINUTE;
use crate::hard_days::WorkoutKind;
use crate::progression_rule;
use crate::rule_draft::{easy_volume, shortened, workout_volume};
use crate::training_method::TrainingMethod;
use crate::volume_math;
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_model::{DistanceUnit, StepNode, VolumeUnit};

/// One workout a week card changes: `run` to `steps`, `cut` less volume in the plan's unit (negative
/// adds volume).
#[derive(Debug, Clone, PartialEq)]
pub struct WeekCut {
    pub run: ClassifiedWorkout,
    pub steps: Vec<StepNode>,
    pub cut: f64,
}

/// Why a run was cut before the week's easy runs: to keep a long run within its `share_cap` share,
/// or to its per-run limit. Declaration order is the Kotlin insertion order the engine's `first` set
/// shows: a per-run cut is found before a share cut.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum FirstCut {
    PerRun,
    Share,
}

/// What else holds a week's spread ([`WeekSpreads::spread`]): how much a run must lose anyway,
/// `must_cut` (a calendar run over its per-run limit); the length the week's longest run must keep,
/// `chain_need`, as a later week's run steps up from it; the most of the week a long run may be
/// afterwards, `share_cap` (none when rule 2 does not hold the week), judged with `capped` runs
/// counted as runs fewer, and whether rule 2 flags the week now, so its long run is cut to it first
/// (`share_first`).
#[derive(Clone)]
pub struct SpreadLimits<'a> {
    pub must_cut: &'a dyn Fn(&ClassifiedWorkout) -> f64,
    pub chain_need: f64,
    pub share_cap: Option<f64>,
    pub capped: i32,
    pub share_first: bool,
}

impl<'a> SpreadLimits<'a> {
    /// The Kotlin two-argument form; the rest default.
    pub fn new(
        must_cut: &'a dyn Fn(&ClassifiedWorkout) -> f64,
        chain_need: f64,
    ) -> SpreadLimits<'a> {
        SpreadLimits {
            must_cut,
            chain_need,
            share_cap: None,
            capped: 0,
            share_first: false,
        }
    }
}

/// How rule 1 spreads an over-limit week's excess over its runs ([`WeekSpreads::spread`]): the `cuts`
/// it makes, what is `left` over the limit after them (0 when none), how many of the week's runs from
/// today have no steps to edit (`unreadable`), how many do (`editable`) and whether it has any run
/// from today to cut at all (`any_run`), the `easy_floor` no easy run is cut below, why any run was cut
/// before the easy runs (`first`), and whether a run kept length a later week's long run steps up from
/// (`chain_held`). `share_cap` is the share of the week its long runs were held to; `share_alongside`
/// says a long run was cut beside the easy runs to stay within it, and `over_share` names the long runs
/// the cuts could not bring within it.
#[derive(Debug, Clone, PartialEq)]
pub struct WeekSpread {
    pub cuts: Vec<WeekCut>,
    pub left: f64,
    pub unreadable: i32,
    pub easy_floor: f64,
    pub first: BTreeSet<FirstCut>,
    pub chain_held: bool,
    pub any_run: bool,
    pub editable: i32,
    pub share_cap: Option<f64>,
    pub share_alongside: bool,
    pub over_share: BTreeSet<i64>,
}

impl WeekSpread {
    /// A new spread; the five required fields are positional, the rest default (`editable` to the
    /// cuts' count, as the Kotlin default reads them). Set them with struct update.
    pub fn new(
        cuts: Vec<WeekCut>,
        left: f64,
        unreadable: i32,
        easy_floor: f64,
        first: BTreeSet<FirstCut>,
    ) -> WeekSpread {
        let editable = cuts.len() as i32;
        WeekSpread {
            editable,
            cuts,
            left,
            unreadable,
            easy_floor,
            first,
            chain_held: false,
            any_run: true,
            share_cap: None,
            share_alongside: false,
            over_share: BTreeSet::new(),
        }
    }
}

/// `volume` in `method`'s unit as a reason states it, to a tenth of the plan's `unit` or a whole
/// minute, so the figures a card shows add up as shown.
pub fn shown_volume(method: &TrainingMethod, unit: DistanceUnit, volume: f64) -> f64 {
    match method.volume_unit() {
        VolumeUnit::DistanceM => {
            (volume / unit.metres() * TENTHS + 0.5).floor() * unit.metres() / TENTHS
        }
        VolumeUnit::TimeSec => {
            (volume / SECONDS_PER_MINUTE as f64 + 0.5).floor() * SECONDS_PER_MINUTE as f64
        }
    }
}

const TENTHS: f64 = 10.0;

/// Rule 1's spread of an over-limit week's excess over its runs (DOMAIN "§6 rule 1").
pub struct WeekSpreads;

impl WeekSpreads {
    /// The shortest an easy run is cut to, in miles for a mile plan: app default (no book source).
    pub const EASY_FLOOR_MI: f64 = 2.0;

    /// The shortest an easy run is cut to, in kilometres for a kilometre plan: app default (no book
    /// source).
    pub const EASY_FLOOR_KM: f64 = 3.0;

    /// The shortest an easy run is cut to in `method`'s unit, for a plan written in `unit`:
    /// [`EASY_FLOOR_MI`] or [`EASY_FLOOR_KM`], never below the method's shortest easy run; a time
    /// plan's is that shortest run.
    pub fn easy_floor(method: &TrainingMethod, unit: DistanceUnit) -> f64 {
        match method.volume_unit() {
            VolumeUnit::DistanceM => method.easy_run_minimum().max(if unit == DistanceUnit::KM {
                Self::EASY_FLOOR_KM * unit.metres()
            } else {
                Self::EASY_FLOOR_MI * unit.metres()
            }),
            VolumeUnit::TimeSec => method.easy_run_minimum(),
        }
    }

    /// Week `i` of `plan` brought down to `limit` by cutting its runs from today, never a race or a
    /// workout the rules do not edit, one rounding unit of easy running at a time ([`shortened`]), so
    /// the week lands on the limit, never above it and less than one unit under: first what a run must
    /// lose anyway ([`SpreadLimits::must_cut`]), and, when rule 2 flags the week, its long run to the
    /// share of `limit`; then the easy runs, in proportion to their size and none below `easy_floor`;
    /// then the long runs; then the sessions, each keeping its non-easy steps and the method's shortest
    /// run of easy running. A run that would land under its floor stops above it and the next run or
    /// kind takes the rest. No cut leaves the week's longest run under [`SpreadLimits::chain_need`] or
    /// a long run over [`SpreadLimits::share_cap`] of the week after the cuts: when the cuts so far
    /// break the share, the long run gives up more and the other runs are given back what the week then
    /// no longer needs to lose.
    pub fn spread(
        input: &AnalysisInput,
        plan: &AnalysedPlan,
        i: i32,
        limit: f64,
        limits: &SpreadLimits,
    ) -> WeekSpread {
        let mut ctx = Spread::new(input, plan, i, limit, limits);
        ctx.run()
    }
}

/// A lane's state while its run is as planned. Kotlin's `Int.MAX_VALUE`; the memo Kotlin keeps per
/// lane is dropped — `at` is pure, so recomputing changes nothing observable.
const UNCHANGED: i32 = i32::MAX;

/// One run of a week the spread may cut, `run` of `plan`, in states of whole rounding units of easy
/// running kept ([`shortened`]), or [`UNCHANGED`]; never below its floor: an easy or long run's
/// `easy_floor`, a session's work and the method's shortest run of easy running, and for any run what
/// is not easy running.
struct Lane<'a> {
    plan: &'a AnalysedPlan,
    run: ClassifiedWorkout,
    steps: Vec<StepNode>,
    easy: f64,
    unit: f64,
    top: i32,
    floor: f64,
    state: i32,
}

impl<'a> Lane<'a> {
    fn new(plan: &'a AnalysedPlan, run: &ClassifiedWorkout, easy_floor: f64) -> Lane<'a> {
        let steps = run
            .workout
            .doc
            .as_ref()
            .expect("a lane's run has steps")
            .steps
            .clone();
        let easy = easy_volume(plan, &steps);
        let unit = progression_rule::rounding_unit(plan.method.volume_unit(), plan.distance_unit);
        let top = volume_math::whole_units(easy - VOLUME_EPSILON, unit);
        let kept = run.volume - easy;
        let floor = match run.kind {
            WorkoutKind::Easy | WorkoutKind::Long => easy_floor.max(kept),
            _ => kept + easy.min(plan.method.easy_run_minimum()),
        };
        Lane {
            plan,
            run: run.clone(),
            steps,
            easy,
            unit,
            top,
            floor,
            state: UNCHANGED,
        }
    }

    fn at(&self, k: i32) -> Option<(Vec<StepNode>, f64)> {
        shortened(
            self.plan,
            &self.run,
            &self.steps,
            self.easy - k as f64 * self.unit,
        )
        .map(|it| (it.clone(), workout_volume(self.plan, &self.run, &it)))
    }

    fn volume_at(&self, k: i32) -> f64 {
        if k == UNCHANGED {
            self.run.volume
        } else {
            self.at(k)
                .expect("a state the spread reached has a written form")
                .1
        }
    }

    fn volume(&self) -> f64 {
        self.volume_at(self.state)
    }

    /// The next state down whose volume is less and still at its floor, or null.
    fn down(&self) -> Option<i32> {
        let mut k = self.state.min(self.top + 1) - 1;
        while k >= 0 {
            let next = match self.at(k) {
                Some((_, next)) => next,
                None => return None,
            };
            if next < self.volume() - VOLUME_EPSILON {
                return if next >= self.floor - VOLUME_EPSILON {
                    Some(k)
                } else {
                    None
                };
            }
            k -= 1;
        }
        None
    }

    /// The next state up whose volume is more, [`UNCHANGED`] past the last; null while unchanged.
    fn up(&self) -> Option<i32> {
        if self.state == UNCHANGED {
            return None;
        }
        let mut k = self.state + 1;
        while k <= self.top {
            if let Some((_, next)) = self.at(k) {
                if next > self.volume() + VOLUME_EPSILON {
                    return Some(k);
                }
            }
            k += 1;
        }
        Some(UNCHANGED)
    }

    fn cut(&self) -> Option<WeekCut> {
        if self.state == UNCHANGED {
            return None;
        }
        let (after, volume) = self
            .at(self.state)
            .expect("a state the spread reached has a written form");
        let cut = WeekCut {
            run: self.run.clone(),
            steps: after,
            cut: self.run.volume - volume,
        };
        if cut.cut > VOLUME_EPSILON {
            Some(cut)
        } else {
            None
        }
    }
}

/// The Kotlin `spread` body's shared state: its local closures, as methods over the week, the lanes
/// and the limits. Kotlin's `it === lane.run` identity comparisons become workout-id comparisons —
/// a plan's workout ids are unique, so the two agree.
struct Spread<'a> {
    plan: &'a AnalysedPlan,
    week_index: i32,
    week: Vec<ClassifiedWorkout>,
    limits: &'a SpreadLimits<'a>,
    limit: f64,
    easy_floor: f64,
    runs: Vec<ClassifiedWorkout>,
    lanes: Vec<Lane<'a>>,
    chain_blocked: bool,
}

impl<'a> Spread<'a> {
    fn new(
        input: &'a AnalysisInput,
        plan: &'a AnalysedPlan,
        i: i32,
        limit: f64,
        limits: &'a SpreadLimits<'a>,
    ) -> Spread<'a> {
        let week = plan.week(i);
        let runs: Vec<ClassifiedWorkout> = week
            .iter()
            .filter(|w| {
                w.kind != WorkoutKind::Race
                    && w.date >= input.today
                    && !input.fixed_workout_ids.contains(&w.workout.id)
            })
            .cloned()
            .collect();
        let easy_floor = WeekSpreads::easy_floor(&plan.method, plan.distance_unit);
        let lanes: Vec<Lane<'a>> = runs
            .iter()
            .filter(|w| w.workout.doc.is_some())
            .map(|w| Lane::new(plan, w, easy_floor))
            .collect();
        Spread {
            plan,
            week_index: i,
            week,
            limits,
            limit,
            easy_floor,
            runs,
            lanes,
            chain_blocked: false,
        }
    }

    fn volume_of(&self, w: &ClassifiedWorkout) -> f64 {
        self.lanes
            .iter()
            .find(|l| l.run.workout.id == w.workout.id)
            .map(|l| l.volume())
            .unwrap_or(w.volume)
    }

    fn total(&self) -> f64 {
        self.week.iter().map(|w| self.volume_of(w)).kotlin_sum()
    }

    fn week_volumes(&self) -> Vec<f64> {
        self.week.iter().map(|w| self.volume_of(w)).collect()
    }

    fn shown(&self, x: f64) -> f64 {
        shown_volume(&self.plan.method, self.plan.distance_unit, x)
    }

    // The week as the card will show it: scheduled less each row's cut, both rounded as shown
    // (review RR2-1).
    fn shown_week(&self) -> f64 {
        self.shown(self.plan.week_volume(self.week_index))
            - self
                .lanes
                .iter()
                .filter(|l| l.state != UNCHANGED)
                .map(|l| self.shown(l.run.volume) - self.shown(l.volume()))
                .kotlin_sum()
    }

    fn over(&self) -> bool {
        self.total() > self.limit + VOLUME_EPSILON
            || self.shown_week() > self.shown(self.limit) + VOLUME_EPSILON
    }

    fn longest(&self) -> f64 {
        self.week
            .iter()
            .filter(|w| w.kind != WorkoutKind::Race)
            .map(|w| self.volume_of(w))
            // `maxOfOrNull` keeps the first maximum: a strict-`>` fold.
            .fold(None, |acc: Option<f64>, v| {
                Some(match acc {
                    Some(a) if v > a => v,
                    other => other.unwrap_or(v),
                })
            })
            .unwrap_or(0.0)
    }

    fn long_indices(&self) -> Vec<usize> {
        self.lanes
            .iter()
            .enumerate()
            .filter(|(_, l)| l.run.kind == WorkoutKind::Long)
            .map(|(i, _)| i)
            .collect()
    }

    fn share_ok(&self) -> bool {
        let Some(cap) = self.limits.share_cap else {
            return true;
        };
        let total = self.total();
        self.long_indices().iter().all(|li| {
            let long = &self.lanes[*li];
            long.volume() <= cap * total + VOLUME_EPSILON
                || (cap <= self.plan.method.long_run_max_share()
                    && self.plan.method.long_run_passes_share(
                        long.volume(),
                        &self.week_volumes(),
                        self.limits.capped,
                    ))
        })
    }

    // How far the long runs are over their share: a give-back may not make it worse.
    fn over_share(&self) -> f64 {
        match self.limits.share_cap {
            Some(cap) => {
                let total = self.total();
                self.long_indices()
                    .iter()
                    .map(|li| self.lanes[*li].volume() - cap * total)
                    .fold(None, |acc: Option<f64>, v| {
                        Some(match acc {
                            Some(a) if v > a => v,
                            other => other.unwrap_or(v),
                        })
                    })
                    .unwrap_or(0.0)
            }
            None => 0.0,
        }
    }

    // A step down that keeps the week's longest run at the length a later week steps up from, or no
    // shorter than now.
    fn down(&mut self, li: usize) -> Option<i32> {
        let next = self.lanes[li].down()?;
        let before = self.longest();
        let run_id = self.lanes[li].run.workout.id;
        let after = self
            .week
            .iter()
            .filter(|w| w.kind != WorkoutKind::Race)
            .map(|w| {
                if w.workout.id == run_id {
                    self.lanes[li].volume_at(next)
                } else {
                    self.volume_of(w)
                }
            })
            .reduce(|a, b| if b > a { b } else { a })
            .expect("the week has a non-race run");
        let ok = after >= self.limits.chain_need.min(before) - VOLUME_EPSILON;
        if !ok {
            self.chain_blocked = true;
        }
        if ok {
            Some(next)
        } else {
            None
        }
    }

    // The lane kinds in the order the spread cuts them: easy, long, quality; anything else last.
    fn kinds(&self, li: usize) -> i32 {
        let order = [WorkoutKind::Easy, WorkoutKind::Long, WorkoutKind::Quality];
        order
            .iter()
            .position(|&k| k == self.lanes[li].run.kind)
            .map_or(order.len() as i32, |p| p as i32)
    }

    fn ratio(&self, li: usize) -> f64 {
        self.lanes[li].volume() / self.lanes[li].run.volume
    }

    fn run(&mut self) -> WeekSpread {
        let mut first: BTreeSet<FirstCut> = BTreeSet::new();
        // What a run must lose anyway, one unit at a time.
        for li in 0..self.lanes.len() {
            let most = self.lanes[li].run.volume - (self.limits.must_cut)(&self.lanes[li].run);
            while self.lanes[li].volume() > most + VOLUME_EPSILON {
                match self.lanes[li].down() {
                    Some(k) => {
                        self.lanes[li].state = k;
                        first.insert(FirstCut::PerRun);
                    }
                    None => break,
                }
            }
        }
        if self.limits.share_first {
            let cap = self
                .limits
                .share_cap
                .expect("shareFirst carries a shareCap");
            for li in self.long_indices() {
                while self.lanes[li].volume() > cap * self.limit + VOLUME_EPSILON {
                    match self.down(li) {
                        Some(k) => {
                            self.lanes[li].state = k;
                            first.insert(FirstCut::Share);
                        }
                        None => break,
                    }
                }
            }
        }
        // Then a unit at a time from the run of the earliest kind that can give one, the least cut so
        // far first.
        while self.over() {
            let mut order: Vec<usize> = (0..self.lanes.len()).collect();
            order.sort_by(|&a, &b| {
                self.kinds(a)
                    .cmp(&self.kinds(b))
                    .then_with(|| self.ratio(b).total_cmp(&self.ratio(a)))
                    .then_with(|| self.lanes[b].volume().total_cmp(&self.lanes[a].volume()))
            });
            let mut applied = false;
            for &li in &order {
                if let Some(k) = self.down(li) {
                    self.lanes[li].state = k;
                    applied = true;
                    break;
                }
            }
            if !applied {
                break;
            }
        }
        let mut share_cut = false;
        while !self.share_ok() {
            // `maxByOrNull` keeps the first maximum: a strict-`>` fold.
            let mut best: Option<usize> = None;
            let mut best_v = f64::NEG_INFINITY;
            for li in self.long_indices() {
                let v = self.lanes[li].volume() / self.total();
                if v > best_v {
                    best_v = v;
                    best = Some(li);
                }
            }
            let Some(li) = best else { break };
            let Some(k) = self.down(li) else { break };
            self.lanes[li].state = k;
            share_cut = true;
        }
        // Each unit the week no longer needs to lose goes back, sessions first, then the long run,
        // then the most cut easy run.
        loop {
            let mut candidates: Vec<usize> = (0..self.lanes.len())
                .filter(|&li| self.lanes[li].state != UNCHANGED)
                .collect();
            candidates.sort_by(|&a, &b| {
                self.kinds(b)
                    .cmp(&self.kinds(a))
                    .then_with(|| self.ratio(a).total_cmp(&self.ratio(b)))
            });
            let mut back: Option<(usize, i32)> = None;
            for &li in &candidates {
                let Some(up) = self.lanes[li].up() else {
                    continue;
                };
                let was = self.lanes[li].state;
                let ok = self.share_ok();
                let over = self.over_share();
                self.lanes[li].state = up;
                let fits = !self.over()
                    && self.lanes[li].volume()
                        <= self.lanes[li].run.volume - (self.limits.must_cut)(&self.lanes[li].run)
                            + VOLUME_EPSILON
                    && (self.share_ok() || (!ok && self.over_share() <= over + VOLUME_EPSILON));
                self.lanes[li].state = was;
                if fits {
                    back = Some((li, up));
                    break;
                }
            }
            let Some((li, up)) = back else { break };
            self.lanes[li].state = up;
        }
        let left = self.total() - self.limit;
        let long_indices = self.long_indices();
        WeekSpread {
            cuts: self.lanes.iter().filter_map(|l| l.cut()).collect(),
            left: if left > VOLUME_EPSILON { left } else { 0.0 },
            unreadable: self.runs.len() as i32 - self.lanes.len() as i32,
            easy_floor: self.easy_floor,
            first,
            chain_held: self.chain_blocked && left > VOLUME_EPSILON,
            any_run: !self.runs.is_empty(),
            editable: self.lanes.len() as i32,
            share_cap: self.limits.share_cap,
            share_alongside: share_cut
                && long_indices
                    .iter()
                    .any(|li| self.lanes[*li].state != UNCHANGED),
            over_share: match self.limits.share_cap {
                Some(cap) if !self.share_ok() => long_indices
                    .iter()
                    .filter(|&&li| self.lanes[li].volume() > cap * self.total() + VOLUME_EPSILON)
                    .map(|&li| self.lanes[li].run.workout.id)
                    .collect(),
                _ => BTreeSet::new(),
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use crate::analysed_plan::AnalysedPlan;
    use crate::analysis_input::AnalysisInput;
    use crate::decimal_format::kotlin_double_to_string;
    use crate::fingerprint;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::hard_days::WorkoutKind;
    use crate::num;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::progression_rule::ProgressionBasis;
    use crate::rule;
    use crate::rule_fixtures;
    use crate::rule_ids::RuleIds;
    use crate::rules_engine;
    use crate::suggestion::Suggestion;
    use crate::suggestion_action::SuggestionAction;
    use crate::week_cards;
    use crate::workout_classifier;
    use crate::workout_encoder;
    use crate::workout_model::{
        step_labels, DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
        WorkoutDoc,
    };
    use chrono::Duration;
    use std::collections::{BTreeMap, BTreeSet};

    /// The Kotlin `wu`: a 0.5 mi warm-up at the Daniels E band.
    fn wu() -> LeafStep {
        LeafStep::new(
            Some(step_labels::WARM_UP),
            None,
            Some(rule_fixtures::mi(0.5)),
            Some(DistanceUnit::MI),
            Some(rule_fixtures::d_bands().e),
            StepIntensity::Warmup,
        )
    }

    /// The Kotlin `cd`: a 0.5 mi cool-down at the Daniels E band.
    fn cd() -> LeafStep {
        LeafStep::new(
            Some(step_labels::COOL_DOWN),
            None,
            Some(rule_fixtures::mi(0.5)),
            Some(DistanceUnit::MI),
            Some(rule_fixtures::d_bands().e),
            StepIntensity::Cooldown,
        )
    }

    /// The user's example: 8.5 mi against a 7.0 mi limit, one easy run of 2.25 mi, a tempo session
    /// and a 4 mi long run.
    fn example() -> AnalysedPlan {
        rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.25,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    3,
                    vec![
                        StepNode::Leaf(wu()),
                        StepNode::Leaf(rule_fixtures::t_rep(1.25)),
                        StepNode::Leaf(cd()),
                    ],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(4.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        )
    }

    /// Rule 1's single week card among `suggestions`, as the Kotlin `weekCard`.
    fn week_card(suggestions: &[Suggestion]) -> Suggestion {
        let cards: Vec<Suggestion> = suggestions
            .iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .cloned()
            .collect();
        assert_eq!(1, cards.len(), "exactly one rule 1 card");
        cards.into_iter().next().expect("one card")
    }

    /// Each edited workout's volume after `card`, by id, in miles, as the Kotlin `milesAfter`.
    fn miles_after(card: &Suggestion) -> BTreeMap<i64, f64> {
        card.week_edits
            .iter()
            .map(|e| (e.workout_id, round(e.volume_after / rule_fixtures::mi(1.0))))
            .collect()
    }

    /// The Kotlin `round`: to whole hundredths, ties toward positive infinity.
    fn round(x: f64) -> f64 {
        num::kotlin_round(x * 100.0) / 100.0
    }

    /// `weeks` copies of [`example`], a week apart; ids 10 × week + 1, 2, 3, as the Kotlin
    /// `examples`.
    fn examples(weeks: i32) -> AnalysedPlan {
        let example = example();
        let workouts: Vec<PlanWorkout> = (0..weeks)
            .flat_map(|w| {
                example.workouts.iter().map(move |cw| {
                    let id = (10 * w) as i64 + cw.workout.id;
                    rule_fixtures::workout(
                        id,
                        7 * w + cw.workout.day,
                        cw.workout
                            .doc
                            .as_ref()
                            .expect("an example workout has steps")
                            .steps
                            .clone(),
                        &format!("Run {id}"),
                    )
                })
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// A calendar-like week of `easy` runs on days 0, 2 and 4 and a `long` run on Sunday; ids 1–4, as
    /// the Kotlin `shareWeek`.
    fn share_week(long: f64, easy: &[f64]) -> AnalysedPlan {
        let mut workouts: Vec<PlanWorkout> = easy
            .iter()
            .enumerate()
            .map(|(i, m)| {
                let id = i as i64 + 1;
                rule_fixtures::workout(
                    id,
                    2 * i as i32,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        *m,
                        step_labels::EASY,
                    ))],
                    &format!("Run {id}"),
                )
            })
            .collect();
        workouts.push(rule_fixtures::workout(
            4,
            6,
            vec![StepNode::Leaf(rule_fixtures::long_mi(long))],
            "Run 4",
        ));
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// The week of `plan` with `card`'s changes made is `miles` long, as the Kotlin `assertWeek`.
    fn assert_week(plan: &AnalysedPlan, card: &Suggestion, miles: f64) {
        let e = card
            .week_edits
            .first()
            .expect("a week card edits a workout");
        let week_index = plan
            .workouts
            .iter()
            .find(|w| w.workout.id == e.workout_id)
            .expect("the plan holds the edited workout")
            .week_index;
        let got = round(
            applied(plan, std::slice::from_ref(card)).week_volume(week_index)
                / rule_fixtures::mi(1.0),
        );
        assert_eq!(miles, got, "the week's length after the card");
    }

    /// Group `i` of `caps` as a double.
    fn group_f64(caps: &fancy_regex::Captures, i: usize) -> f64 {
        caps.get(i)
            .expect("a captured group")
            .as_str()
            .parse()
            .expect("a number")
    }

    /// The card's figures add up as shown, as the Kotlin `assertFigures`: the week scheduled, less
    /// the cuts its rows show, is the week it says it comes to, and that, less any excess it says is
    /// left, is never over `allowed` and, `at_limit`, under it only within rounding; each row's cut
    /// is its before less its after.
    fn assert_figures(card: &Suggestion, allowed: f64, unit: &str, at_limit: bool) {
        let n = format!(r"([\d.]+) {unit}");
        let reason = card.reason.clone();
        let scheduled = fancy_regex::Regex::new(&format!("has {n} scheduled, {n} over"))
            .unwrap()
            .captures(&reason)
            .unwrap()
            .expect("the card states its scheduled week and its excess");
        let week = group_f64(&scheduled, 1);
        let off = fancy_regex::Regex::new(&format!("takes? {n} off, bringing the week to {n}"))
            .unwrap()
            .captures(&reason)
            .ok()
            .flatten();
        let left = fancy_regex::Regex::new(&format!("leaves {n} over"))
            .unwrap()
            .captures(&reason)
            .ok()
            .flatten()
            .map(|caps| group_f64(&caps, 1))
            .unwrap_or(0.0);
        assert!(
            (week - allowed - group_f64(&scheduled, 2)).abs() < 1e-9,
            "{reason}"
        );
        let cut = off.as_ref().map(|caps| group_f64(caps, 1)).unwrap_or(0.0);
        let after = off.as_ref().map(|caps| group_f64(caps, 2)).unwrap_or(week);
        assert!((week - cut - after).abs() < 1e-9, "{reason}");
        // Never above the limit as shown; under it by the last tenth taken and each row's rounding at most.
        let under = 0.1 + 0.05 * card.plan_diff.len() as f64 + 1e-9;
        let lowest = if at_limit { allowed - under } else { 0.0 };
        if left > 0.0 {
            assert!((allowed - (after - left)).abs() < 1e-9, "{reason}");
        } else {
            assert!(
                after >= lowest && after <= allowed + 1e-9,
                "{reason}: {after} is not within {lowest} and {} ",
                allowed + 1e-9
            );
        }
        let row_cut = fancy_regex::Regex::new(&format!(r"\(−{n}")).unwrap();
        let rows: f64 = card
            .plan_diff
            .iter()
            .map(|row| {
                let proposed = row.proposed.as_ref().expect("a diff line proposes");
                group_f64(
                    &row_cut
                        .captures(proposed)
                        .unwrap()
                        .expect("a row shows its cut"),
                    1,
                )
            })
            .sum();
        assert!((cut - rows).abs() < 1e-9, "{:?}", card.plan_diff);
        let now_re = fancy_regex::Regex::new(&n).unwrap();
        let pair_re = fancy_regex::Regex::new(&format!(r"{n} \(−{n}")).unwrap();
        for row in &card.plan_diff {
            let now = group_f64(
                &now_re
                    .captures(&row.now)
                    .unwrap()
                    .expect("a row states its now"),
                1,
            );
            let proposed = row.proposed.as_ref().expect("a diff line proposes");
            let caps = pair_re
                .captures(proposed)
                .unwrap()
                .expect("a row states its change");
            let to = group_f64(&caps, 1);
            let by = group_f64(&caps, 2);
            assert!((now - to - by).abs() < 1e-9, "{row:?}");
        }
    }

    /// `plan` with `cards`' changes made: each edited workout's steps its after steps, as the Kotlin
    /// `applied`.
    fn applied(plan: &AnalysedPlan, cards: &[Suggestion]) -> AnalysedPlan {
        let after: BTreeMap<i64, Vec<StepNode>> = cards
            .iter()
            .flat_map(|c| c.week_edits.iter())
            .map(|e| {
                (
                    e.workout_id,
                    e.after.steps.clone().expect("an edit states its steps"),
                )
            })
            .collect();
        let workouts: Vec<PlanWorkout> = plan
            .workouts
            .iter()
            .map(|w| {
                after
                    .get(&w.workout.id)
                    .map(|steps| {
                        rule_fixtures::workout(
                            w.workout.id,
                            w.workout.day,
                            steps.clone(),
                            &format!("Run {}", w.workout.id),
                        )
                    })
                    .unwrap_or_else(|| w.workout.clone())
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// A kilometre workout, as the Kotlin `kmWorkout`.
    fn km_workout(id: i64, day: i32, steps: Vec<StepNode>) -> PlanWorkout {
        PlanWorkout {
            id,
            folder_id: rule_fixtures::FOLDER_ID,
            day,
            name: format!("Run {id}"),
            description: Some(
                workout_encoder::encode(&steps, DistanceUnit::KM).expect("km steps encode"),
            ),
            doc: Some(WorkoutDoc {
                steps: steps.clone(),
            }),
        }
    }

    /// Mirrors `WeekTrimTest.kt`'s `the user's example on the calendar takes the easy run to 2 mi
    /// and the rest off the long run, to the limit`.
    #[test]
    fn the_users_example_on_the_calendar_takes_the_easy_run_to_2_mi_and_the_rest_off_the_long_run_to_the_limit(
    ) {
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(7.0)),
                ..rule_fixtures::input(Some(example()), rule_fixtures::start())
            },
            false,
        ));

        assert_eq!(Some(SuggestionAction::TrimWeek), card.action);
        assert!(card.writable && card.calendar_workout, "{card:?}");
        assert_eq!(
            Some("Week of 1 Mar: 8.5 mi scheduled, 7.0 mi allowed".to_string()),
            card.title
        );
        // 2.25 to the 2.0 mi floor, then the long run by whole tenths until the week is within 7.0 mi: 6.95 mi.
        assert_eq!(BTreeMap::from([(1, 2.0), (3, 2.7)]), miles_after(&card));
        assert_week(&example(), &card, 6.95);
        assert!(
            card.reason.contains("The 2 changes below take 1.6 mi off, bringing the week to 6.9 mi. Easy runs are cut first, none below 2.0 mi, then the long run, then sessions."),
            "{}",
            card.reason
        );
        assert_eq!(
            vec![
                ("2.3 mi".to_string(), Some("2.0 mi (−0.3 mi)".to_string())),
                ("4.0 mi".to_string(), Some("2.7 mi (−1.3 mi)".to_string())),
            ],
            card.plan_diff
                .iter()
                .map(|l| (l.now.clone(), l.proposed.clone()))
                .collect::<Vec<_>>()
        );
        assert_figures(&card, 7.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `the user's example in a one-week plan, where rule 2 excuses the
    /// long run, is cut as on the calendar`.
    #[test]
    fn the_users_example_in_a_one_week_plan_where_rule_2_excuses_the_long_run_is_cut_as_on_the_calendar(
    ) {
        let suggestions = rules_engine::analyse(&AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(7.0)),
            ..rule_fixtures::input(Some(example()), rule_fixtures::start())
        });
        let card = week_card(&suggestions);

        // Its long run is 47% of the week, one of the plan's two exceptions: the cut need not take it
        // to 35%, only never further over than it is (review COR-W4).
        assert_eq!(BTreeMap::from([(1, 2.0), (3, 2.7)]), miles_after(&card));
        assert!(
            !card.reason.contains("First the long run"),
            "{}",
            card.reason
        );
        assert!(
            suggestions.iter().all(|s| s.rule_id != RuleIds::rule(2)),
            "{suggestions:?}"
        );
        assert_week(&example(), &card, 6.95);
        assert_figures(&card, 7.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `a plan week rule 2 flags has its long run cut to 35 percent of
    /// the limit first, and is flagged by neither rule after`.
    #[test]
    fn a_plan_week_rule_2_flags_has_its_long_run_cut_to_35_percent_of_the_limit_first_and_is_flagged_by_neither_rule_after(
    ) {
        // Three such weeks: rule 2 excuses weeks 1 and 3, the earliest that are not back to back, and
        // flags week 2.
        let plan = examples(3);
        // A recent 4 mi long run, so no week's long run is held for the next one's sake.
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(7.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(8.5)),
                recent_longest_run: Some(rule_fixtures::mi(4.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
        };
        let cards: Vec<Suggestion> = rules_engine::analyse(&athlete)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .collect();

        assert_eq!(3, cards.len());
        let flagged = &cards[1];
        // 35% of 7.0 mi is 2.45 mi: the long run keeps 2.4 mi, which alone brings the week to 6.9 mi.
        assert_eq!(BTreeMap::from([(13, 2.4)]), miles_after(flagged));
        assert!(
            flagged.reason.contains("The change below takes 1.6 mi off, bringing the week to 6.9 mi. First the long run is cut to 35% of the week. After that, easy runs are cut, none below 2.0 mi, then the long run, then sessions."),
            "{}",
            flagged.reason
        );
        assert_eq!(BTreeMap::from([(1, 2.0), (3, 2.7)]), miles_after(&cards[0]));
        assert_eq!(
            BTreeMap::from([(21, 2.0), (23, 2.7)]),
            miles_after(&cards[2])
        );
        // The rule 2 card on week 2's long run is the week card's change, so it is not shown twice.
        assert!(rules_engine::analyse(&athlete)
            .iter()
            .all(|s| s.rule_id != RuleIds::rule(2)),);
        let after = rules_engine::analyse(&AnalysisInput {
            plan: Some(applied(&plan, &cards)),
            ..athlete.clone()
        });
        assert!(
            after
                .iter()
                .all(|s| s.rule_id != RuleIds::rule(1) && s.rule_id != RuleIds::rule(2)),
            "{}",
            after
                .iter()
                .map(|s| s.reason.clone())
                .collect::<Vec<_>>()
                .join(", ")
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `cut runs that round under the limit leave no long-run share
    /// broken, as the long run gives more and the rest comes back`.
    #[test]
    fn cut_runs_that_round_under_the_limit_leave_no_long_run_share_broken_as_the_long_run_gives_more_and_the_rest_comes_back(
    ) {
        // 23.0 mi against 20.0 mi, 4 runs: cutting the easy runs alone would leave the 8 mi long run
        // 40% of the week, so the long run gives up whole tenths too and the easy runs get back what
        // the week then no longer needs to lose, until the week is exactly 20.0 mi and the long run
        // exactly 35% of it (review COR-W1).
        let week = share_week(8.0, &[4.0, 5.0, 6.0]);
        for calendar in [true, false] {
            let athlete = AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(20.0)),
                ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
            };
            let card = week_card(&if calendar {
                rules_engine::analyse_calendar(&athlete, false)
            } else {
                rules_engine::analyse(&athlete)
            });

            assert_eq!(
                BTreeMap::from([(1, 3.5), (2, 4.3), (3, 5.2), (4, 7.0)]),
                miles_after(&card),
                "{calendar}"
            );
            assert!(
                card.reason.contains("Easy runs are cut first, none below 2.0 mi, then the long run, then sessions. The long run is cut alongside them to stay within 35% of the week."),
                "{}",
                card.reason
            );
            assert_week(&week, &card, 20.0);
            let applied_input = AnalysisInput {
                plan: Some(applied(&week, std::slice::from_ref(&card))),
                ..athlete.clone()
            };
            let again = if calendar {
                rules_engine::analyse_calendar(&applied_input, false)
            } else {
                rules_engine::analyse(&applied_input)
            };
            assert!(
                again
                    .iter()
                    .all(|s| s.rule_id != RuleIds::rule(1) && s.rule_id != RuleIds::rule(2)),
                "{calendar} {:?}",
                again.iter().map(|s| s.reason.clone()).collect::<Vec<_>>()
            );
        }
    }

    /// Mirrors `WeekTrimTest.kt`'s `an easy run at or below the floor is left alone, and easy runs
    /// share the cut down to 2 mi, the week on its limit`.
    #[test]
    fn an_easy_run_at_or_below_the_floor_is_left_alone_and_easy_runs_share_the_cut_down_to_2_mi_the_week_on_its_limit(
    ) {
        let week = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        1.5,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    1,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        4.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    4,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    "Run 4",
                ),
                rule_fixtures::workout(
                    5,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(4.0))],
                    "Run 5",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(16.0)),
                ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
            },
            false,
        ));

        // 2.5 mi off 13.0 mi of easy running that can give it: about a fifth of each, in whole tenths.
        assert_eq!(
            BTreeMap::from([(2, 3.2), (3, 4.9), (4, 2.4)]),
            miles_after(&card)
        );
        assert_week(&week, &card, 16.0);
        assert_figures(&card, 16.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `a week with no easy run cuts the long run to 2 mi, then the
    /// sessions, which keep their work and a mile of easy running`.
    #[test]
    fn a_week_with_no_easy_run_cuts_the_long_run_to_2_mi_then_the_sessions_which_keep_their_work_and_a_mile_of_easy_running(
    ) {
        let session = |id: i64, day: i32| {
            let mut warm = wu();
            warm.distance_m = Some(rule_fixtures::mi(1.5));
            let mut cool = cd();
            cool.distance_m = Some(rule_fixtures::mi(1.5));
            rule_fixtures::workout(
                id,
                day,
                vec![
                    StepNode::Leaf(warm),
                    StepNode::Leaf(rule_fixtures::t_rep(2.0)),
                    StepNode::Leaf(cool),
                ],
                &format!("Run {id}"),
            )
        };
        let week = rule_fixtures::plan(
            &[
                session(1, 1),
                session(2, 3),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(5.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(10.0)),
                ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
            },
            false,
        ));

        assert_eq!(
            BTreeMap::from([(1, 4.0), (2, 4.0), (3, 2.0)]),
            miles_after(&card)
        );
        for e in card
            .week_edits
            .iter()
            .filter(|e| e.kind == WorkoutKind::Quality)
        {
            let leaves = week_cards::week_edit_after_leaves(e);
            assert_eq!(
                rule_fixtures::mi(2.0),
                leaves
                    .iter()
                    .find(|l| l.label.as_deref() == Some(step_labels::T))
                    .expect("the session keeps its T step")
                    .distance_m
                    .expect("a distance step")
            );
            let easy: Vec<f64> = leaves
                .iter()
                .filter(|l| {
                    l.intensity == StepIntensity::Warmup || l.intensity == StepIntensity::Cooldown
                })
                .map(|l| l.distance_m.expect("a distance step"))
                .collect();
            assert_eq!(vec![rule_fixtures::mi(1.0), rule_fixtures::mi(1.0)], easy);
        }
        assert_week(&week, &card, 10.0);
        assert_figures(&card, 10.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `when every run is at its floor the card says what is left and
    /// why, and with nothing to cut it is advice alone`.
    #[test]
    fn when_every_run_is_at_its_floor_the_card_says_what_is_left_and_why_and_with_nothing_to_cut_it_is_advice_alone(
    ) {
        let blocked = StepNode::Repeat(RepeatBlock {
            reps: 3,
            steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
        });
        let stuck = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(3, 6, vec![blocked], "Run 3"),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let advice = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(5.0)),
                ..rule_fixtures::input(Some(stuck.clone()), rule_fixtures::start())
            },
            false,
        ));

        assert_eq!(None, advice.action);
        assert!(
            !advice.writable && advice.week_edits.is_empty(),
            "{advice:?}"
        );
        assert!(
            advice.reason.contains("None of its runs can be shortened. Its easy runs are at 2.0 mi or less, and its long runs and sessions have no more easy running to cut. To fix it, drop a run or shorten a session yourself."),
            "{}",
            advice.reason
        );

        // A 3 mi easy run gives its mile and stops at 2 mi; 2.0 mi of the week's 3.0 mi excess is left.
        let partly = rule_fixtures::plan(
            &stuck
                .workouts
                .iter()
                .map(|w| {
                    if w.workout.id == 2 {
                        rule_fixtures::workout(
                            2,
                            2,
                            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                                3.0,
                                step_labels::EASY,
                            ))],
                            "Run 2",
                        )
                    } else {
                        w.workout.clone()
                    }
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(5.0)),
                ..rule_fixtures::input(Some(partly), rule_fixtures::start())
            },
            false,
        ));
        assert_eq!(BTreeMap::from([(2, 2.0)]), miles_after(&card));
        assert!(
            card.reason
                .contains("That still leaves 2.0 mi over. Its easy runs are at 2.0 mi or less"),
            "{}",
            card.reason
        );
        assert_figures(&card, 5.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `a week whose runs are all past or races has nothing left to
    /// cut, and says so`.
    #[test]
    fn a_week_whose_runs_are_all_past_or_races_has_nothing_left_to_cut_and_says_so() {
        let example = example();
        let early = rule_fixtures::plan(
            &example
                .workouts
                .iter()
                .enumerate()
                .map(|(d, w)| {
                    rule_fixtures::workout(
                        w.workout.id,
                        d as i32,
                        w.workout
                            .doc
                            .as_ref()
                            .expect("an example workout has steps")
                            .steps
                            .clone(),
                        &format!("Run {}", w.workout.id),
                    )
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(7.0)),
                ..rule_fixtures::input(Some(early), rule_fixtures::start() + Duration::days(3))
            },
            false,
        ));

        assert!(
            card.reason
                .contains("None of its runs can be shortened. No run is left to cut this week."),
            "{}",
            card.reason
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `in a kilometre plan easy runs stop at 3 km`.
    #[test]
    fn in_a_kilometre_plan_easy_runs_stop_at_3_km() {
        let km = |k: f64, label: &str| {
            LeafStep::new(
                Some(label),
                None,
                Some(k * 1000.0),
                Some(DistanceUnit::KM),
                Some(rule_fixtures::d_bands().e),
                StepIntensity::Active,
            )
        };
        let workouts = vec![
            km_workout(1, 0, vec![StepNode::Leaf(km(3.5, step_labels::EASY))]),
            km_workout(2, 2, vec![StepNode::Leaf(km(5.0, step_labels::EASY))]),
            km_workout(3, 6, vec![StepNode::Leaf(km(10.0, step_labels::LONG))]),
        ];
        let folder = FolderSnapshot {
            id: rule_fixtures::FOLDER_ID,
            name: "Spring".to_string(),
            start_date: Some(rule_fixtures::start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let week = workout_classifier::classify(
            &folder,
            &workouts,
            &rule_fixtures::danjels(),
            None,
            &workout_classifier::labelled_paces(&workouts),
            None,
            false,
            DistanceUnit::KM,
            false,
        );
        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(15000.0),
                ..rule_fixtures::input(Some(week), rule_fixtures::start())
            },
            false,
        ));

        assert_eq!(
            Some("Week of 1 Mar: 18.5 km scheduled, 15.0 km allowed".to_string()),
            card.title
        );
        assert_eq!(
            BTreeMap::from([(1, 3000.0), (2, 3000.0), (3, 9000.0)]),
            card.week_edits
                .iter()
                .map(|e| (e.workout_id, num::kotlin_round(e.volume_after)))
                .collect::<BTreeMap<_, _>>()
        );
        assert!(card.reason.contains("none below 3.0 km"), "{}", card.reason);
        assert_figures(&card, 15.0, "km", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `the week's longest run is never cut so short that a later
    /// week's run, within its per-run limit now, goes past it`.
    #[test]
    fn the_weeks_longest_run_is_never_cut_so_short_that_a_later_weeks_run_within_its_per_run_limit_now_goes_past_it(
    ) {
        // A 7.5 mi recent longest run allows 8.5 mi in week 1, whose 8.5 mi long run allows week 2's
        // 9.0 mi. Week 1's own 8.0 mi easy run is cut too, so it cannot stand in: the week's longest
        // run must keep 8.0 mi (review COR-W3).
        let weeks = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        8.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.5))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    11,
                    7,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 11",
                ),
                rule_fixtures::workout(
                    12,
                    13,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(9.0))],
                    "Run 12",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(12.5)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(40.0)),
                recent_longest_run: Some(rule_fixtures::mi(7.5)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(weeks.clone()), rule_fixtures::start())
        };

        let card = week_card(&rules_engine::analyse(&athlete));

        assert_eq!(BTreeMap::from([(1, 2.5), (3, 8.0)]), miles_after(&card));
        let after = rules_engine::analyse(&AnalysisInput {
            plan: Some(applied(&weeks, std::slice::from_ref(&card))),
            ..athlete.clone()
        });
        assert!(
            after.iter().all(|s| !s.reason.contains("longer than")),
            "{}",
            after
                .iter()
                .map(|s| s.reason.clone())
                .collect::<Vec<_>>()
                .join(", ")
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `when only the length a later week steps up from holds the cut
    /// back, the card says so`.
    #[test]
    fn when_only_the_length_a_later_week_steps_up_from_holds_the_cut_back_the_card_says_so() {
        let weeks = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    11,
                    7,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 11",
                ),
                rule_fixtures::workout(
                    12,
                    13,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(9.0))],
                    "Run 12",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(11.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(40.0)),
                recent_longest_run: Some(rule_fixtures::mi(7.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(weeks), rule_fixtures::start())
        };

        let card = week_card(&rules_engine::analyse(&athlete));

        assert_eq!(BTreeMap::from([(1, 2.0)]), miles_after(&card));
        assert!(
            card.reason.contains("That still leaves 1.0 mi over. Its easy runs are at 2.0 mi or less, and its longest run keeps the length a later week's long run steps up from."),
            "{}",
            card.reason
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `a dismissed week card no longer stands in for the rule 2 card on
    /// the long run it would cut`.
    #[test]
    fn a_dismissed_week_card_no_longer_stands_in_for_the_rule_2_card_on_the_long_run_it_would_cut()
    {
        let plan = examples(3);
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(7.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(8.5)),
                recent_longest_run: Some(rule_fixtures::mi(4.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
        };
        let week2 = rules_engine::analyse(&athlete)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .nth(1)
            .expect("a second week card");

        let after = rules_engine::analyse(&AnalysisInput {
            rejected_fingerprints: BTreeSet::from([week2.fingerprint.clone()]),
            ..athlete.clone()
        });

        // Week 2's share is the problem rule 2 flags whatever rule 1 does: its card comes back (review COR-W5).
        assert!(after.iter().all(|s| s.fingerprint != week2.fingerprint),);
        assert_eq!(
            vec![Some(13)],
            after
                .iter()
                .filter(|s| s.rule_id == RuleIds::rule(2))
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );
        // And on a calendar schedule, rule 2's own card on a long run over its share.
        let week = share_week(10.0, &[4.0, 5.0, 6.0]);
        let calendar = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
        };
        let card = week_card(&rules_engine::analyse_calendar(&calendar, false));
        assert!(rules_engine::analyse_calendar(&calendar, false)
            .iter()
            .all(|s| s.rule_id != RuleIds::rule(2)),);
        let back = rules_engine::analyse_calendar(
            &AnalysisInput {
                rejected_fingerprints: BTreeSet::from([card.fingerprint.clone()]),
                ..calendar.clone()
            },
            false,
        );
        assert_eq!(
            vec![Some(4)],
            back.iter()
                .filter(|s| s.rule_id == RuleIds::rule(2))
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `a plan's checks still report the long-run share a week card
    /// would also fix`.
    #[test]
    fn a_plans_checks_still_report_the_long_run_share_a_week_card_would_also_fix() {
        let plan = examples(3);
        let basis = ProgressionBasis {
            current_volume: Some(rule_fixtures::mi(8.5)),
            recent_longest_run: Some(rule_fixtures::mi(4.0)),
            ..Default::default()
        };

        let checks = rules_engine::plan_checks(
            &plan,
            rule_fixtures::start(),
            5,
            Some(rule_fixtures::mi(7.0)),
            None,
            &basis,
            &PlanIntent::NONE,
        );

        // Rule 2's check reads its own finding, not the consolidated list (review COR-W7).
        let r2 = checks
            .iter()
            .find(|c| c.rule == rule::Rule::R2)
            .expect("rule 2 is checked");
        assert_eq!(
            Some(13),
            r2.finding.as_ref().and_then(|f| f.target_workout_id)
        );
        let r1 = checks
            .iter()
            .find(|c| c.rule == rule::Rule::R1)
            .expect("rule 1 is checked");
        assert!(r1.finding.is_some());
    }

    /// Mirrors `WeekTrimTest.kt`'s `a dismissed week card comes back once any of its changes
    /// differs, and a dismissed single trim never hides it`.
    #[test]
    fn a_dismissed_week_card_comes_back_once_any_of_its_changes_differs_and_a_dismissed_single_trim_never_hides_it(
    ) {
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(
                Some(share_week(8.0, &[4.0, 5.0, 6.0])),
                rule_fixtures::start(),
            )
        };
        let card = week_card(&rules_engine::analyse_calendar(&athlete, false));
        assert!(rules_engine::analyse_calendar(
            &AnalysisInput {
                rejected_fingerprints: BTreeSet::from([card.fingerprint.clone()]),
                ..athlete.clone()
            },
            false
        )
        .iter()
        .all(|s| s.rule_id != RuleIds::rule(1)),);

        // The same week total and limit, but two easy runs share their miles differently: the changes
        // differ, so it is back.
        let moved = share_week(8.0, &[4.5, 4.5, 6.0]);
        let back = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                plan: Some(moved),
                rejected_fingerprints: BTreeSet::from([card.fingerprint.clone()]),
                ..athlete.clone()
            },
            false,
        ));
        assert_ne!(back.fingerprint, card.fingerprint, "{}", back.fingerprint);

        // A trim dismissed before week cards, as one workout's rule 1 card, is keyed by its workout
        // and never matches one.
        let old_trims: Vec<String> = card
            .week_edits
            .iter()
            .map(|e| {
                fingerprint::fingerprint(
                    &RuleIds::rule(1),
                    Some(e.workout_id),
                    &e.after.text,
                    &[
                        kotlin_double_to_string(rule_fixtures::mi(20.0)),
                        "23.0 mi".to_string(),
                    ],
                )
            })
            .collect();
        assert_eq!(
            card,
            week_card(&rules_engine::analyse_calendar(
                &AnalysisInput {
                    rejected_fingerprints: old_trims.into_iter().collect(),
                    ..athlete.clone()
                },
                false
            ))
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `a long run rule 2 flags that can't reach its share says so, and
    /// keeps its rule 2 card`.
    #[test]
    fn a_long_run_rule_2_flags_that_cant_reach_its_share_says_so_and_keeps_its_rule_2_card() {
        // Week 2's long run is mostly a repeat block, which never shrinks: it stops at 3.0 mi, over
        // 35% of the week.
        let blocked = vec![
            StepNode::Leaf(rule_fixtures::long_mi(1.0)),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let plan = rule_fixtures::plan(
            &examples(3)
                .workouts
                .iter()
                .map(|w| {
                    if w.workout.id == 13 {
                        rule_fixtures::workout(13, w.workout.day, blocked.clone(), "Run 13")
                    } else {
                        w.workout.clone()
                    }
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(7.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(8.5)),
                recent_longest_run: Some(rule_fixtures::mi(4.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(plan), rule_fixtures::start())
        };

        let suggestions = rules_engine::analyse(&athlete);
        let card = suggestions
            .iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .nth(1)
            .expect("a second week card");

        assert_eq!(BTreeMap::from([(11, 2.0), (13, 3.0)]), miles_after(card));
        assert!(
            card.reason
                .contains("First the long run is cut toward 35% of the week, but can't get there."),
            "{}",
            card.reason
        );
        // Its rule 2 card still shows: the week card does not fix the share (review RR-2).
        assert!(
            suggestions.iter().any(|s| s.rule_id == RuleIds::rule(2)
                && s.current_value
                    .as_deref()
                    .unwrap_or("")
                    .contains("Sun 14 Mar")),
            "{suggestions:?}"
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `a week rule 2 excuses holds its long run to its share now, and
    /// says so when it cuts it for that`.
    #[test]
    fn a_week_rule_2_excuses_holds_its_long_run_to_its_share_now_and_says_so_when_it_cuts_it_for_that(
    ) {
        // 8 of 20 mi is 40%, the plan's exception: cutting 5 mi of easy running alone would leave it
        // 53% of the week.
        let week = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        let card = week_card(&rules_engine::analyse(&AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(15.0)),
            ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
        }));

        assert_eq!(
            BTreeMap::from([(1, 4.5), (2, 4.5), (3, 6.0)]),
            miles_after(&card)
        );
        assert_week(&week, &card, 15.0);
        assert!(
            card.reason.contains("The long run is cut alongside them to keep its share of the week no larger than now."),
            "{}",
            card.reason
        );
        assert_figures(&card, 15.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `a calendar long run over both its single-run limit and its
    /// share is cut for both first, and the card says so`.
    #[test]
    fn a_calendar_long_run_over_both_its_single_run_limit_and_its_share_is_cut_for_both_first_and_the_card_says_so(
    ) {
        let week = share_week(9.0, &[4.0, 4.0, 4.0]);
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(18.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(30.0)),
                recent_longest_run: Some(rule_fixtures::mi(6.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
        };

        let card = week_card(&rules_engine::analyse_calendar(&athlete, false));

        assert_eq!(
            6.3,
            *miles_after(&card)
                .get(&4)
                .expect("the card cuts the long run")
        );
        assert!(
            card.reason.contains("First the long run is cut to 35% of the week, and runs over the single-run limit are cut to it. After that, easy runs are cut, none below 2.0 mi, then the long run, then sessions."),
            "{}",
            card.reason
        );
        assert_week(&week, &card, 18.0);
    }

    /// Mirrors `WeekTrimTest.kt`'s `a plan week with a run it can't read says so when the rest can't
    /// take the cut`.
    #[test]
    fn a_plan_week_with_a_run_it_cant_read_says_so_when_the_rest_cant_take_the_cut() {
        let unread = PlanWorkout {
            id: 9,
            folder_id: rule_fixtures::FOLDER_ID,
            day: 4,
            name: "Recovery Run".to_string(),
            description: Some("Easy 30 minutes by feel.".to_string()),
            doc: None,
        };
        let stuck = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                unread,
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Repeat(RepeatBlock {
                        reps: 3,
                        steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
                    })],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        let card = week_card(&rules_engine::analyse(&AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(5.0)),
            ..rule_fixtures::input(Some(stuck), rule_fixtures::start())
        }));

        assert!(
            card.reason.contains("None of its runs can be shortened. Its easy runs are at 2.0 mi or less, and its long runs and sessions have no more easy running to cut. 1 run can't be read or edited here."),
            "{}",
            card.reason
        );
    }

    /// Mirrors `WeekTrimTest.kt`'s `on a calendar schedule a step's label decides its zone and its
    /// pace only an unlabelled one's`.
    #[test]
    fn on_a_calendar_schedule_a_steps_label_decides_its_zone_and_its_pace_only_an_unlabelled_ones()
    {
        // An easy run at marathon pace, a session whose T step is at easy pace, one whose unlabelled
        // tempo is at T pace, and a long run: 17 mi against 9 mi.
        let mut easy_at_m = rule_fixtures::easy_mi(4.0, step_labels::EASY);
        easy_at_m.pace = rule_fixtures::d_bands().m;
        let t_at_easy = LeafStep::new(
            Some(step_labels::T),
            None,
            Some(rule_fixtures::mi(2.0)),
            Some(DistanceUnit::MI),
            Some(rule_fixtures::d_bands().e),
            StepIntensity::Interval,
        );
        let tempo = LeafStep::new(
            Some("Tempo"),
            None,
            Some(rule_fixtures::mi(2.0)),
            Some(DistanceUnit::MI),
            rule_fixtures::d_bands().t,
            StepIntensity::Active,
        );
        let mut warm = wu();
        warm.distance_m = Some(rule_fixtures::mi(1.0));
        let mut cool = cd();
        cool.distance_m = Some(rule_fixtures::mi(1.0));
        let workouts = vec![
            rule_fixtures::workout(1, 0, vec![StepNode::Leaf(easy_at_m)], "Run 1"),
            rule_fixtures::workout(
                2,
                2,
                vec![
                    StepNode::Leaf(warm.clone()),
                    StepNode::Leaf(t_at_easy),
                    StepNode::Leaf(cool.clone()),
                ],
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                4,
                vec![
                    StepNode::Leaf(warm),
                    StepNode::Leaf(tempo),
                    StepNode::Leaf(cool),
                ],
                "Run 3",
            ),
            rule_fixtures::workout(
                4,
                6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(5.0))],
                "Run 4",
            ),
        ];
        let folder = FolderSnapshot {
            id: rule_fixtures::FOLDER_ID,
            name: "Spring".to_string(),
            start_date: Some(rule_fixtures::start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let week = workout_classifier::classify_calendar(
            &folder,
            &workouts,
            &rule_fixtures::danjels(),
            Some(&rule_fixtures::d_bands()),
            DistanceUnit::MI,
            &BTreeSet::new(),
        );

        let card = week_card(&rules_engine::analyse_calendar(
            &AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(9.0)),
                ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
            },
            false,
        ));

        // The easy run is easy by its label at any pace, so it is trimmed as one; both sessions keep
        // their 2 mi of work and a mile of warm-up and cool-down, by its label in one and its pace in
        // the other (review RR-1).
        assert_eq!(
            WorkoutKind::Easy,
            week.workouts
                .iter()
                .find(|w| w.workout.id == 1)
                .expect("the plan holds the easy run")
                .kind
        );
        assert_eq!(
            BTreeMap::from([(1, 2.0), (2, 3.0), (3, 3.0), (4, 2.0)]),
            miles_after(&card)
        );
        for (id, label) in [(2i64, step_labels::T), (3i64, "Tempo")] {
            let edit = card
                .week_edits
                .iter()
                .find(|e| e.workout_id == id)
                .expect("the card edits the session");
            assert_eq!(
                rule_fixtures::mi(2.0),
                week_cards::week_edit_after_leaves(edit)
                    .iter()
                    .find(|l| l.label.as_deref() == Some(label))
                    .expect("the edit's leaves hold the step")
                    .distance_m
                    .expect("a distance step")
            );
        }
    }

    /// Mirrors `WeekTrimTest.kt`'s `a calendar long run that can't reach its share says so, keeps
    /// its rule 2 card, and no second rule 1 card edits it`.
    #[test]
    fn a_calendar_long_run_that_cant_reach_its_share_says_so_keeps_its_rule_2_card_and_no_second_rule_1_card_edits_it(
    ) {
        // The long run is mostly a 7 mi repeat block: cut to its 7 mi single-run limit, it can't get
        // to 35% of the week.
        let long = vec![
            StepNode::Leaf(rule_fixtures::long_mi(1.5)),
            StepNode::Repeat(RepeatBlock {
                reps: 7,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let mut workouts: Vec<PlanWorkout> = [4.0, 4.0, 4.0]
            .iter()
            .enumerate()
            .map(|(i, m)| {
                let id = i as i64 + 1;
                rule_fixtures::workout(
                    id,
                    2 * i as i32,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        *m,
                        step_labels::EASY,
                    ))],
                    &format!("Run {id}"),
                )
            })
            .collect();
        workouts.push(rule_fixtures::workout(4, 6, long, "Run 4"));
        let week = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);
        let athlete = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(18.0)),
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(30.0)),
                recent_longest_run: Some(rule_fixtures::mi(6.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(week), rule_fixtures::start())
        };

        let suggestions = rules_engine::analyse_calendar(&athlete, false);
        let card = week_card(&suggestions);

        assert_eq!(
            BTreeMap::from([(1, 3.6), (2, 3.7), (3, 3.7), (4, 7.0)]),
            miles_after(&card)
        );
        assert!(
            card.reason
                .contains("The long run can't be cut far enough to stay within 35% of the week."),
            "{}",
            card.reason
        );
        // Rule 2's card on it still shows; rule 1's own per-run cut of it does not, as the week card
        // already makes it (RR2-2).
        assert!(
            suggestions.iter().any(|s| s.rule_id == RuleIds::rule(2)),
            "{}",
            suggestions
                .iter()
                .map(|s| s.reason.clone())
                .collect::<Vec<_>>()
                .join(", ")
        );
        assert_eq!(
            vec![card.clone()],
            suggestions
                .iter()
                .filter(|s| s.rule_id == RuleIds::rule(1))
                .cloned()
                .collect::<Vec<_>>()
        );
        assert_figures(&card, 18.0, "mi", true);
    }

    /// Mirrors `WeekTrimTest.kt`'s `runs written in time, whose shown cuts round down, never leave
    /// the week shown above its limit`.
    #[test]
    fn runs_written_in_time_whose_shown_cuts_round_down_never_leave_the_week_shown_above_its_limit()
    {
        // 40 min easy runs at 9:00/mi are 4.44 mi each, shown 4.4; each cut keeps whole tenths of
        // easy running, so a row's shown cut can be under its real one. Over a range of long runs and
        // limits the week is never shown above its limit (review RR2-1).
        let nine = PaceBand::new(540.0, 540.0);
        let timed = LeafStep::new(
            Some(step_labels::EASY),
            Some(40 * 60),
            None,
            None,
            Some(nine),
            StepIntensity::Active,
        );
        for tenths in 50..=90 {
            let mut workouts: Vec<PlanWorkout> = (0..=2i32)
                .map(|i| {
                    let id = i as i64 + 1;
                    rule_fixtures::workout(
                        id,
                        2 * i,
                        vec![StepNode::Leaf(timed.clone())],
                        &format!("Run {id}"),
                    )
                })
                .collect();
            workouts.push(rule_fixtures::workout(
                5,
                6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(tenths as f64 / 10.0))],
                "Run 5",
            ));
            let week = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);
            for over in [1.0, 2.0, 3.0] {
                let allowed =
                    num::kotlin_round(week.week_volume(0) / rule_fixtures::mi(1.0) * 10.0) / 10.0
                        - over;
                let card = week_card(&rules_engine::analyse_calendar(
                    &AnalysisInput {
                        volume_ceiling: Some(rule_fixtures::mi(allowed)),
                        ..rule_fixtures::input(Some(week.clone()), rule_fixtures::start())
                    },
                    false,
                ));
                // A long run cut to its share may take the week further under; never over.
                assert_figures(&card, allowed, "mi", false);
            }
        }
    }
}
