//! How rule 1 spreads an over-limit week's excess over its runs — rules/WeekSpread.kt.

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
    pub fn new(must_cut: &'a dyn Fn(&ClassifiedWorkout) -> f64, chain_need: f64) -> SpreadLimits<'a> {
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
            VolumeUnit::DistanceM => method
                .easy_run_minimum()
                .max(if unit == DistanceUnit::KM {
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
        shortened(self.plan, &self.run, &self.steps, self.easy - k as f64 * self.unit)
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
        self.week.iter().map(|w| self.volume_of(w)).sum()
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
                .sum::<f64>()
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
        let order = [
            WorkoutKind::Easy,
            WorkoutKind::Long,
            WorkoutKind::Quality,
        ];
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
                    .then_with(|| {
                        self.lanes[b]
                            .volume()
                            .total_cmp(&self.lanes[a].volume())
                    })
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
                let Some(up) = self.lanes[li].up() else { continue };
                let was = self.lanes[li].state;
                let ok = self.share_ok();
                let over = self.over_share();
                self.lanes[li].state = up;
                let fits = !self.over()
                    && self.lanes[li].volume()
                        <= self.lanes[li].run.volume
                            - (self.limits.must_cut)(&self.lanes[li].run)
                            + VOLUME_EPSILON
                    && (self.share_ok()
                        || (!ok && self.over_share() <= over + VOLUME_EPSILON));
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