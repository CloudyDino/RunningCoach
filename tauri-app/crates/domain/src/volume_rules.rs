//! §6 rules 1 (weekly volume ceiling and progression), 2 (long-run share) and 5 (peak before the taper) and
//! rule 9 (the single-run spike guard) — rules/VolumeRules.kt.
//!
//! Kotlin's `VolumeRules` is an `object` with two overloaded `rule1`/`spikeRules` entry points; the port keeps
//! the public names (`rule1`, `calendar_rule1`, `spike_rules`, `week_limits`, `per_run_cuts`, `rule2`,
//! `calendar_rule2`, `rule5`) and names the private overloads `rule1_with`/`spike_rules_with`. Kotlin's
//! private `Rise`/`RiseCap`/`Bound`/`PerRunChain`/`SpikeViolation`/`SpikeWeekEdits`/`SpikeWeekDrafts`/
//! `LongRunLimit`/`WeekTrims` classes are module-private structs here.

use crate::num::KotlinSum;
use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::calendar_math;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::{DAYS_PER_WEEK, SECONDS_PER_MINUTE};
use crate::daniels_bands;
use crate::daniels_plan_builder;
use crate::date_format;
use crate::decimal_format::{format_decimal, kotlin_double_to_string};
use crate::english_date_format;
use crate::hard_days::WorkoutKind;
use crate::plan_intent::PlanIntent;
use crate::plan_levels;
use crate::progression_rule::{self, ProgressionBasis};
use crate::rule;
use crate::rule_draft::{self, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::rules_engine;
use crate::run_spike_guard::{self, RunVolume};
use crate::suggestion_action::SuggestionAction;
use crate::time_format;
use crate::training_method::{MethodId, TrainingMethod};
use crate::volume_format;
use crate::volume_math::VOLUME_EPSILON;
use crate::week_levels::WeekLevels;
use crate::week_spread::{self, FirstCut, SpreadLimits, WeekCut, WeekSpreads};
use crate::workout_classifier;
use crate::workout_model::{DistanceUnit, StepNode, VolumeUnit, Zone};

const LONG_RUN_GROUP: &str = "long-run share";

const PROGRESSION_CITATION: &str =
    "Daniels' Running Formula ch. 13 (raise weekly mileage by about a mile per weekly run, after holding each level)";

const PER_RUN_CITATION: &str =
    "App default (no book source): no run beyond the longest recent or earlier plan run plus one step";

const SPIKE_CITATION: &str =
    "Brandt Frandsen et al., BJSM 2025;59(17):1203–1210, PMID 40623829; 1.3× is the user's chosen limit";

// Rule 1's problems by the limit broken (user feedback 2026-12-05): a week's volume over the ceiling, its rise,
// both, or a run past the per-run limit.
const ABOVE_CEILING: &str = "Weekly volume above the ceiling";
const ABOVE_RISE: &str = "Weekly volume above the safe build rate";
const ABOVE_BOTH: &str = "Weekly volume above the ceiling and the safe build rate";
pub const RUN_ABOVE_RISE: &str = "Run above the safe build rate";
const RUN_SPIKE: &str = "Run over 1.3× the past 30 days' longest";

const PEAK_CITATION: &str = "Daniels' Running Formula ch. 13 (peak, then cut volume each week and keep the \
    intensity); Pfitzinger, Faster Road Racing ch. 6 and Advanced Marathoning ch. 6 (a taper as long as the race \
    distance needs)";

/// Calendar weeks of fewer runs than this are not held to the long-run share: in a week of 3 runs the long run
/// is a third of it even when every run is equal, so the share would flag a sound week. App default (no book
/// source).
pub const CALENDAR_SHARE_MIN_RUNS: i32 = 4;

/// The §6 volume rules.
pub struct VolumeRules;

/// The build-rise cap on a week: its `limit`, and what it rises `from`, the week before or (`from_level`) its
/// level.
#[derive(Debug, Clone, Copy)]
struct RiseCap {
    limit: f64,
    from: f64,
    from_level: bool,
}

/// The most a week may hold by the progression rule, `limit`, and how it is reached, for its reason text: the
/// `level` a full week may reach after `from`, scaled to a part week's `runs` (None for a full week), plus its
/// `races`.
#[derive(Debug, Clone, Copy)]
struct Rise {
    limit: f64,
    from: f64,
    level: f64,
    runs: Option<i32>,
    races: f64,
    cap: Option<RiseCap>,
}

/// What rule 1 holds a week to, for its reason text: `text` names the limit, `why` explains it when it needs
/// it.
#[derive(Debug, Clone)]
struct Bound {
    text: String,
    citation: String,
    why: Option<String>,
}

/// `per_run_chain`'s result: the `baseline`, each week's `limits` and `longest` run counted, and the runs
/// `over` it.
struct PerRunChain {
    baseline: Option<f64>,
    limits: Vec<Option<f64>>,
    longest: Vec<Option<f64>>,
    over: Vec<(ClassifiedWorkout, f64)>,
}

/// How rule 1 spreads an over-limit week's cut on calendar workouts or a plan: what a run `must_cut` lose, the
/// length a week's longest run must keep for later weeks (`chain_need`), and, on a plan, the weeks rule 2
/// flags (`judged`).
struct WeekTrims<'a> {
    calendar: bool,
    must_cut: Box<dyn Fn(&ClassifiedWorkout) -> f64 + 'a>,
    chain_need: Box<dyn Fn(i32) -> f64 + 'a>,
    judged: BTreeSet<i32>,
}

/// A run the spike guard judges over its limit.
#[derive(Debug, Clone)]
struct SpikeViolation {
    run: ClassifiedWorkout,
    reference: f64,
    spike_limit: f64,
    limit: f64,
}

/// A week's rule 9 edits and the runs over the guard its card cuts.
struct SpikeWeekEdits {
    edits: Vec<WeekCut>,
    addressed: Vec<i64>,
}

/// A week's rule 9 drafts, the edits its card makes and the runs over the guard it cuts.
struct SpikeWeekDrafts {
    drafts: Vec<RuleDraft>,
    edits: Vec<WeekCut>,
    addressed: Vec<i64>,
}

/// How long a long run may be in its week, and how the long run is over it, for rule 2's reason.
struct LongRunLimit {
    target: f64,
    over: String,
}

impl VolumeRules {
    /// Rule 1: each week ending today or later is held to the effective ceiling, less any race longer than the
    /// basis's current week, and to the volume the progression rule allows it, races left out, with rounding
    /// tolerance of slack on both. Over that limit, the easy runs from today share the cut in proportion to
    /// their size, none below the method's shortest easy run; long runs, sessions and races are untouched. One
    /// draft per changed run, plus one advisory naming what the floor leaves over. Then one advisory per run
    /// from today longer than the per-run limit, which is never cut automatically. A week the plan's intent
    /// exempts is held to no rise, and a Post-race plan, whose volume its recovery sets, to nothing; a move
    /// (down-weeks-exempt false) holds a down week and the week after it to their levels too. A plan whose
    /// intent stores its week levels is held to them.
    pub fn rule1(input: &AnalysisInput) -> Vec<RuleDraft> {
        Self::rule1_with(input, true)
    }

    /// Rule 1's weekly cuts on a calendar schedule, whose runs past the per-run limit [`per_run_cuts`]
    /// shortens instead.
    pub fn calendar_rule1(input: &AnalysisInput) -> Vec<RuleDraft> {
        Self::rule1_with(input, false)
    }

    /// [`rule1`](Self::rule1), with its per-run advisories when `per_run`.
    fn rule1_with(input: &AnalysisInput, per_run: bool) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let basis = input.plan_basis.as_ref().unwrap_or(&input.athlete_basis);
        // A Post-race plan's recovery sets its volume, so rule 1 holds it to nothing; the spike guard still
        // holds its runs.
        if input.plan_intent.plan_type == crate::plan_type::PlanType::PostRace {
            return if per_run {
                Self::spike_rules_with(
                    input,
                    plan,
                    basis,
                    &PerRunChain {
                        baseline: None,
                        limits: Vec::new(),
                        longest: Vec::new(),
                        over: Vec::new(),
                    },
                    false,
                )
            } else {
                Vec::new()
            };
        }
        let Some(start) = plan.folder.start_date else {
            return Vec::new();
        };
        let step = progression_rule::per_session_step(
            plan.method.volume_unit(),
            plan.paces.get(&Zone::E).map(|b| b.fast_sec_per_mi),
        );
        let rises = rises(input, plan, start, step);
        let chain = per_run_chain(input, plan, basis, step);
        // On a calendar schedule a run over the per-run limit is cut to it, so a week's card cuts it at least
        // that far.
        let per_run_limits: BTreeMap<i64, f64> = if per_run {
            BTreeMap::new()
        } else {
            chain
                .over
                .iter()
                .map(|(run, limit)| (run.workout.id, *limit))
                .collect()
        };
        let judged = if per_run {
            workout_classifier::judged_long_run_weeks(plan, &input.plan_intent)
                .into_iter()
                .collect()
        } else {
            BTreeSet::new()
        };
        let trims = WeekTrims {
            calendar: !per_run,
            must_cut: Box::new(|run| {
                per_run_limits
                    .get(&run.workout.id)
                    .map(|limit| run.volume - limit)
                    .unwrap_or(0.0)
            }),
            chain_need: Box::new(|i| chain_need(input, plan, &chain, i, step)),
            judged,
        };
        let mut cuts = Vec::new();
        for i in 0..plan.week_count() {
            if input.judges_week(i) {
                cuts.extend(week_cuts(
                    input,
                    plan,
                    week_start(start, i),
                    i,
                    rises.get(i as usize).copied().flatten(),
                    basis.current_volume,
                    &trims,
                ));
            }
        }
        if per_run {
            let mut result = cuts;
            result.extend(
                chain
                    .over
                    .iter()
                    .map(|(run, limit)| per_run_advisory(plan, run, *limit, None)),
            );
            result.extend(Self::spike_rules_with(input, plan, basis, &chain, false));
            result
        } else {
            cuts
        }
    }

    /// Rule 9, the single-run spike guard, on a calendar schedule's runs; a plan's take it with
    /// [`rule1`](Self::rule1): each run from today over 1.3 times the longest run of the 30 days before it, read
    /// from the runs the basis recorded, the athlete's activities and the schedule's runs from today on, by
    /// date. A week's easy and long runs over it get one card that trims each to its limit, the stricter of
    /// that and rule 1's per-run limit, and moves what fits to the week's other easy runs within their own
    /// limits; a session, a race, or a run that cannot be rewritten gets advice only.
    pub fn spike_rules(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let basis = input.plan_basis.as_ref().unwrap_or(&input.athlete_basis);
        let step = progression_rule::per_session_step(
            plan.method.volume_unit(),
            plan.paces.get(&Zone::E).map(|b| b.fast_sec_per_mi),
        );
        Self::spike_rules_with(
            input,
            plan,
            basis,
            &per_run_chain(input, plan, basis, step),
            true,
        )
    }

    /// Rule 9's drafts for `plan`, week by week from today. Each run is judged after the runs before it as the
    /// cards that write whole cuts; within a week, the card is first built with every easy or long run over the
    /// guard cut, and while it would leave a run uncut that this assumed cut, the week is judged again assuming
    /// only the cuts it does make. That set only shrinks, so the week settles.
    fn spike_rules_with(
        input: &AnalysisInput,
        plan: &AnalysedPlan,
        basis: &ProgressionBasis,
        chain: &PerRunChain,
        calendar: bool,
    ) -> Vec<RuleDraft> {
        let before = spike_history(input, plan, basis);
        let mut history = before.clone();
        // Each run a card that writes whole cuts, at its length once cut.
        let mut trimmed: BTreeMap<i64, f64> = BTreeMap::new();
        let mut result = Vec::new();
        // Weeks in first-appearance (date) order, as Kotlin's `groupBy` on the date-sorted runs reads.
        let mut weeks: Vec<(NaiveDate, Vec<ClassifiedWorkout>)> = Vec::new();
        let mut sorted: Vec<&ClassifiedWorkout> = plan
            .workouts
            .iter()
            .filter(|it| it.date >= input.today)
            .collect();
        sorted.sort_by_key(|it| it.date);
        for run in sorted {
            let monday = calendar_math::monday_on_or_before(run.date);
            match weeks.iter_mut().find(|(m, _)| *m == monday) {
                Some((_, runs)) => runs.push(run.clone()),
                None => weeks.push((monday, vec![run.clone()])),
            }
        }
        for (monday, runs) in weeks {
            // None: every easy or long run over the guard assumed cut.
            let mut assumed: Option<BTreeSet<i64>> = None;
            loop {
                let (violations, cuts) =
                    spike_week(input, plan, chain, &history, &runs, assumed.as_ref());
                let drafts = if violations.is_empty() {
                    None
                } else {
                    Some(spike_suggestions(
                        input,
                        plan,
                        chain,
                        &before,
                        &trimmed,
                        monday,
                        &violations,
                    ))
                };
                let made: Vec<WeekCut> = match &drafts {
                    Some(d) if writes_whole(input, plan, &d.edits, calendar) => d
                        .edits
                        .iter()
                        .filter(|it| d.addressed.contains(&it.run.workout.id))
                        .cloned()
                        .collect(),
                    _ => Vec::new(),
                };
                if cuts
                    .keys()
                    .all(|id| made.iter().any(|it| it.run.workout.id == *id))
                {
                    if let Some(d) = drafts {
                        result.extend(d.drafts);
                    }
                    for it in &made {
                        trimmed.insert(it.run.workout.id, it.run.volume - it.cut);
                    }
                    break;
                }
                assumed = Some(
                    cuts.keys()
                        .filter(|id| made.iter().any(|it| it.run.workout.id == **id))
                        .copied()
                        .collect(),
                );
            }
            // A planned run before today is what the athlete ran, which their activities already hold, or a run
            // missed.
            history.extend(
                runs.iter()
                    .map(|it| RunVolume {
                        date: it.date,
                        volume: *trimmed.get(&it.workout.id).unwrap_or(&it.volume),
                    })
                    .filter(|it| it.volume > VOLUME_EPSILON),
            );
        }
        result
    }

    /// The volume rule 1 holds each of `input`'s plan weeks ending today or later to, by its Monday: the lower
    /// of its ceiling, races longer than the current week added, and the progression rule's allowance; a week
    /// that rule 1 holds to neither, a Post-race plan's weeks included, to its own planned volume. Loose
    /// calendar workouts beside the plan are held to these, so their checks judge only the load they add.
    pub fn week_limits(input: &AnalysisInput) -> BTreeMap<NaiveDate, f64> {
        let Some(plan) = input.plan.as_ref() else {
            return BTreeMap::new();
        };
        let Some(start) = plan.folder.start_date else {
            return BTreeMap::new();
        };
        let step = progression_rule::per_session_step(
            plan.method.volume_unit(),
            plan.paces.get(&Zone::E).map(|b| b.fast_sec_per_mi),
        );
        let current_volume = input
            .plan_basis
            .as_ref()
            .unwrap_or(&input.athlete_basis)
            .current_volume;
        let post_race = input.plan_intent.plan_type == crate::plan_type::PlanType::PostRace;
        let rises = if post_race {
            vec![None; plan.week_count() as usize]
        } else {
            rises(input, plan, start, step)
        };
        let mut result = BTreeMap::new();
        for i in 0..plan.week_count() {
            let monday = week_start(start, i);
            if monday + Duration::days(DAYS_PER_WEEK - 1) < input.today {
                continue;
            }
            let ceiling = input
                .volume_ceiling
                .filter(|_| !post_race)
                .map(|c| c + left_out_races(plan, i, current_volume));
            let limit = [
                ceiling,
                rises.get(i as usize).copied().flatten().map(|r| r.limit),
            ]
            .into_iter()
            .flatten()
            .min_by(|a, b| a.partial_cmp(b).expect("finite"))
            .unwrap_or_else(|| plan.week_volume(i));
            result.insert(monday, limit);
        }
        result
    }

    /// Rule 1's per-run check on a calendar schedule: each run from today longer than the per-run limit is
    /// shortened to it, its easy running cut as rule 2 cuts a long run, or, when that cannot take enough off, or
    /// the run is one the rules never edit, gets rule 1's advisory. A plan's runs are never cut so: the
    /// generator builds its long runs up to the limit over weeks.
    pub fn per_run_cuts(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let step = progression_rule::per_session_step(
            plan.method.volume_unit(),
            plan.paces.get(&Zone::E).map(|b| b.fast_sec_per_mi),
        );
        let basis = input.plan_basis.as_ref().unwrap_or(&input.athlete_basis);
        let method = &plan.method;
        let distance_unit = plan.distance_unit;
        per_run_chain(input, plan, basis, step)
            .over
            .iter()
            .map(|(run, limit)| {
                let run_steps = run.workout.doc.as_ref();
                let needed = run.volume - limit;
                let steps = run_steps.and_then(|steps| {
                    if input.fixed_workout_ids.contains(&run.workout.id)
                        || needed > rule_draft::easy_volume(plan, &steps.steps) + VOLUME_EPSILON
                    {
                        None
                    } else {
                        rule_draft::shortened(plan, run, &steps.steps, needed)
                    }
                });
                match (run_steps, steps) {
                    (None, _) | (_, None) => per_run_advisory(plan, run, *limit, Some(run)),
                    (Some(_), Some(steps)) => {
                        let mut draft = RuleDraft::new(
                            &RuleIds::rule(1),
                            &format!(
                                "{} on {} is {}, longer than the {} a single run may be. That limit is your \
                                 longest recent run plus one step. Shorten it to {}.",
                                run.workout.name,
                                date_format::format_short_date(run.date),
                                volume_format::format_volume(method, run.volume, distance_unit),
                                volume_format::format_volume(method, *limit, distance_unit),
                                volume_format::format_volume(
                                    method,
                                    rule_draft::running_volume(plan, run, &steps),
                                    distance_unit,
                                ),
                            ),
                            PER_RUN_CITATION,
                            Some(run.clone()),
                            Some(steps.clone()),
                            None,
                            None,
                            None,
                            vec![
                                volume_format::format_volume(method, run.volume, distance_unit),
                                volume_format::format_volume(method, *limit, distance_unit),
                            ],
                        );
                        draft.change = Some(rule::ProposedChange::Shorten);
                        draft.problem = Some(RUN_ABOVE_RISE.to_string());
                        draft
                    }
                }
            })
            .collect()
    }

    /// Rule 2: each week [`judged_long_run_weeks`](workout_classifier) flags has its long runs from today
    /// shortened to the method's share of the rest of the week, `cap × rest / (1 − cap)`. A week holding a day
    /// of an away stretch the plan's intent records, or of its return window, is not judged, a run the intent
    /// caps counts as a run fewer, and no week is judged in a plan whose type has no long runs.
    pub fn rule2(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        if !input.plan_intent.plan_type.has_long_runs() {
            return Vec::new();
        }
        long_run_cuts(
            input,
            plan,
            &workout_classifier::judged_long_run_weeks(plan, &input.plan_intent),
            true,
        )
    }

    /// Rule 2 on a calendar schedule: every whole week of at least [`CALENDAR_SHARE_MIN_RUNS`] runs with a long
    /// run over the method's share is judged, with none of a plan's non-consecutive exceptions, which suit a
    /// plan's build and no list of workouts; a long run the rules never edit is left to its own plan's rules.
    pub fn calendar_rule2(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let weeks: Vec<i32> =
            workout_classifier::long_run_share_violations(plan, &PlanIntent::NONE)
                .into_iter()
                .filter(|i| {
                    input.judges_week(*i)
                        && plan
                            .week(*i)
                            .iter()
                            .filter(|it| it.kind != WorkoutKind::Race)
                            .count() as i32
                            >= CALENDAR_SHARE_MIN_RUNS
                })
                .collect();
        long_run_cuts(input, plan, &weeks, false)
    }

    /// Rule 5 (Daniels, with a race date): one advisory when a week out-builds the peak week, the plan's
    /// intent's weeks before race week, or a later week fails to drop below the one before it; a week merely
    /// equal to the peak is fine. Race week is judged by its training, the race left out, and another race only
    /// when longer than the current week of the plan's basis, as the generator judges them. A week the plan's
    /// intent exempts is neither compared nor compared against, and a plan without a race, even one holding a
    /// workout named a race, has no peak to judge.
    pub fn rule5(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        if !input.plan_intent.plan_type.has_race() {
            return Vec::new();
        }
        let Some(race_date) = input.race_date else {
            return Vec::new();
        };
        let Some(start) = plan.folder.start_date else {
            return Vec::new();
        };
        if !rule::Rule::R5.applies_to(plan.method.id()) {
            return Vec::new();
        }
        let race_week = calendar_math::week_index_from(start, race_date);
        let weeks_out = input.plan_intent.peak_weeks_before_race();
        let peak = race_week - weeks_out;
        let last = race_week.min(plan.week_count() - 1);
        if peak < 0 || peak > last {
            return Vec::new();
        }
        let current_volume = input
            .plan_basis
            .as_ref()
            .unwrap_or(&input.athlete_basis)
            .current_volume;
        let volumes: Vec<f64> = (0..=last)
            .map(|i| {
                let races: Vec<(f64, bool)> = plan
                    .week(i)
                    .iter()
                    .filter(|it| it.kind == WorkoutKind::Race)
                    .map(|it| (it.volume, it.date == race_date))
                    .collect();
                daniels_plan_builder::shape_volume(plan.week_volume(i), &races, current_volume)
            })
            .collect();
        // A week the spike guard held under its build after time away is left out of the peak's shape too, as
        // the generator left it out (rule 1 still holds it to its rise).
        let mut exempt = exempt_weeks(input, plan, start);
        exempt.extend(input.plan_intent.guard_held_weeks.iter().copied());
        let breaks =
            daniels_plan_builder::peak_shape_breaks(&volumes, peak, &exempt, VOLUME_EPSILON);
        if breaks.holds() {
            return Vec::new();
        }
        let method = &plan.method;
        let distance_unit = plan.distance_unit;
        let week = |i: i32| {
            format!(
                "week of {} ({})",
                date_format::format_short_date(week_start(start, i)),
                volume_format::format_volume(method, volumes[i as usize], distance_unit),
            )
        };
        let mut problems: Vec<String> = breaks
            .above
            .iter()
            .map(|it| format!("{} is above the peak", week(*it)))
            .collect();
        problems.extend(
            breaks
                .flat
                .iter()
                .map(|it| format!("{} does not drop below the week before", week(*it))),
        );
        // Kotlin's `volumes.indices.maxBy { volumes[it] }`: the first maximum.
        let mut highest = 0usize;
        for (idx, v) in volumes.iter().enumerate() {
            if *v > volumes[highest] {
                highest = idx;
            }
        }
        let highest = highest as i32;
        vec![RuleDraft::new(
            &RuleIds::rule(5),
            &format!(
                "Volume should peak in the week of {}, {} before race week, then fall every week: {}.",
                date_format::format_short_date(week_start(start, peak)),
                time_format::count_of(weeks_out as i64, "week"),
                problems.join("; "),
            ),
            PEAK_CITATION,
            None,
            None,
            Some(&format!(
                "peak {} in the week of {}",
                volume_format::format_volume(method, volumes[highest as usize], distance_unit),
                date_format::format_short_date(week_start(start, highest)),
            )),
            Some(&format!(
                "peak in the week of {}, then lower every week to the race",
                date_format::format_short_date(week_start(start, peak)),
            )),
            None,
            volumes
                .iter()
                .map(|it| volume_format::format_volume(method, *it, distance_unit))
                .collect(),
        )]
    }
}

/// The week of `runs`' violations of the guard after `history` and the week's runs before each, those
/// `assumed` cut (None: every one that can be) counted at their cut length, with those lengths.
fn spike_week(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    chain: &PerRunChain,
    history: &[RunVolume],
    runs: &[ClassifiedWorkout],
    assumed: Option<&BTreeSet<i64>>,
) -> (Vec<SpikeViolation>, BTreeMap<i64, f64>) {
    let mut seen = history.to_vec();
    let mut violations = Vec::new();
    let mut cuts: BTreeMap<i64, f64> = BTreeMap::new();
    for run in runs {
        let spike_limit = run_spike_guard::limit(run.date, &seen);
        if let Some(spike_limit) = spike_limit {
            if run.volume > spike_limit + VOLUME_EPSILON {
                let step_limit = usize::try_from(run.week_index)
                    .ok()
                    .and_then(|u| chain.limits.get(u).copied().flatten());
                let limit = spike_limit.min(step_limit.unwrap_or(f64::INFINITY));
                violations.push(SpikeViolation {
                    run: run.clone(),
                    reference: spike_limit / run_spike_guard::LIMIT,
                    spike_limit,
                    limit,
                });
                if assumed.is_none() || assumed.unwrap().contains(&run.workout.id) {
                    if let Some(v) = trimmed_volume(input, plan, run, limit) {
                        cuts.insert(run.workout.id, v);
                    }
                }
            }
        }
        let volume = *cuts.get(&run.workout.id).unwrap_or(&run.volume);
        if volume > VOLUME_EPSILON {
            seen.push(RunVolume {
                date: run.date,
                volume,
            });
        }
    }
    (violations, cuts)
}

/// Whether a rule 9 card of `edits` can be written whole, as the week card is offered: every edit's text
/// rewritten exactly and, on a plan, its method known and its workouts labelled.
fn writes_whole(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    edits: &[WeekCut],
    calendar: bool,
) -> bool {
    !edits.is_empty()
        && (calendar || (input.method_known && input.fully_labelled))
        && edits.iter().all(|it| {
            rules_engine::edited_workout(&it.run, &it.steps, &plan.method, plan.distance_unit)
                .written
                .is_some()
        })
}

/// `run`, an easy or long run whose text RunningCoach can rewrite, cut to `limit` as a rule 9 card cuts it;
/// None when its easy running cannot take the cut, or it is a run the card only advises on.
fn trimmed_volume(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    run: &ClassifiedWorkout,
    limit: f64,
) -> Option<f64> {
    let steps = run.workout.doc.as_ref()?;
    if !SHORTENED_KINDS.contains(&run.kind) || input.fixed_workout_ids.contains(&run.workout.id) {
        return None;
    }
    let reduction = run.volume - limit;
    if reduction > rule_draft::easy_volume(plan, &steps.steps) + VOLUME_EPSILON {
        return None;
    }
    let shortened = rule_draft::shortened(plan, run, &steps.steps, reduction)?;
    let v = rule_draft::workout_volume(plan, run, &shortened);
    (v <= limit + VOLUME_EPSILON).then_some(v)
}

/// Each week's `Rise` of `plan`, starting `start`: from its stored levels, else walked from the basis. A week
/// the plan's intent exempts, or one the analysis does not judge, rises nowhere.
fn rises(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    start: NaiveDate,
    step: f64,
) -> Vec<Option<Rise>> {
    let intent = &input.plan_intent;
    let plan_basis = input.plan_basis.as_ref();
    // A user's move is held to the levels in a down week and the week after it too.
    let held = if input.down_weeks_exempt {
        exempt_weeks(input, plan, start)
    } else {
        intent.held_week_indexes(start, plan.requested_start_date)
    };
    // A calendar week the schedule only partly covers neither is judged nor sets the level later weeks rise from.
    let mut exempt = held.clone();
    exempt.extend((0..plan.week_count()).filter(|i| !input.judges_week(*i)));
    let levels = plan_levels::plan_levels(plan, intent, plan_basis, input.runs_per_week);
    let away = intent.held_week_indexes(start, plan.requested_start_date);
    match levels {
        Some(levels) => planned_rises(input, plan, &levels, &exempt, &away),
        None => walked_rises(input, plan, start, step, &exempt, &away),
    }
}

/// The most week `i` may hold after the full week before it, by the weekly build-rise cap, with the volume it
/// rises from: that week's, races left out, a down week counting as the week it replaced, and at least `floor`,
/// the level a walked plan rises from, so a cutback its record does not mark as a down week is read as one.
/// None for a lead-in or full week 1, a week holding or following a held day, following a week the spike guard
/// held after one or one rule 1 does not judge or that holds no volume or an unreadable run, and a plan that
/// does not build.
fn rise_cap_of(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    i: i32,
    away: &BTreeSet<i32>,
    exempt: &BTreeSet<i32>,
    floor: Option<f64>,
) -> Option<RiseCap> {
    let intent = &input.plan_intent;
    if intent.plan_type != crate::plan_type::PlanType::Race
        && intent.plan_type != crate::plan_type::PlanType::Base
    {
        return None;
    }
    let previous = i - 1;
    if previous < plan.lead_in_weeks()
        || away.contains(&i)
        || away.contains(&previous)
        || intent.guard_held_weeks.contains(&previous)
    {
        return None;
    }
    if !input.judges_week(previous) || exempt.contains(&previous) {
        return None;
    }
    let runs: Vec<ClassifiedWorkout> = plan
        .week(previous)
        .into_iter()
        .filter(|it| it.kind != WorkoutKind::Race)
        .collect();
    // An empty week (a gap, or runs deleted) or one holding a run whose steps cannot be read understates what
    // the athlete can build from, so it sets no cap.
    if runs.iter().map(|it| it.volume).kotlin_sum() <= VOLUME_EPSILON
        || runs.iter().any(|it| it.workout.doc.is_none())
    {
        return None;
    }
    let volume = intent
        .replaced_volumes
        .get(&previous)
        .filter(|_| intent.down_week_indexes.contains(&previous))
        .copied()
        .unwrap_or_else(|| runs.iter().map(|it| it.volume).kotlin_sum());
    let from = volume.max(floor.unwrap_or(volume));
    Some(RiseCap {
        limit: progression_rule::rise_cap(from),
        from,
        from_level: from > volume,
    })
}

/// Each week's `Rise` for a generated plan: the levels of its full weeks it was built under, from its record's
/// stored levels or its basis, full week 1 rising from the level before it, so neither its planned step-ups nor
/// later changes in the athlete's history flag it. A full week past the levels takes the last one. The lead-in
/// is held to full week 1's level for the runs it has, or, in a revised plan, whole to the level the replaced
/// plan held its calendar week to; its runs left are that week's.
fn planned_rises(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    levels: &WeekLevels,
    exempt: &BTreeSet<i32>,
    away: &BTreeSet<i32>,
) -> Vec<Option<Rise>> {
    let level = |w: i32| -> f64 {
        usize::try_from(w)
            .ok()
            .and_then(|u| levels.weeks.get(u).copied())
            .unwrap_or_else(|| levels.weeks.last().copied().unwrap_or(levels.before_week1))
    };
    let lead_in = levels.lead_in;
    (0..plan.week_count())
        .map(|i| {
            if exempt.contains(&i) {
                return None;
            }
            if i < plan.lead_in_weeks() {
                if let Some(lead_in) = lead_in {
                    return Some(rise_of(
                        plan,
                        i,
                        lead_in,
                        1.0,
                        levels.before_lead_in.unwrap_or(lead_in),
                        None,
                    ));
                }
            }
            let share = full_week_share(input, plan, i)?;
            let w = (i - plan.lead_in_weeks()).max(0);
            let from = if w == 0 {
                levels.before_week1
            } else {
                level(w - 1)
            };
            let cap = rise_cap_of(input, plan, i, away, exempt, None);
            Some(rise_of(plan, i, level(w), share, from, cap))
        })
        .collect()
}

/// Each week's `Rise` for an external plan, or a generated one with no stored basis, walked from the first week
/// ending today or later. The athlete starts at their current volume, held long enough to rise once, as a
/// generated week 1 may; without one, that first week sets the level unchecked. A week may rise past its level
/// only once the level is held; a week above its allowance counts as cut to it, a rise starts a new level and a
/// week at or below the level counts toward its hold. A lead-in counts as if it had every weekly run. An exempt
/// week counts toward the hold and is neither judged nor walked from, as its level is unchanged.
fn walked_rises(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    start: NaiveDate,
    step: f64,
    exempt: &BTreeSet<i32>,
    away: &BTreeSet<i32>,
) -> Vec<Option<Rise>> {
    let basis = &input.athlete_basis;
    let tolerance = progression_rule::rounding_tolerance(plan.method.volume_unit());
    let mut level = basis.current_volume;
    let mut held = if level.is_some() {
        progression_rule::BUILD_HOLD_WEEKS
    } else {
        0
    };
    (0..plan.week_count())
        .map(|i| {
            let share = full_week_share(input, plan, i);
            if week_start(start, i) + Duration::days(DAYS_PER_WEEK - 1) < input.today
                || share.is_none()
            {
                return None;
            }
            if exempt.contains(&i) {
                if level.is_some() {
                    held += 1;
                }
                return None;
            }
            let share = share.unwrap();
            let volume = plan
                .week(i)
                .iter()
                .filter(|it| it.kind != WorkoutKind::Race)
                .map(|it| it.volume)
                .kotlin_sum()
                / share;
            let from = level;
            let Some(from) = from else {
                level = Some(volume);
                held = 1;
                return None;
            };
            let allowed = progression_rule::allowed_after(from, held, input.runs_per_week, step);
            let cap = rise_cap_of(input, plan, i, away, exempt, Some(from));
            let kept = volume
                .min(allowed)
                .min(cap.map(|c| c.limit).unwrap_or(f64::INFINITY));
            if kept > from + tolerance {
                level = Some(kept);
                held = 1;
            } else {
                held += 1;
            }
            Some(rise_of(plan, i, allowed, share, from, cap))
        })
        .collect()
}

/// Week `i`'s `Rise` for a full week's `level` after `from`, scaled to the `share` of a full week it holds, no
/// more than the build-rise `cap` (the most it may hold, and the week before's volume) allows: its races added.
fn rise_of(
    plan: &AnalysedPlan,
    i: i32,
    level: f64,
    share: f64,
    from: f64,
    cap: Option<RiseCap>,
) -> Rise {
    let races = plan
        .week(i)
        .iter()
        .filter(|it| it.kind == WorkoutKind::Race)
        .map(|it| it.volume)
        .kotlin_sum();
    let run_count = plan
        .week(i)
        .iter()
        .filter(|it| it.kind != WorkoutKind::Race)
        .count() as i32;
    let runs = if share < 1.0 { Some(run_count) } else { None };
    let capped = cap.as_ref().filter(|c| c.limit < level * share);
    Rise {
        limit: capped.map(|c| c.limit).unwrap_or(level * share) + races,
        from,
        level,
        runs,
        races,
        cap: capped.cloned(),
    }
}

/// The share of a full week week `i` holds, races left out: 1, or for a partial lead-in its runs over the
/// weekly runs; None for a lead-in with no runs, which has nothing to judge.
fn full_week_share(input: &AnalysisInput, plan: &AnalysedPlan, i: i32) -> Option<f64> {
    if i >= plan.lead_in_weeks() {
        return Some(1.0);
    }
    let runs = plan
        .week(i)
        .iter()
        .filter(|it| it.kind != WorkoutKind::Race)
        .count();
    if runs == 0 {
        None
    } else {
        Some(runs as f64 / input.runs_per_week as f64)
    }
}

/// Rule 1's cuts for week `i`, starting `week_start`, held to the ceiling, less any race longer than
/// `current_volume`, and to `rise`: none for a past week or one within them.
fn week_cuts(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    week_start: NaiveDate,
    i: i32,
    rise: Option<Rise>,
    current_volume: Option<f64>,
    trims: &WeekTrims,
) -> Vec<RuleDraft> {
    if week_start + Duration::days(DAYS_PER_WEEK - 1) < input.today {
        return Vec::new();
    }
    let method = &plan.method;
    let distance_unit = plan.distance_unit;
    let volume = plan.week_volume(i);
    let v = |x: f64| volume_format::format_volume(method, x, distance_unit);
    // Beside a plan, a calendar week is held to what the plan's own rule 1 holds its week to, so only the load
    // the loose workouts add is judged, never what history would allow the plan.
    let plan_limit = input.plan_week_limits.get(&week_start).map(|it| {
        (
            *it,
            Bound {
                text: format!("the {} your plan allows that week", v(*it)),
                citation: PROGRESSION_CITATION.to_string(),
                why: Some(
                    "Your calendar workouts count toward it along with the plan's own.".to_string(),
                ),
            },
        )
    });
    // Each bound with the limit it sets: the ceiling, plus any race left out of the week's volume, and the rise.
    let ceiling_bound = input
        .volume_ceiling
        .filter(|_| plan_limit.is_none())
        .map(|ceiling| {
            let races = left_out_races(plan, i, current_volume);
            let bound = if races > VOLUME_EPSILON {
                Bound {
                    text: format!("the {} allowed", v(ceiling + races)),
                    citation: ceiling_citation(method).to_string(),
                    why: Some(format!(
                        "That is your {} ceiling plus {} of racing, which the ceiling leaves out.",
                        v(ceiling),
                        v(races),
                    )),
                }
            } else {
                Bound {
                    text: format!("the {} ceiling", v(ceiling)),
                    citation: ceiling_citation(method).to_string(),
                    why: None,
                }
            };
            (ceiling + races, bound)
        });
    let rise_bound = plan_limit.clone().or_else(|| {
        rise.map(|it| {
            (
                it.limit,
                Bound {
                    text: format!("the {} the progression rule allows", v(it.limit)),
                    citation: PROGRESSION_CITATION.to_string(),
                    why: Some(rise_why(&it, input.runs_per_week, &v)),
                },
            )
        })
    });
    // Both limits allow the rounding tolerance: a week built exactly at the ceiling reads back a hair above it
    // once its timed steps (strides, recoveries) are measured at the whole-second paces the workout text states.
    let tolerance = progression_rule::rounding_tolerance(method.volume_unit()) + VOLUME_EPSILON;
    // The workouts the rules never edit (a plan's beside loose calendar workouts) are never cut for their own
    // excess: the week is held to at least what they hold, so a cut takes only what the editable runs add.
    let fixed = plan
        .week(i)
        .iter()
        .filter(|it| input.fixed_workout_ids.contains(&it.workout.id))
        .map(|it| it.volume)
        .kotlin_sum();
    let fixed_bound = Bound {
        text: format!("the {} your plan already holds that week", v(fixed)),
        citation: PROGRESSION_CITATION.to_string(),
        why: Some(
            "Your plan's own workouts already reach its limit for that week, so your calendar \
             workouts can add nothing to it."
                .to_string(),
        ),
    };
    let raised = |b: Option<(f64, Bound)>| {
        b.map(|it| {
            if fixed > it.0 {
                (fixed, fixed_bound.clone())
            } else {
                it
            }
        })
    };
    let ceiling_held = raised(ceiling_bound);
    let rise_held = raised(rise_bound);
    let over_ceiling =
        ceiling_held.is_some() && volume > ceiling_held.as_ref().unwrap().0 + tolerance;
    let over_rise = rise_held.is_some() && volume > rise_held.as_ref().unwrap().0 + tolerance;
    if !over_ceiling && !over_rise {
        return Vec::new();
    }
    // The lower limit binds, the ceiling on a tie.
    let (limit, bound) = [ceiling_held, rise_held]
        .into_iter()
        .flatten()
        .min_by(|a, b| a.0.partial_cmp(&b.0).expect("finite"))
        .expect("at least one bound binds");
    let problem = if over_ceiling && over_rise {
        ABOVE_BOTH
    } else if over_ceiling {
        ABOVE_CEILING
    } else {
        ABOVE_RISE
    };
    let spread_limits = spread_limits(input, plan, i, trims);
    let spread = WeekSpreads::spread(input, plan, i, limit, &spread_limits);
    vec![week_draft(
        plan, week_start, volume, limit, &bound, problem, &spread,
    )]
}

/// What holds week `i`'s spread beside its limit: a long run's share of the week after the cuts as rule 2
/// judges it, so the card never leaves a share violation behind. On a calendar schedule a week of at least
/// `CALENDAR_SHARE_MIN_RUNS` runs is held to the method's share, its long run cut to it first when it is over
/// now, as calendar rule 2 would cut it. On a plan, a week rule 2 flags is held to the share and cut to it
/// first; any other week, an exception, an away week or one within the share, is held to the larger of the
/// share and its long run's share now, so the cut never makes it worse; a lead-in, a plan type without long
/// runs, or a week of too few runs, capped runs counted as runs fewer, to none.
fn spread_limits<'a>(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    i: i32,
    trims: &'a WeekTrims<'a>,
) -> SpreadLimits<'a> {
    let method = &plan.method;
    let week = plan.week(i);
    let runs = week
        .iter()
        .filter(|it| it.kind != WorkoutKind::Race)
        .count() as i32;
    let longs: Vec<ClassifiedWorkout> = week
        .iter()
        .filter(|it| it.kind == WorkoutKind::Long)
        .cloned()
        .collect();
    let volumes: Vec<f64> = week.iter().map(|it| it.volume).collect();
    let base = SpreadLimits::new(trims.must_cut.as_ref(), (trims.chain_need)(i));
    let cap = method.long_run_max_share();
    if longs.is_empty() {
        return base;
    }
    if trims.calendar {
        if runs < CALENDAR_SHARE_MIN_RUNS || !method.long_run_share_binds(runs) {
            return base;
        }
        let over = longs
            .iter()
            .any(|it| !method.long_run_passes_share(it.volume, &volumes, 0));
        let mut limits = SpreadLimits::new(trims.must_cut.as_ref(), base.chain_need);
        limits.share_cap = Some(cap);
        limits.share_first = over;
        return limits;
    }
    if !input.plan_intent.plan_type.has_long_runs() || i < plan.lead_in_weeks() {
        return base;
    }
    let unit = method.volume_unit();
    let capped = week
        .iter()
        .filter(|it| {
            it.kind == WorkoutKind::Easy
                && input
                    .plan_intent
                    .caps_run(it.date, it.volume, plan.requested_start_date, unit)
        })
        .count() as i32;
    if !method.long_run_share_binds(runs - capped) {
        return base;
    }
    if trims.judged.contains(&i) {
        let mut limits = SpreadLimits::new(trims.must_cut.as_ref(), base.chain_need);
        limits.share_cap = Some(cap);
        limits.capped = capped;
        limits.share_first = true;
        return limits;
    }
    let now = longs
        .iter()
        .map(|it| it.volume)
        .max_by(|a, b| a.partial_cmp(b).expect("finite"))
        .expect("a long run is present")
        / plan.week_volume(i);
    let mut limits = SpreadLimits::new(trims.must_cut.as_ref(), base.chain_need);
    limits.share_cap = Some(cap.max(now));
    limits.capped = capped;
    limits
}

/// Rule 1's one card for the over-limit week `week_start` of `plan`: its `volume` over `limit` by `bound`,
/// titled by both, and the workouts `spread` changes, or, when no run can be cut, advice to cut the week by
/// hand. It says what the changes take off and why any excess is left.
fn week_draft(
    plan: &AnalysedPlan,
    week_start: NaiveDate,
    volume: f64,
    limit: f64,
    bound: &Bound,
    problem: &str,
    spread: &week_spread::WeekSpread,
) -> RuleDraft {
    let method = &plan.method;
    let v = |x: f64| volume_format::format_volume(method, x, plan.distance_unit);
    let shown = |x: f64| week_spread::shown_volume(method, plan.distance_unit, x);
    let n = spread.cuts.len() as i32;
    // The cut as its rows show it, summed, and the week less it, so the figures add up exactly as shown.
    let cut = spread
        .cuts
        .iter()
        .map(|it| shown(it.run.volume) - shown(it.run.volume - it.cut))
        .kotlin_sum();
    let after = shown(volume) - cut;
    let left_over = {
        let diff = after - shown(limit);
        (spread.left > 0.0 && diff > VOLUME_EPSILON).then_some(diff)
    };
    let floor = v(spread.easy_floor);
    let held = spread
        .share_cap
        .map(|it| it > method.long_run_max_share() + VOLUME_EPSILON)
        == Some(true);
    // What the long run is held to: the method's share, or, in a week rule 2 excuses, its share now.
    let within = if held {
        "keep its share of the week no larger than now".to_string()
    } else {
        format!(
            "stay within {}% of the week",
            rule_draft::whole_percent(method.long_run_max_share())
        )
    };
    let short = !spread.over_share.is_empty();
    let changes = if n > 0 {
        let what = if n == 1 {
            "The change below takes".to_string()
        } else {
            format!("The {} changes below take", n)
        };
        let share = if short {
            format!(
                "the long run is cut toward {}% of the week, but can't get there",
                rule_draft::whole_percent(method.long_run_max_share())
            )
        } else {
            format!(
                "the long run is cut to {}% of the week",
                rule_draft::whole_percent(method.long_run_max_share())
            )
        };
        let per_run = "runs over the single-run limit are cut to it".to_string();
        let first = if spread.first.contains(&FirstCut::Share)
            && spread.first.contains(&FirstCut::PerRun)
        {
            Some(format!("First {share}, and {per_run}."))
        } else if spread.first.contains(&FirstCut::Share) {
            Some(format!("First {share}."))
        } else if spread.first.contains(&FirstCut::PerRun) {
            Some(format!("First {per_run}."))
        } else {
            None
        };
        let order = if first.is_none() {
            format!(
                "Easy runs are cut first, none below {floor}, then the long run, then sessions."
            )
        } else {
            format!(
                "After that, easy runs are cut, none below {floor}, then the long run, then sessions."
            )
        };
        let alongside = if spread.first.contains(&FirstCut::Share) {
            None
        } else if short {
            Some(format!("The long run can't be cut far enough to {within}."))
        } else if spread.share_alongside {
            Some(format!("The long run is cut alongside them to {within}."))
        } else {
            None
        };
        let mut parts = vec![format!(
            "{} {} off, bringing the week to {}.",
            what,
            v(cut),
            v(after),
        )];
        parts.extend(first);
        parts.push(order);
        parts.extend(alongside);
        Some(parts.join(" "))
    } else {
        None
    };
    let why = if !spread.any_run {
        "No run is left to cut this week.".to_string()
    } else {
        let first_part = if spread.editable == 0 {
            None
        } else if spread.chain_held {
            Some(format!(
                "Its easy runs are at {floor} or less, and its longest run keeps the length a \
                 later week's long run steps up from."
            ))
        } else {
            Some(format!(
                "Its easy runs are at {floor} or less, and its long runs and sessions have no more \
                 easy running to cut."
            ))
        };
        let second = (spread.unreadable > 0).then(|| {
            format!(
                "{} can't be read or edited here.",
                time_format::count_of(spread.unreadable as i64, "run")
            )
        });
        [first_part, second]
            .into_iter()
            .flatten()
            .collect::<Vec<_>>()
            .join(" ")
    };
    let mut problem_parts = vec![format!(
        "Week of {} has {} scheduled, {} over {}.",
        date_format::format_short_date(week_start),
        v(volume),
        v(shown(volume) - shown(limit)),
        bound.text,
    )];
    if let Some(why) = &bound.why {
        problem_parts.push(why.clone());
    }
    let problem_text = problem_parts.join(" ");
    let left = if n == 0 {
        Some(format!(
            "None of its runs can be shortened. {why} To fix it, drop a run or shorten a session yourself."
        ))
    } else {
        left_over.map(|left_over| {
            format!(
                "That still leaves {} over. {why} To fix the rest, drop a run or shorten a session yourself.",
                v(left_over),
            )
        })
    };
    let mut draft = RuleDraft::new(
        &RuleIds::rule(1),
        &[Some(problem_text.clone()), changes, left]
            .into_iter()
            .flatten()
            .collect::<Vec<_>>()
            .join(" "),
        &bound.citation,
        None,
        None,
        None,
        None,
        Some(&week_start.to_string()),
        vec![
            week_start.to_string(),
            kotlin_double_to_string(limit),
            volume_format::format_volume(method, volume, plan.distance_unit),
        ],
    );
    if n > 0 {
        draft.action = Some(SuggestionAction::TrimWeek);
        draft.notes = vec![format!(
            "Week total: {} → {}, with {} allowed.",
            v(volume),
            v(after),
            v(limit),
        )];
    }
    // A finding's week is its first change's calendar week, as a cut workout's was, or the week's own.
    draft.date = Some(
        spread
            .cuts
            .first()
            .map(|it| it.run.date)
            .unwrap_or(week_start),
    );
    draft.problem = Some(problem.to_string());
    draft.title = Some(format!(
        "Week of {}: {} scheduled, {} allowed",
        english_date_format::format_english_day_month(week_start),
        v(volume),
        v(limit),
    ));
    draft.edits = spread.cuts.clone();
    // A long run left over its share keeps its own rule 2 card: the week card does not fix it.
    draft.uncovered = spread.over_share.clone();
    draft.finding = Some(problem_text);
    draft
}

/// Why a week is held to `rise`, in plain sentences: the level it comes in at, held or raised by one step of
/// the progression rule, then any share of a part week of fewer than `runs_per_week` runs and its races on top,
/// in `v`.
fn rise_why(rise: &Rise, runs_per_week: i32, v: &dyn Fn(f64) -> String) -> String {
    let step = rise.level - rise.from;
    let progression = if step > VOLUME_EPSILON {
        format!("the progression rule allows one step up of {}", v(step))
    } else if step < -VOLUME_EPSILON {
        format!(
            "your plan's progression sets this week's level at {}",
            v(rise.level)
        )
    } else {
        "the progression rule holds each level for a few weeks before raising it".to_string()
    };
    if let Some(cap) = &rise.cap {
        let share = format!(
            "{}%",
            (progression_rule::MAX_RISE_SHARE * 100.0).round() as i32
        );
        let mut parts = vec![if cap.from_level {
            format!(
                "Your weekly level going in is {}, and no week may rise more than {share} over it.",
                v(cap.from)
            )
        } else {
            format!(
                "The week before holds {}, and no week may rise more than {share} over the week before it.",
                v(cap.from)
            )
        }];
        if rise.races > VOLUME_EPSILON {
            parts.push(format!(
                "The {} of racing that week comes on top.",
                v(rise.races)
            ));
        }
        return parts.join(" ");
    }
    let mut parts = vec![format!(
        "Your weekly level going in is {}, and {progression}.",
        v(rise.from),
    )];
    if let Some(runs) = rise.runs {
        parts.push(format!(
            "This week has only {} of your {runs_per_week} a week, so it is held to that share.",
            time_format::count_of(runs as i64, "run"),
        ));
    }
    if rise.races > VOLUME_EPSILON {
        parts.push(format!(
            "The {} of racing that week comes on top.",
            v(rise.races),
        ));
    }
    parts.join(" ")
}

/// The volume of week `i`'s races longer than `current_volume`, which the ceiling leaves out.
fn left_out_races(plan: &AnalysedPlan, i: i32, current_volume: Option<f64>) -> f64 {
    plan.week(i)
        .iter()
        .filter(|it| {
            it.kind == WorkoutKind::Race
                && progression_rule::race_left_out_of_volume(it.volume, current_volume)
        })
        .map(|it| it.volume)
        .kotlin_sum()
}

/// The per-run limits of `plan`'s weeks: each week's limits, the recent-run baseline floored as the generator
/// floors it for a typed starting weekly volume, and every earlier week's longest run, and the runs from today,
/// race excluded, longer than their week's limit, each with it, as rule 1's advisories judge them. Without a
/// current volume there is no baseline, so a week is checked only against earlier plan weeks, and the first week
/// with runs not at all. A down week the plan's intent names stands for the week it replaced: its own runs never
/// count, and it counts as running that week's longest run as the intent stores it, or, for an intent without
/// it, up to its own limit, the most the week it replaced could run. A week an accepted Away card changed
/// counts as running at least the longest run it held before, which the intent stores too.
fn per_run_chain(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    basis: &ProgressionBasis,
    step: f64,
) -> PerRunChain {
    let method = &plan.method;
    let baseline = basis.current_volume.map(|cv| {
        progression_rule::baseline_run(
            basis.recent_longest_run,
            cv,
            input.runs_per_week,
            basis.current_volume_edited,
            progression_rule::volume_step(method.volume_unit()),
            method.easy_run_minimum(),
        )
    });
    let down_weeks = &input.plan_intent.down_week_indexes;
    let replaced = &input.plan_intent.replaced_longest_runs;
    let mut earlier_longest: Option<f64> = None;
    let mut limits = Vec::new();
    let mut longest = Vec::new();
    let mut over = Vec::new();
    for i in 0..plan.week_count() {
        let runs: Vec<ClassifiedWorkout> = plan
            .week(i)
            .into_iter()
            .filter(|it| it.kind != WorkoutKind::Race)
            .collect();
        let before = earlier_longest;
        let limit = if baseline.is_none() && before.is_none() {
            None
        } else {
            Some(progression_rule::per_run_limit(
                baseline.unwrap_or(0.0),
                before.unwrap_or(0.0),
                step,
            ))
        };
        // On a calendar schedule a loose run from today over the limit counts as cut to it, as its card proposes,
        // so later weeks step up from what the athlete runs once the earlier cards are accepted.
        let counted = |run: &ClassifiedWorkout| {
            let cut = limit.is_some()
                && input.chains_per_run
                && run.date >= input.today
                && !input.fixed_workout_ids.contains(&run.workout.id);
            if cut {
                run.volume.min(limit.unwrap())
            } else {
                run.volume
            }
        };
        let longest_run = if down_weeks.contains(&i) {
            replaced.get(&i).copied().or(limit)
        } else {
            let m = runs
                .iter()
                .map(counted)
                .max_by(|a, b| a.partial_cmp(b).expect("finite"));
            let r = replaced.get(&i).copied();
            [m, r]
                .into_iter()
                .flatten()
                .max_by(|a, b| a.partial_cmp(b).expect("finite"))
        };
        if let Some(longest_run) = longest_run {
            earlier_longest = Some(before.unwrap_or(0.0).max(longest_run));
        }
        limits.push(limit);
        longest.push(longest_run);
        if let Some(limit) = limit {
            over.extend(
                runs.iter()
                    .filter(|it| it.date >= input.today && it.volume > limit + VOLUME_EPSILON)
                    .map(|it| (it.clone(), limit)),
            );
        }
    }
    PerRunChain {
        baseline,
        limits,
        longest,
        over,
    }
}

/// The length week `i`'s longest run must keep so that no later week's run, from today and within its per-run
/// limit now, goes past the limit the chain would give it once week `i`'s runs are shorter: the limit chains from
/// the longest earlier run, so the week may lose only what a later week's runs do not need of it. 0 when nothing
/// later leans on it, or in a down week, whose own runs never count.
fn chain_need(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    chain: &PerRunChain,
    i: i32,
    step: f64,
) -> f64 {
    if input.plan_intent.down_week_indexes.contains(&i) {
        return 0.0;
    }
    let recorded = input.plan_intent.replaced_longest_runs.get(&i).copied();
    (i + 1..plan.week_count())
        .map(|j| {
            let Some(limit) = usize::try_from(j)
                .ok()
                .and_then(|u| chain.limits.get(u).copied().flatten())
            else {
                return 0.0;
            };
            let Some(needed) = plan
                .week(j)
                .iter()
                .filter(|it| {
                    it.kind != WorkoutKind::Race
                        && it.date >= input.today
                        && it.volume <= limit + VOLUME_EPSILON
                })
                .map(|it| it.volume)
                .max_by(|a, b| a.partial_cmp(b).expect("finite"))
            else {
                return 0.0;
            };
            let others = [chain.baseline, recorded]
                .into_iter()
                .flatten()
                .chain((0..j).filter(|k| *k != i).filter_map(|k| {
                    chain
                        .longest
                        .get(usize::try_from(k).ok()?)
                        .copied()
                        .flatten()
                }))
                .max_by(|a, b| a.partial_cmp(b).expect("finite"));
            if others.unwrap_or(0.0) + step >= needed - VOLUME_EPSILON {
                0.0
            } else {
                needed - step
            }
        })
        .max_by(|a, b| a.partial_cmp(b).expect("finite"))
        .unwrap_or(0.0)
}

/// Rule 1's advisory on `run`, longer than the per-run `limit`, about `subject` when given.
fn per_run_advisory(
    plan: &AnalysedPlan,
    run: &ClassifiedWorkout,
    limit: f64,
    subject: Option<&ClassifiedWorkout>,
) -> RuleDraft {
    let method = &plan.method;
    let distance_unit = plan.distance_unit;
    let mut draft = RuleDraft::new(
        &RuleIds::rule(1),
        &format!(
            "{} on {} is {}, longer than the {} a single run may be. That limit is your longest \
             recent or earlier plan run plus one step. Build up to it over more weeks, or shorten it.",
            run.workout.name,
            date_format::format_short_date(run.date),
            volume_format::format_volume(method, run.volume, distance_unit),
            volume_format::format_volume(method, limit, distance_unit),
        ),
        PER_RUN_CITATION,
        None,
        None,
        Some(&format!(
            "{} {} on {}",
            run.workout.name,
            volume_format::format_volume(method, run.volume, distance_unit),
            date_format::format_short_date(run.date),
        )),
        Some(&format!(
            "at most {}",
            volume_format::format_volume(method, limit, distance_unit),
        )),
        None,
        vec![
            run.workout.id.to_string(),
            volume_format::format_volume(method, run.volume, distance_unit),
            volume_format::format_volume(method, limit, distance_unit),
        ],
    );
    draft.date = Some(run.date);
    draft.problem = Some(RUN_ABOVE_RISE.to_string());
    draft.subject = subject.cloned();
    draft
}

/// A week's rule 9 drafts, the edits its card makes and the runs over the guard it cuts.
fn spike_suggestions(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    chain: &PerRunChain,
    history: &[RunVolume],
    trimmed: &BTreeMap<i64, f64>,
    monday: NaiveDate,
    week_violations: &[SpikeViolation],
) -> SpikeWeekDrafts {
    let mut result = Vec::new();
    // Kotlin's `weekViolations.first()`: the caller only calls this with a non-empty week.
    let week_index = week_violations
        .first()
        .expect("a week has violations")
        .run
        .week_index;
    let redistributed = spike_week_edits(
        input,
        plan,
        chain,
        history,
        trimmed,
        week_index,
        week_violations,
    );
    if !redistributed.edits.is_empty() {
        let runs: Vec<&SpikeViolation> = week_violations
            .iter()
            .filter(|it| redistributed.addressed.contains(&it.run.workout.id))
            .collect();
        let reason =
            runs.iter()
                .map(|violation| {
                    format!(
                    "{} on {} is {}, over the {} single-run limit. Accept trims it to the limit \
                     and moves what fits to this week's easy runs.",
                    violation.run.workout.name,
                    date_format::format_short_date(violation.run.date),
                    volume_format::format_volume(
                        &plan.method,
                        violation.run.volume,
                        plan.distance_unit,
                    ),
                    volume_format::format_volume(
                        &plan.method,
                        violation.limit,
                        plan.distance_unit,
                    ),
                )
                })
                .collect::<Vec<_>>()
                .join(" ")
                + " Any excess the easy runs cannot hold leaves the week smaller.";
        let mut draft = RuleDraft::new(
            &RuleIds::rule(9),
            &reason,
            SPIKE_CITATION,
            None,
            None,
            None,
            None,
            Some(&monday.to_string()),
            redistributed
                .edits
                .iter()
                .flat_map(|it| {
                    [
                        it.run.workout.id.to_string(),
                        kotlin_double_to_string(it.run.volume),
                        kotlin_double_to_string(it.run.volume - it.cut),
                    ]
                })
                .collect(),
        );
        draft.action = Some(SuggestionAction::TrimWeek);
        draft.date = Some(monday);
        draft.problem = Some(RUN_SPIKE.to_string());
        draft.title = Some(format!(
            "Run spike · week of {}",
            english_date_format::format_english_day_month(monday),
        ));
        draft.edits = redistributed.edits.clone();
        draft.finding = runs.first().map(|violation| {
            format!(
                "{} exceeds 1.3× the longest run in the preceding 30 days.",
                violation.run.workout.name,
            )
        });
        result.push(draft);
    }
    for violation in week_violations
        .iter()
        .filter(|it| !redistributed.addressed.contains(&it.run.workout.id))
    {
        let why = if violation.run.kind == WorkoutKind::Quality
            || violation.run.kind == WorkoutKind::Race
        {
            "Quality sessions and races are advisory only; shorten this run yourself."
        } else if input.fixed_workout_ids.contains(&violation.run.workout.id) {
            "This workout cannot be rewritten here; shorten it in intervals.icu."
        } else if violation.run.workout.doc.is_none() {
            "RunningCoach cannot rewrite this workout's text exactly; shorten it in intervals.icu."
        } else {
            "No other easy run in the week can absorb any of the excess; shorten it yourself."
        };
        result.push(spike_advisory(plan, violation, why));
    }
    SpikeWeekDrafts {
        drafts: result,
        edits: redistributed.edits,
        addressed: redistributed.addressed,
    }
}

/// Trim each editable easy/long spike run, then put the cut into other easy runs while each remains under its
/// own spike, per-run, Daniels and dated-day caps. When no easy run can take any of the cut, the caller keeps
/// advice only.
fn spike_week_edits(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    chain: &PerRunChain,
    history: &[RunVolume],
    trimmed: &BTreeMap<i64, f64>,
    week_index: i32,
    violations: &[SpikeViolation],
) -> SpikeWeekEdits {
    let week = plan.week(week_index);
    let mut volumes: BTreeMap<i64, f64> =
        week.iter().map(|it| (it.workout.id, it.volume)).collect();
    let mut steps: BTreeMap<i64, Option<Vec<StepNode>>> = week
        .iter()
        .map(|it| {
            (
                it.workout.id,
                it.workout.doc.as_ref().map(|d| d.steps.clone()),
            )
        })
        .collect();
    let originals: BTreeMap<i64, ClassifiedWorkout> =
        week.iter().map(|it| (it.workout.id, it.clone())).collect();
    // Kotlin's `week.associate` keeps the week's own order; the edits are built in that order, so keep it.
    let week_order: Vec<i64> = week.iter().map(|it| it.workout.id).collect();
    let mut accepted: Vec<i64> = Vec::new();
    let mut edited_targets: Vec<i64> = Vec::new();

    for violation in violations {
        let run = &violation.run;
        if !SHORTENED_KINDS.contains(&run.kind)
            || input.fixed_workout_ids.contains(&run.workout.id)
            || run.workout.doc.is_none()
        {
            continue;
        }
        let Some(before_steps) = steps.get(&run.workout.id).and_then(|s| s.as_ref()).cloned()
        else {
            continue;
        };
        let before = *volumes.get(&run.workout.id).expect("the week's own run");
        let reduction = before - violation.limit;
        if reduction > rule_draft::easy_volume(plan, &before_steps) + VOLUME_EPSILON {
            continue;
        }
        let Some(shortened) = rule_draft::shortened(plan, run, &before_steps, reduction) else {
            continue;
        };
        let after = rule_draft::workout_volume(plan, run, &shortened);
        if after > violation.limit + VOLUME_EPSILON {
            continue;
        }
        let cut = before - after;
        if cut <= VOLUME_EPSILON {
            continue;
        }
        // Restored whole, the receivers' additions too, when no easy run takes any of the cut.
        let prior_steps = steps.clone();
        let prior_volumes = volumes.clone();
        steps.insert(run.workout.id, Some(shortened.clone()));
        volumes.insert(run.workout.id, after);

        let mut remaining_units =
            progression_rule::whole_units(cut, plan.method.volume_unit(), plan.distance_unit);
        let mut receivers: Vec<ClassifiedWorkout> = week
            .iter()
            .filter(|it| {
                it.kind == WorkoutKind::Easy
                    && it.workout.id != run.workout.id
                    && it.date >= input.today
                    && !input.fixed_workout_ids.contains(&it.workout.id)
                    && it.workout.doc.is_some()
            })
            .cloned()
            .collect();
        receivers.sort_by_key(|it| it.date);
        for receiver in receivers {
            if remaining_units <= 0 {
                continue;
            }
            let Some(receiver_steps) = steps
                .get(&receiver.workout.id)
                .and_then(|s| s.as_ref())
                .cloned()
            else {
                continue;
            };
            let current = *volumes
                .get(&receiver.workout.id)
                .expect("the week's own run");
            let mut earlier: Vec<RunVolume> = history.to_vec();
            earlier.extend(
                plan.workouts
                    .iter()
                    .filter(|it| it.date >= input.today && it.date < receiver.date)
                    .map(|prior| RunVolume {
                        date: prior.date,
                        volume: *volumes
                            .get(&prior.workout.id)
                            .or_else(|| trimmed.get(&prior.workout.id))
                            .unwrap_or(&prior.volume),
                    }),
            );
            let spike_limit = run_spike_guard::limit(receiver.date, &earlier);
            let step_limit = usize::try_from(receiver.week_index)
                .ok()
                .and_then(|u| chain.limits.get(u).copied().flatten());
            let daniels_limit = if plan.method.id() == MethodId::Daniels {
                input.plan_intent.daniels_max_run.or_else(|| {
                    plan.paces
                        .get(&Zone::E)
                        .map(|b| daniels_bands::pace_max_run(b.slow_sec_per_mi))
                })
            } else {
                None
            };
            let day_limit = input
                .plan_intent
                .run_caps
                .as_ref()
                .and_then(|c| c.get(&receiver.date).copied());
            let other_longest = week
                .iter()
                .filter(|it| it.workout.id != receiver.workout.id && it.kind != WorkoutKind::Race)
                .map(|it| *volumes.get(&it.workout.id).unwrap_or(&it.volume))
                .max_by(|a, b| a.partial_cmp(b).expect("finite"));
            let Some(max) = [
                spike_limit,
                step_limit,
                daniels_limit,
                day_limit,
                other_longest,
            ]
            .into_iter()
            .flatten()
            .min_by(|a, b| a.partial_cmp(b).expect("finite")) else {
                continue;
            };
            let room = progression_rule::whole_units(
                max - current,
                plan.method.volume_unit(),
                plan.distance_unit,
            )
            .max(0);
            let add_units = room.min(remaining_units);
            if add_units <= 0 {
                continue;
            }
            let Some(extended) = rule_draft::extended(
                plan,
                &receiver,
                &receiver_steps,
                add_units as f64
                    * progression_rule::rounding_unit(
                        plan.method.volume_unit(),
                        plan.distance_unit,
                    ),
            ) else {
                continue;
            };
            let updated = rule_draft::workout_volume(plan, &receiver, &extended);
            if updated <= current + VOLUME_EPSILON || updated > max + VOLUME_EPSILON {
                continue;
            }
            steps.insert(receiver.workout.id, Some(extended.clone()));
            volumes.insert(receiver.workout.id, updated);
            remaining_units -= progression_rule::whole_units(
                updated - current,
                plan.method.volume_unit(),
                plan.distance_unit,
            );
        }
        if remaining_units
            < progression_rule::whole_units(cut, plan.method.volume_unit(), plan.distance_unit)
        {
            accepted.push(run.workout.id);
            edited_targets.push(run.workout.id);
        } else {
            steps = prior_steps;
            volumes = prior_volumes;
        }
    }
    // The edited runs plus every run whose steps changed, in Kotlin's insertion order: the accepted targets
    // first, then the week's own order for the rest.
    let mut ids: Vec<i64> = edited_targets.clone();
    for id in &week_order {
        let value_steps: Option<&[StepNode]> =
            steps.get(id).and_then(|v| v.as_ref()).map(|v| v.as_slice());
        let original_steps: Option<&[StepNode]> = originals
            .get(id)
            .and_then(|o| o.workout.doc.as_ref())
            .map(|d| d.steps.as_slice());
        if value_steps != original_steps && !ids.contains(id) {
            ids.push(*id);
        }
    }
    let mut edits = Vec::new();
    for id in ids {
        let Some(original) = originals.get(&id) else {
            continue;
        };
        let Some(after_steps) = steps.get(&id).and_then(|s| s.as_ref()) else {
            continue;
        };
        let Some(after) = volumes.get(&id) else {
            continue;
        };
        let cut = original.volume - *after;
        if cut.abs() > VOLUME_EPSILON {
            edits.push(WeekCut {
                run: original.clone(),
                steps: after_steps.clone(),
                cut,
            });
        }
    }
    SpikeWeekEdits {
        edits,
        addressed: accepted,
    }
}

/// Rule 9's advisory on a run the card does not cut.
fn spike_advisory(plan: &AnalysedPlan, violation: &SpikeViolation, why: &str) -> RuleDraft {
    let run = &violation.run;
    let reason = format!(
        "{} on {} is {}, over the {} limit (1.3× the longest {} run in the preceding 30 days). {}",
        run.workout.name,
        date_format::format_short_date(run.date),
        volume_format::format_volume(&plan.method, run.volume, plan.distance_unit),
        volume_format::format_volume(&plan.method, violation.spike_limit, plan.distance_unit),
        volume_format::format_volume(&plan.method, violation.reference, plan.distance_unit),
        why,
    );
    let mut draft = RuleDraft::new(
        &RuleIds::rule(9),
        &reason,
        SPIKE_CITATION,
        None,
        None,
        Some(&format!(
            "{} {} on {}",
            run.workout.name,
            volume_format::format_volume(&plan.method, run.volume, plan.distance_unit),
            date_format::format_short_date(run.date),
        )),
        Some(&format!(
            "at most {}",
            volume_format::format_volume(&plan.method, violation.limit, plan.distance_unit),
        )),
        None,
        vec![
            run.workout.id.to_string(),
            kotlin_double_to_string(run.volume),
            kotlin_double_to_string(violation.limit),
        ],
    );
    draft.date = Some(run.date);
    draft.subject = Some(run.clone());
    draft.problem = Some(RUN_SPIKE.to_string());
    draft.finding = Some(reason);
    draft
}

/// The runs the spike guard's suggestions rewrite; a session or race over its limit gets advice only.
const SHORTENED_KINDS: [WorkoutKind; 2] = [WorkoutKind::Easy, WorkoutKind::Long];

/// [`plan`]'s easy and long runs from `from` on, each shortened to the spike guard's limit after `history` and
/// the plan's runs before it, those already shortened as shortened, in date order, so a shortened run lowers no
/// later run's limit unseen: each run paired with its steps after. A session or race over its limit, or a run
/// whose easy running cannot take the cut, is left as it is, for its advisory.
pub fn spike_shortened(
    plan: &AnalysedPlan,
    history: &[RunVolume],
    from: NaiveDate,
) -> Vec<(ClassifiedWorkout, Vec<StepNode>)> {
    let mut seen: Vec<RunVolume> = history.to_vec();
    let mut shortened = Vec::new();
    let mut sorted: Vec<&ClassifiedWorkout> = plan.workouts.iter().collect();
    sorted.sort_by_key(|it| it.date);
    for run in sorted {
        let mut volume = run.volume;
        let limit = run_spike_guard::limit(run.date, &seen);
        let steps = run.workout.doc.as_ref();
        // All of these checks are pure, so their order does not change the result; binding `limit` and
        // `steps` before the volume comparison keeps the borrow simple.
        if run.date >= from && SHORTENED_KINDS.contains(&run.kind) {
            if let (Some(limit), Some(steps)) = (limit, steps) {
                if volume > limit + VOLUME_EPSILON {
                    let cut = volume - limit;
                    let after =
                        if cut <= rule_draft::easy_volume(plan, &steps.steps) + VOLUME_EPSILON {
                            rule_draft::shortened(plan, run, &steps.steps, cut)
                        } else {
                            None
                        };
                    if let Some(after) = after {
                        volume = rule_draft::workout_volume(plan, run, &after);
                        shortened.push((run.clone(), after));
                    }
                }
            }
        }
        if volume > VOLUME_EPSILON {
            seen.push(RunVolume {
                date: run.date,
                volume,
            });
        }
    }
    shortened
}

/// The runs before `input.today` rule 9 judges the plan's runs after: the basis's recent runs, the recorded
/// activities, and on the days before `input.activities_from`, which no activities cover, the plan's own runs
/// as run. The plan's checks read a plan with no activities, so an in-progress plan's runs before today stand
/// in for what was run there, as the generator and the verifier count them.
fn spike_history(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    basis: &ProgressionBasis,
) -> Vec<RunVolume> {
    let unit = plan.method.volume_unit();
    let unread: Vec<RunVolume> = plan
        .workouts
        .iter()
        .filter(|it| {
            it.date < input.activities_from && it.date < input.today && it.volume > VOLUME_EPSILON
        })
        .map(|it| RunVolume {
            date: it.date,
            volume: it.volume,
        })
        .collect();
    let mut combined = basis.recent_runs.clone();
    combined.extend(run_spike_guard::history(
        &input.activities,
        input.today,
        unit,
    ));
    combined.extend(unread);
    let result = run_spike_guard::with_post_race(&combined, &input.plan_intent, unit);
    // `distinctBy { it.date to it.volume }`, first occurrence kept.
    let mut seen: Vec<(NaiveDate, f64)> = Vec::new();
    let mut out = Vec::new();
    for r in result {
        let key = (r.date, r.volume);
        if !seen.contains(&key) {
            seen.push(key);
            out.push(r);
        }
    }
    out
}

/// Rule 2's cuts in `weeks` of `plan`: each long run from today shortened to the method's share of the rest of
/// its week, or an advisory when its easy running cannot take the cut. `exceptions` says the plan's
/// non-consecutive exceptions were used up.
fn long_run_cuts(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    weeks: &[i32],
    exceptions: bool,
) -> Vec<RuleDraft> {
    let method = &plan.method;
    let distance_unit = plan.distance_unit;
    let cap = method.long_run_max_share();
    let beyond = if exceptions {
        format!(
            " A plan may go over it in up to {} that aren't back to back, and this week isn't one of them.",
            time_format::count_of(method.long_run_exception_allowance() as i64, "week"),
        )
    } else {
        String::new()
    };
    weeks
        .iter()
        .flat_map(|i| {
            let week_volume = plan.week_volume(*i);
            plan.week(*i)
                .iter()
                .filter(|it| {
                    it.kind == WorkoutKind::Long
                        && it.date >= input.today
                        && it.workout.doc.is_some()
                        && !input.fixed_workout_ids.contains(&it.workout.id)
                })
                .filter_map(|long| {
                    let rest = week_volume - long.volume;
                    let limit = long_run_limit(input, plan, *i, long, week_volume);
                    let target = limit.target;
                    if long.volume <= target + VOLUME_EPSILON {
                        return None;
                    }
                    let long_steps = long
                        .workout
                        .doc
                        .as_ref()
                        .expect("a doc was checked")
                        .steps
                        .clone();
                    let needed = long.volume - target;
                    // Only top-level easy running shrinks; when it cannot cover the cut, say so rather than claim
                    // the cap.
                    let steps =
                        if needed <= rule_draft::easy_volume(plan, &long_steps) + VOLUME_EPSILON {
                            rule_draft::shortened(plan, long, &long_steps, needed)
                        } else {
                            None
                        };
                    let Some(steps) = steps else {
                        return Some(long_run_advisory(
                            method,
                            distance_unit,
                            long,
                            &limit,
                            rest,
                            &beyond,
                        ));
                    };
                    Some(RuleDraft::new(
                        &RuleIds::rule(2),
                        &format!(
                            "The long run is {}.{beyond} Shorten it to {}.",
                            limit.over,
                            volume_format::format_volume(
                                method,
                                rule_draft::running_volume(plan, long, &steps),
                                distance_unit,
                            ),
                        ),
                        long_run_citation(method),
                        Some(long.clone()),
                        Some(steps.clone()),
                        None,
                        None,
                        Some(LONG_RUN_GROUP),
                        vec![
                            format_decimal(cap).expect("a finite share"),
                            volume_format::format_volume(method, rest, distance_unit),
                        ],
                    ))
                })
                .collect::<Vec<_>>()
        })
        .collect()
}

/// The most `long`, a long run of week `i` of `week_volume`, may be: the method's share of the rest of its
/// week, or, for a Daniels plan that stores its cap, that cap where it is less: its longest run in every week,
/// and, in a 40+ mi week with enough uncapped runs, the Upper band's share of the rest of the week, give or take
/// the rounding tolerance the classifier allows.
fn long_run_limit(
    input: &AnalysisInput,
    plan: &AnalysedPlan,
    i: i32,
    long: &ClassifiedWorkout,
    week_volume: f64,
) -> LongRunLimit {
    let method = &plan.method;
    let cap = method.long_run_max_share();
    let rest = week_volume - long.volume;
    let share = cap * rest / (1.0 - cap);
    let method_limit = LongRunLimit {
        target: share,
        over: format!(
            "{}% of its week, above the {}% limit",
            rule_draft::percentage_above_limit(long.volume / week_volume, cap),
            rule_draft::whole_percent(cap),
        ),
    };
    let Some(max_run) = input.plan_intent.daniels_max_run else {
        return method_limit;
    };
    if method.id() != MethodId::Daniels {
        return method_limit;
    }
    let week = plan.week(i);
    let upper = week_volume >= daniels_bands::UPPER_FROM_M - VOLUME_EPSILON;
    let capped = week
        .iter()
        .filter(|it| {
            it.kind == WorkoutKind::Easy
                && input.plan_intent.caps_run(
                    it.date,
                    it.volume,
                    plan.requested_start_date,
                    method.volume_unit(),
                )
        })
        .count() as i32;
    let upper_share = daniels_bands::UPPER_LONG_RUN_SHARE;
    let band_share = if upper && week.len() as i32 - capped >= daniels_bands::UPPER_SHARE_MIN_RUNS {
        (upper_share * rest + progression_rule::rounding_tolerance(VolumeUnit::DistanceM))
            / (1.0 - upper_share)
    } else {
        f64::INFINITY
    };
    let within = format!(
        " for a week of {} mi or more",
        daniels_bands::UPPER_FROM_MILES
    );
    if max_run < share.min(band_share) {
        LongRunLimit {
            target: max_run,
            over: format!(
                "longer than the {} this plan's runs may take ({} minutes at easy pace, or the current \
                 volume's share)",
                volume_format::format_volume(method, max_run, plan.distance_unit),
                daniels_bands::MAX_RUN_SEC / SECONDS_PER_MINUTE as f64,
            ),
        }
    } else if band_share < share {
        LongRunLimit {
            target: band_share,
            over: format!(
                "{}% of its week, above the {}% limit{within}",
                rule_draft::percentage_above_limit(long.volume / week_volume, upper_share),
                rule_draft::whole_percent(upper_share),
            ),
        }
    } else {
        method_limit
    }
}

/// Rule 2's advisory on a long run whose easy running cannot take the cut.
fn long_run_advisory(
    method: &TrainingMethod,
    distance_unit: DistanceUnit,
    long: &ClassifiedWorkout,
    limit: &LongRunLimit,
    rest: f64,
    beyond: &str,
) -> RuleDraft {
    let target = limit.target;
    let mut draft = RuleDraft::new(
        &RuleIds::rule(2),
        &format!(
            "The long run on {} is {}.{beyond} Cutting its easy running can't bring it down to {}, so \
             restructure the run or add easy volume to the week.",
            date_format::format_short_date(long.date),
            limit.over,
            volume_format::format_volume(method, target, distance_unit),
        ),
        long_run_citation(method),
        None,
        None,
        Some(&format!(
            "long run {} on {}",
            volume_format::format_volume(method, long.volume, distance_unit),
            date_format::format_short_date(long.date),
        )),
        Some(&format!(
            "long run at most {}",
            volume_format::format_volume(method, target, distance_unit),
        )),
        Some(LONG_RUN_GROUP),
        vec![
            long.workout.id.to_string(),
            long.date.to_string(),
            format_decimal(method.long_run_max_share()).expect("a finite share"),
            volume_format::format_volume(method, rest, distance_unit),
        ],
    );
    draft.date = Some(long.date);
    draft.subject = Some(long.clone());
    draft
}

fn week_start(start: NaiveDate, week: i32) -> NaiveDate {
    start + Duration::weeks(i64::from(week))
}

/// The week indexes `plan`'s intent leaves out of week-to-week comparisons; none with
/// [`PlanIntent::NONE`].
fn exempt_weeks(input: &AnalysisInput, plan: &AnalysedPlan, start: NaiveDate) -> BTreeSet<i32> {
    input
        .plan_intent
        .exempt_week_indexes(start, plan.requested_start_date)
}

fn ceiling_citation(method: &TrainingMethod) -> &'static str {
    match method.id() {
        MethodId::Daniels => "Daniels' Running Formula ch. 4 (weekly mileage is the load every other limit is a share of)",
        MethodId::Singles => "Copeland, The Norwegian Singles Method ch. 4 (stay within the weekly volume the method outlines)",
    }
}

fn long_run_citation(method: &TrainingMethod) -> &'static str {
    match method.id() {
        MethodId::Daniels => {
            "Daniels' Running Formula ch. 4 (the long run as a capped share of weekly mileage)"
        }
        MethodId::Singles => {
            "Copeland, The Norwegian Singles Method ch. 2 (easy paces and the long run)"
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Weekday;

    use crate::constants::{FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M};
    use crate::folder_snapshot::FolderSnapshot;
    use crate::num::kotlin_round;
    use crate::plan_availability::PlanAvailability;
    use crate::plan_fixtures;
    use crate::plan_generator;
    use crate::plan_request::PlanRequest;
    use crate::plan_request_validator::{self, PlanValidation};
    use crate::plan_spec::PlanSpec;
    use crate::plan_type::PlanType;
    use crate::plan_workout::PlanWorkout;
    use crate::revisable::Revisable;
    use crate::rule_fixtures;
    use crate::suggestion::Suggestion;
    use crate::week_cards;
    use crate::workout_classifier;
    use crate::workout_model::{step_labels, LeafStep, RepeatBlock, StepIntensity, WorkoutDoc};

    /// A half and a marathon are longer than a low-volume athlete's week, a 5K and a 10K are not.
    const LOW_VOLUME_RACES: [f64; 4] = [FIVE_K_M, TEN_K_M, HALF_MARATHON_M, MARATHON_M];

    fn analyse(input: AnalysisInput, rule_id: &str) -> Vec<Suggestion> {
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == rule_id)
            .collect()
    }

    fn single<T>(items: Vec<T>) -> T {
        let mut items = items.into_iter();
        let first = items.next().expect("exactly one item");
        assert!(items.next().is_none(), "more than one item");
        first
    }

    /// The distance `s`'s single after-leaf carries, in meters, as the Kotlin `distance`.
    fn distance(s: &Suggestion) -> f64 {
        single(rule_fixtures::after_leaves(s))
            .distance_m
            .expect("a distance")
    }

    /// Weeks of two easy 3 mi runs and one long run of `longs` miles; ids are 10 × week + 1..3, the
    /// long run is 3.
    fn long_run_weeks(longs: &[f64]) -> AnalysedPlan {
        let workouts: Vec<PlanWorkout> = longs
            .iter()
            .enumerate()
            .flat_map(|(w, long)| {
                vec![
                    rule_fixtures::workout(
                        (10 * w) as i64 + 1,
                        7 * w as i32 + 1,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            3.0,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", (10 * w) as i64 + 1),
                    ),
                    rule_fixtures::workout(
                        (10 * w) as i64 + 2,
                        7 * w as i32 + 3,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            3.0,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", (10 * w) as i64 + 2),
                    ),
                    rule_fixtures::workout(
                        (10 * w) as i64 + 3,
                        7 * w as i32 + 6,
                        vec![StepNode::Leaf(rule_fixtures::long_mi(*long))],
                        &format!("Run {}", (10 * w) as i64 + 3),
                    ),
                ]
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// Four weeks with an exact `share` for the long run; enough flagged weeks to exceed the two
    /// exceptions.
    fn long_run_weeks_at_share(share: f64) -> AnalysedPlan {
        let total = 10.0;
        let long = total * share;
        let easy = (total - long) / 2.0;
        let workouts: Vec<PlanWorkout> = (0..4)
            .flat_map(|w| {
                vec![
                    rule_fixtures::workout(
                        (10 * w) as i64 + 1,
                        7 * w + 1,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            easy,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", (10 * w) as i64 + 1),
                    ),
                    rule_fixtures::workout(
                        (10 * w) as i64 + 2,
                        7 * w + 3,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            easy,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", (10 * w) as i64 + 2),
                    ),
                    rule_fixtures::workout(
                        (10 * w) as i64 + 3,
                        7 * w + 6,
                        vec![StepNode::Leaf(rule_fixtures::long_mi(long))],
                        &format!("Run {}", (10 * w) as i64 + 3),
                    ),
                ]
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// Week `w` (from [`rule_fixtures::start`]) of two easy runs of `easy` miles and a long run of
    /// `long` miles; ids 10 × w + 1..3.
    fn ramp_week(w: i32, easy: f64, long: f64) -> Vec<PlanWorkout> {
        vec![
            rule_fixtures::workout(
                (10 * w + 1) as i64,
                7 * w + 1,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    easy,
                    step_labels::EASY,
                ))],
                &format!("Run {}", (10 * w + 1) as i64),
            ),
            rule_fixtures::workout(
                (10 * w + 2) as i64,
                7 * w + 3,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    easy,
                    step_labels::EASY,
                ))],
                &format!("Run {}", (10 * w + 2) as i64),
            ),
            rule_fixtures::workout(
                (10 * w + 3) as i64,
                7 * w + 6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(long))],
                &format!("Run {}", (10 * w + 3) as i64),
            ),
        ]
    }

    /// A 3-run athlete at `current` miles a week (Daniels' per-session step is 1 mi) with a 6 mi
    /// longest recent run.
    fn ramp_input(plan: AnalysedPlan, current: f64) -> AnalysisInput {
        let base = rule_fixtures::input(Some(plan), rule_fixtures::start());
        AnalysisInput {
            runs_per_week: 3,
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(current)),
                recent_longest_run: Some(rule_fixtures::mi(6.0)),
                recent_runs: base.athlete_basis.recent_runs.clone(),
                ..Default::default()
            },
            ..base
        }
    }

    /// Week `week`'s volume once the changes of rule 1's week cards among `suggestions` are applied.
    fn cut_volume(plan: &AnalysedPlan, week: i32, suggestions: &[Suggestion]) -> f64 {
        plan.week_volume(week)
            - week_cards::week_edits(suggestions)
                .iter()
                .filter(|e| {
                    plan.workouts
                        .iter()
                        .find(|w| w.workout.id == e.workout_id)
                        .expect("a workout")
                        .week_index
                        == week
                })
                .map(|e| e.cut)
                .kotlin_sum()
    }

    /// Each run `suggestions`' week cards change, by id, with its volume after, in miles to a
    /// hundredth.
    fn miles_after(suggestions: &[Suggestion]) -> BTreeMap<i64, f64> {
        week_cards::week_edits(suggestions)
            .iter()
            .map(|e| {
                (
                    e.workout_id,
                    kotlin_round(e.volume_after / rule_fixtures::mi(1.0) * 100.0) / 100.0,
                )
            })
            .collect()
    }

    /// Weeks of `runs` equal easy runs each, totalling `miles` a week; ids are 10 × week + run.
    fn even_weeks(runs: i32, miles: &[f64]) -> AnalysedPlan {
        let workouts: Vec<PlanWorkout> = miles
            .iter()
            .enumerate()
            .flat_map(|(w, total)| {
                (1..=runs)
                    .map(move |r| {
                        rule_fixtures::workout(
                            (10 * w as i32 + r) as i64,
                            7 * w as i32 + r - 1,
                            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                                total / runs as f64,
                                step_labels::EASY,
                            ))],
                            &format!("Run {}", (10 * w as i32 + r) as i64),
                        )
                    })
                    .collect::<Vec<_>>()
            })
            .collect();
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// The week indexes `suggestions` cut, with each one's volume after its cuts.
    fn cut_weeks(plan: &AnalysedPlan, suggestions: &[Suggestion]) -> BTreeMap<i32, f64> {
        week_cards::week_edits(suggestions)
            .iter()
            .map(|e| {
                plan.workouts
                    .iter()
                    .find(|w| w.workout.id == e.workout_id)
                    .expect("a workout")
                    .week_index
            })
            .collect::<BTreeSet<i32>>()
            .into_iter()
            .map(|week| (week, cut_volume(plan, week, suggestions)))
            .collect()
    }

    /// `spec`'s generated plan as rule 1 reads it back from its folder, analysed on its first day;
    /// with `wire_paces`, each step paced at the whole-second band its workout text states, as
    /// intervals.icu reads it back.
    fn analysed_generated(spec: &PlanSpec, wire_paces: bool) -> AnalysisInput {
        let generated = plan_generator::generate(spec).expect("a validated spec generates a plan");
        let workouts: Vec<PlanWorkout> = generated
            .workouts
            .iter()
            .enumerate()
            .map(|(i, w)| {
                let steps = if wire_paces {
                    plan_fixtures::at_wire_paces(&w.steps)
                } else {
                    w.steps.clone()
                };
                PlanWorkout {
                    id: i as i64 + 1,
                    folder_id: rule_fixtures::FOLDER_ID,
                    day: w.day,
                    name: w.name.clone(),
                    description: Some(w.description.clone()),
                    doc: Some(WorkoutDoc { steps }),
                }
            })
            .collect();
        let folder = FolderSnapshot {
            id: rule_fixtures::FOLDER_ID,
            name: spec.name.clone(),
            start_date: Some(spec.folder_start()),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let plan = workout_classifier::classify(
            &folder,
            &workouts,
            &spec.method,
            spec.race_date(),
            &workout_classifier::labelled_paces(&workouts),
            Some(spec.start_date),
            false,
            DistanceUnit::MI,
            false,
        );
        AnalysisInput {
            runs_per_week: spec.runs_per_week,
            volume_ceiling: Some(spec.volume_ceiling),
            plan_intent: generated.intent.clone(),
            ..rule_fixtures::input(Some(plan), spec.folder_start())
        }
    }

    /// Rules 1, 2 and 5 on `request`'s generated plan, judged by the basis it was built from, find
    /// nothing.
    fn assert_no_volume_suggestions(request: &PlanRequest, case: &str) {
        let spec = match plan_request_validator::validate(request) {
            PlanValidation::Ok { spec } => spec,
            other => panic!("{case} does not validate: {other:?}"),
        };
        let analysis = AnalysisInput {
            plan_basis: Some(spec.basis.clone()),
            race_date: spec.race_date(),
            ..analysed_generated(&spec, false)
        };
        let volume_rules = [RuleIds::rule(1), RuleIds::rule(2), RuleIds::rule(5)];
        let reasons: Vec<String> = rules_engine::analyse(&analysis)
            .iter()
            .filter(|s| volume_rules.contains(&s.rule_id))
            .map(|s| s.reason.clone())
            .collect();
        assert!(reasons.is_empty(), "{case}: {reasons:?}");
    }

    #[test]
    fn over_the_ceiling_future_easy_runs_shrink_proportionally_to_it_none_below_the_minimum_others_untouched_ac_45(
    ) {
        let race = LeafStep::new(
            Some(step_labels::RACE),
            None,
            Some(5000.0),
            Some(DistanceUnit::KM),
            rule_fixtures::d_bands().t,
            StepIntensity::Interval,
        );
        // The 7 mi long run is within its share of the week once cut, so the easy runs alone take the cut.
        let daniels = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 1),
                ),
                rule_fixtures::workout(
                    2,
                    1,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    &format!("Run {}", 2),
                ),
                rule_fixtures::workout(
                    3,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 3),
                ),
                rule_fixtures::workout(5, 5, vec![StepNode::Leaf(race)], "Race 5K"),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(7.0))],
                    &format!("Run {}", 4),
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let ceiling = daniels.week_volume(0) - rule_fixtures::mi(1.5);
        let card = single(week_cards::week_cards(&analyse(
            AnalysisInput {
                volume_ceiling: Some(ceiling),
                ..rule_fixtures::input(Some(daniels.clone()), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        )));

        assert_eq!(
            vec![1, 3],
            card.week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            card.problem.as_deref(),
            Some("Weekly volume above the ceiling")
        );
        let mut distances = card.week_edits.iter().map(|e| {
            week_cards::week_edit_after_leaves(e)
                .into_iter()
                .next()
                .expect("a single leaf")
                .distance_m
                .expect("a distance")
        });
        let six = distances.next().expect("the six mi run");
        let three = distances.next().expect("the three mi run");
        assert!((six / three - 2.0).abs() <= 1e-9, "{six} / {three}");
        assert!(
            (ceiling - (daniels.week_volume(0) - rule_fixtures::mi(9.0) + six + three)).abs()
                <= 1e-6
        );
        assert!(three >= WeekSpreads::easy_floor(&rule_fixtures::danjels(), DistanceUnit::MI));

        // Singles: the 25 min run stops at the 20 min minimum and the 60 min runs share the rest of the 35 min cut; the
        // 40 min long run is within its share of the week, so it is untouched.
        let singles = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        25,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 1),
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 2),
                ),
                rule_fixtures::workout(
                    4,
                    4,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 4),
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        40,
                        step_labels::LONG,
                    ))],
                    &format!("Run {}", 3),
                ),
            ],
            rule_fixtures::singles(),
            None,
        );
        let singles_card = single(week_cards::week_cards(&analyse(
            AnalysisInput {
                volume_ceiling: Some(150.0 * 60.0),
                ..rule_fixtures::input(Some(singles), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        )));
        assert_eq!(
            vec![1, 2, 4],
            singles_card
                .week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        let minutes: Vec<Option<i32>> = singles_card
            .week_edits
            .iter()
            .map(|e| {
                week_cards::week_edit_after_leaves(e)
                    .into_iter()
                    .next()
                    .expect("a single leaf")
                    .duration_sec
            })
            .collect();
        assert_eq!(
            vec![
                Some(rule_fixtures::singles().easy_run_minimum() as i32),
                Some(45 * 60),
                Some(45 * 60)
            ],
            minutes
        );
    }

    #[test]
    fn when_the_floors_stop_the_cut_short_rule_1s_one_week_card_names_the_excess_left_ac_46() {
        // The 2 mi easy run is at the floor already; the 3 mi easy run and the 3 mi long run stop at it, 1 mi short.
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        2.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 1),
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 2),
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(3.0))],
                    &format!("Run {}", 3),
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let rule1 = analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(5.0)),
                ..rule_fixtures::input(Some(plan), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        );

        let card = single(rule1);
        assert!(card.target_workout_id.is_none());
        assert_eq!(
            vec![2, 3],
            card.week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        for edit in &card.week_edits {
            assert!(
                (edit.volume_after
                    - WeekSpreads::easy_floor(&rule_fixtures::danjels(), DistanceUnit::MI))
                .abs()
                    <= 1e-6
            );
        }
        assert!(
            card.reason.contains("That still leaves 1.0 mi over"),
            "{}",
            card.reason
        );
        assert!(
            card.reason.contains("Its easy runs are at 2.0 mi or less"),
            "{}",
            card.reason
        );
        assert_eq!(
            card.title.as_deref(),
            Some("Week of 1 Mar: 8.0 mi scheduled, 5.0 mi allowed")
        );
    }

    #[test]
    fn rule_1_cuts_only_what_runs_can_give_the_rest_from_other_runs_then_the_leftover_and_advisories_of_equal_weeks_differ_ac_46(
    ) {
        // Run 1 can give only its 1 mi top-level step (repeat blocks keep their size), so run 2 takes the rest. The 5 mi
        // long run is within its share of the 14.5 mi limit, so it keeps its length.
        fn week(run1: Vec<StepNode>, run2_miles: f64, long_miles: f64) -> AnalysedPlan {
            rule_fixtures::plan(
                &[
                    rule_fixtures::workout(1, 0, run1, &format!("Run {}", 1)),
                    rule_fixtures::workout(
                        2,
                        2,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            run2_miles,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", 2),
                    ),
                    rule_fixtures::workout(
                        3,
                        6,
                        vec![StepNode::Leaf(rule_fixtures::long_mi(long_miles))],
                        &format!("Run {}", 3),
                    ),
                ],
                rule_fixtures::danjels(),
                None,
            )
        }
        let blocked_reps = RepeatBlock {
            reps: 2,
            steps: vec![rule_fixtures::easy_mi(2.5, step_labels::EASY)],
        };
        let partly = single(analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(14.5)),
                ..rule_fixtures::input(
                    Some(week(
                        vec![
                            StepNode::Leaf(rule_fixtures::easy_mi(1.0, step_labels::EASY)),
                            StepNode::Repeat(blocked_reps.clone()),
                        ],
                        6.0,
                        5.0,
                    )),
                    rule_fixtures::start(),
                )
            },
            &RuleIds::rule(1),
        ));

        assert_eq!(
            vec![1, 2],
            partly
                .week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        // Its whole easy step goes, rather than staying as a 0 mi step.
        assert_eq!(
            vec![StepNode::Repeat(blocked_reps.clone())],
            partly.week_edits[0].after.steps.clone().expect("steps")
        );
        assert!(
            (week_cards::week_edit_after_leaves(&partly.week_edits[1])
                .into_iter()
                .next()
                .expect("a single leaf")
                .distance_m
                .expect("a distance")
                - rule_fixtures::mi(4.5))
            .abs()
                <= 1e-6
        );

        // Fully blocked run 1, a 2 mi run 2 already at the floor and a 2.5 mi long run that stops at it: 1 mi of the
        // 1.5 mi excess is left, stated on the same card.
        let stuck = single(analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(8.0)),
                ..rule_fixtures::input(
                    Some(week(vec![StepNode::Repeat(blocked_reps)], 2.0, 2.5)),
                    rule_fixtures::start(),
                )
            },
            &RuleIds::rule(1),
        ));
        assert_eq!(
            vec![3],
            stuck
                .week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        assert!(
            stuck.reason.contains("That still leaves 1.0 mi over"),
            "{}",
            stuck.reason
        );

        // Equal weeks with nothing to cut give one advisory each, told apart.
        let two_weeks = rule_fixtures::plan(
            &[0, 7]
                .into_iter()
                .flat_map(|d| {
                    vec![
                        rule_fixtures::workout(
                            (d + 1) as i64,
                            d,
                            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                                2.0,
                                step_labels::EASY,
                            ))],
                            &format!("Run {}", (d + 1) as i64),
                        ),
                        rule_fixtures::workout(
                            (d + 2) as i64,
                            d + 2,
                            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                                2.0,
                                step_labels::EASY,
                            ))],
                            &format!("Run {}", (d + 2) as i64),
                        ),
                        rule_fixtures::workout(
                            (d + 3) as i64,
                            d + 6,
                            vec![StepNode::Repeat(RepeatBlock {
                                reps: 3,
                                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
                            })],
                            &format!("Run {}", (d + 3) as i64),
                        ),
                    ]
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let advisories = analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(5.0)),
                ..rule_fixtures::input(Some(two_weeks), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        );
        assert_eq!(2, advisories.len(), "{advisories:?}");
        assert!(
            advisories.iter().all(|s| s.action.is_none()
                && s.week_edits.is_empty()
                && s.target_workout_id.is_none()),
            "{advisories:?}"
        );
        assert_eq!(
            2,
            advisories
                .iter()
                .map(|s| s.fingerprint.clone())
                .collect::<BTreeSet<_>>()
                .len()
        );
    }

    #[test]
    fn a_week_exactly_at_the_ceiling_or_no_ceiling_gives_no_rule_1_suggestion_ac_47() {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 1),
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 2),
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(5.0))],
                    &format!("Run {}", 3),
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        assert!(analyse(
            AnalysisInput {
                volume_ceiling: Some(plan.week_volume(0)),
                ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        )
        .is_empty());
        assert!(analyse(
            rule_fixtures::input(Some(plan), rule_fixtures::start()),
            &RuleIds::rule(1),
        )
        .is_empty());
    }

    #[test]
    fn a_rise_the_progression_rule_allows_at_or_under_the_ceiling_is_no_rule_1_violation_ac_76() {
        // 15 mi, then 18 mi: one mile per weekly run over 3 runs.
        let plan = rule_fixtures::plan(
            &[ramp_week(0, 5.0, 5.0), ramp_week(1, 6.0, 6.0)].concat(),
            rule_fixtures::danjels(),
            None,
        );

        assert!(analyse(ramp_input(plan.clone(), 15.0), &RuleIds::rule(1)).is_empty());
        assert!(analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(18.0)),
                ..ramp_input(plan, 15.0)
            },
            &RuleIds::rule(1),
        )
        .is_empty());
    }

    #[test]
    fn a_rise_past_the_progression_rule_is_cut_to_the_previous_week_plus_the_allowed_rise_or_the_ceiling_below_it_ac_77(
    ) {
        // 15 mi, then 24 mi: 15 + 3 runs x 1 mi = 18 mi is the most allowed; the rounding tolerance only decides whether a
        // week is over, never where it is cut to.
        let plan = rule_fixtures::plan(
            &[ramp_week(0, 5.0, 5.0), ramp_week(1, 8.0, 8.0)].concat(),
            rule_fixtures::danjels(),
            None,
        );

        // Its 8 mi runs are also past the 7 mi per-run limit; those advisories are left out here.
        let cuts = analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(30.0)),
                ..ramp_input(plan.clone(), 15.0)
            },
            &RuleIds::rule(1),
        );
        let card = single(week_cards::week_cards(&cuts));

        // The easy runs share the cut, and the long run gives enough with them to stay within 35% of the 18 mi week.
        assert_eq!(
            BTreeMap::from([(11, 5.9), (12, 5.8), (13, 6.3)]),
            miles_after(&cuts)
        );
        assert!((rule_fixtures::mi(15.0 + 3.0 * 1.0) - cut_volume(&plan, 1, &cuts)).abs() <= 1e-6);
        assert!(
            card.reason
                .contains("weekly level going in is 15.0 mi, and the progression rule allows one step up of 3.0 mi"),
            "{}",
            card.reason
        );

        let to_ceiling = analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(17.0)),
                ..ramp_input(plan.clone(), 15.0)
            },
            &RuleIds::rule(1),
        );
        assert!((rule_fixtures::mi(17.0) - cut_volume(&plan, 1, &to_ceiling)).abs() <= 1e-6);
        assert_eq!(
            BTreeMap::from([(11, 5.6), (12, 5.5), (13, 5.9)]),
            miles_after(&to_ceiling)
        );
        let to_ceiling_card = single(week_cards::week_cards(&to_ceiling));
        assert!(
            to_ceiling_card.reason.contains("17.0 mi ceiling"),
            "{}",
            to_ceiling_card.reason
        );
    }

    #[test]
    fn a_week_within_the_allowed_rise_but_over_the_ceiling_is_a_rule_1_violation_ac_78() {
        let plan = rule_fixtures::plan(
            &[ramp_week(0, 5.0, 5.0), ramp_week(1, 6.0, 6.0)].concat(),
            rule_fixtures::danjels(),
            None,
        );

        let cuts = analyse(
            AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(17.0)),
                ..ramp_input(plan.clone(), 15.0)
            },
            &RuleIds::rule(1),
        );

        assert_eq!(1, week_cards::week_cards(&cuts).len(), "{cuts:?}");
        assert!((rule_fixtures::mi(17.0) - cut_volume(&plan, 1, &cuts)).abs() <= 1e-6);
        assert_eq!(
            BTreeMap::from([(11, 5.6), (12, 5.5), (13, 5.9)]),
            miles_after(&cuts)
        );
    }

    #[test]
    fn the_rise_into_full_week_1_is_measured_from_the_lead_in_as_if_it_had_every_weekly_run_and_races_never_count(
    ) {
        // A Thursday start: the lead-in has two 4 mi runs, 8 mi, which over 3 weekly runs is 12 mi; week 1 is 15 mi.
        let lead_in = vec![
            rule_fixtures::workout(
                1,
                4,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    4.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 1),
            ),
            rule_fixtures::workout(
                2,
                6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(4.0))],
                &format!("Run {}", 2),
            ),
        ];
        let mut plan = rule_fixtures::plan(
            &[lead_in, ramp_week(1, 5.0, 5.0)].concat(),
            rule_fixtures::danjels(),
            None,
        );
        plan.requested_start_date = Some(rule_fixtures::start() + Duration::days(3));
        let race = LeafStep::new(
            Some(step_labels::RACE),
            None,
            Some(rule_fixtures::mi(26.2)),
            Some(DistanceUnit::MI),
            rule_fixtures::d_bands().m,
            StepIntensity::Interval,
        );
        let mut race_week_workouts = ramp_week(0, 5.0, 5.0);
        let week1 = ramp_week(1, 3.0, 3.0);
        race_week_workouts.extend(week1[..week1.len() - 1].iter().cloned());
        race_week_workouts.push(rule_fixtures::workout(
            13,
            13,
            vec![StepNode::Leaf(race)],
            "Marathon",
        ));
        let race_week = rule_fixtures::plan(&race_week_workouts, rule_fixtures::danjels(), None);

        assert_eq!(1, plan.lead_in_weeks());
        assert!(analyse(ramp_input(plan.clone(), 12.0), &RuleIds::rule(1)).is_empty());
        // From 10 mi, the lead-in's 12 mi rate is a rise, so week 1 must hold it: cut to 12 mi.
        let after_lead_in = analyse(ramp_input(plan.clone(), 10.0), &RuleIds::rule(1));
        assert!((rule_fixtures::mi(12.0) - cut_volume(&plan, 1, &after_lead_in)).abs() <= 1e-6);
        assert_eq!(
            BTreeMap::from([(11, 3.9), (12, 3.9), (13, 4.2)]),
            miles_after(&after_lead_in)
        );
        let lead_in_card = single(week_cards::week_cards(&after_lead_in));
        assert!(
            lead_in_card
                .reason
                .contains("weekly level going in is 12.0 mi, and the progression rule holds"),
            "{}",
            lead_in_card.reason
        );
        // Read as a full week, the same 8 mi is under the 10 mi level, so week 1 may rise one step from it: 13 mi. A week
        // walked from a basis rises from the larger of the week before and its level going in, so the 8 mi week, a dip
        // under the level, holds it to no less (build-rise cap, user review 2026-12-14).
        let full_week = {
            let mut full = plan.clone();
            full.requested_start_date = None;
            full
        };
        let after_full_week = analyse(ramp_input(full_week.clone(), 10.0), &RuleIds::rule(1));
        assert!(
            (rule_fixtures::mi(13.0) - cut_volume(&full_week, 1, &after_full_week)).abs() <= 1e-6
        );
        assert_eq!(
            BTreeMap::from([(11, 4.3), (12, 4.2), (13, 4.5)]),
            miles_after(&after_full_week)
        );
        let full_week_card = single(week_cards::week_cards(&after_full_week));
        assert!(
            full_week_card.reason.contains(
                "weekly level going in is 10.0 mi, and the progression rule allows one step up of 3.0 mi"
            ),
            "{}",
            full_week_card.reason
        );
        assert!(analyse(ramp_input(race_week, 15.0), &RuleIds::rule(1)).is_empty());
    }

    #[test]
    fn an_external_plan_rising_a_step_every_week_is_cut_back_to_the_held_level_holds_included_ac_77(
    ) {
        // 5 runs from 20 mi: one 5 mi step is allowed at once, then 25 mi is held 4 weeks.
        let plan = even_weeks(5, &[20.0, 25.0, 30.0, 35.0]);
        let athlete = AnalysisInput {
            runs_per_week: 5,
            athlete_basis: ProgressionBasis {
                current_volume: Some(rule_fixtures::mi(20.0)),
                ..Default::default()
            },
            ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
        };

        let cuts = cut_weeks(&plan, &analyse(athlete.clone(), &RuleIds::rule(1)));

        assert_eq!(BTreeSet::from([2, 3]), cuts.keys().copied().collect());
        for volume in cuts.values() {
            assert!((volume - rule_fixtures::mi(25.0)).abs() <= 1e-6);
        }
        // A plan built from 20 mi holds it for 4 weeks, so a stored basis cuts every later week back to it.
        let built = cut_weeks(
            &plan,
            &analyse(
                AnalysisInput {
                    plan_basis: Some(ProgressionBasis {
                        current_volume: Some(rule_fixtures::mi(20.0)),
                        ..Default::default()
                    }),
                    ..athlete.clone()
                },
                &RuleIds::rule(1),
            ),
        );
        assert_eq!(BTreeSet::from([1, 2, 3]), built.keys().copied().collect());
        for volume in built.values() {
            assert!((volume - rule_fixtures::mi(20.0)).abs() <= 1e-6);
        }
    }

    #[test]
    fn a_daniels_week_passes_up_to_the_rounding_tolerance_over_its_allowed_rise_and_is_cut_just_past_it(
    ) {
        let tolerance =
            progression_rule::rounding_tolerance(rule_fixtures::danjels().volume_unit());
        // 15 mi, then 18 mi plus the tolerance: the easy runs share it.
        let at_tolerance = rule_fixtures::plan(
            &[
                ramp_week(0, 5.0, 5.0),
                ramp_week(1, 6.0 + tolerance / rule_fixtures::mi(2.0), 6.0),
            ]
            .concat(),
            rule_fixtures::danjels(),
            None,
        );
        let past = rule_fixtures::plan(
            &[
                ramp_week(0, 5.0, 5.0),
                ramp_week(
                    1,
                    6.0 + (tolerance + rule_fixtures::mi(0.02)) / rule_fixtures::mi(2.0),
                    6.0,
                ),
            ]
            .concat(),
            rule_fixtures::danjels(),
            None,
        );

        assert!(week_cards::week_cards(&analyse(
            ramp_input(at_tolerance, 15.0),
            &RuleIds::rule(1)
        ))
        .is_empty());
        let cuts = analyse(ramp_input(past.clone(), 15.0), &RuleIds::rule(1));
        assert!((rule_fixtures::mi(18.0) - cut_volume(&past, 1, &cuts)).abs() <= 1e-6);
    }

    #[test]
    fn a_singles_week_past_its_allowed_rise_by_more_than_the_rounding_tolerance_or_by_a_step_is_cut_to_the_rise(
    ) {
        // 3 runs of 40 min, then 3 equal easy runs: from 120 min, 3 runs may add one per-session step each.
        fn singles_weeks(week1_minutes: i32) -> AnalysedPlan {
            let mut workouts: Vec<PlanWorkout> = (1..=3)
                .map(|it| {
                    rule_fixtures::workout(
                        it as i64,
                        it * 2 - 2,
                        vec![StepNode::Leaf(rule_fixtures::easy_min(
                            40,
                            step_labels::EASY,
                        ))],
                        &format!("Run {}", it as i64),
                    )
                })
                .collect();
            workouts.extend((1..=3).map(|it| {
                rule_fixtures::workout(
                    10 + it as i64,
                    7 + it * 2 - 2,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        week1_minutes / 3,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 10 + it as i64),
                )
            }));
            rule_fixtures::plan(&workouts, rule_fixtures::singles(), None)
        }
        let step = progression_rule::per_session_step(
            rule_fixtures::singles().volume_unit(),
            singles_weeks(120)
                .paces
                .get(&Zone::E)
                .map(|band| band.fast_sec_per_mi),
        );
        let step_minutes = (step / 60.0) as i32;
        let tolerance =
            progression_rule::rounding_tolerance(rule_fixtures::singles().volume_unit());
        // The step is a whole number of minutes larger than the tolerance, so a step past the rise is never inside it.
        assert!(step > tolerance, "{step}");

        fn cut_to(week1_minutes: i32) -> Option<f64> {
            let plan = singles_weeks(week1_minutes);
            let athlete = AnalysisInput {
                runs_per_week: 3,
                athlete_basis: ProgressionBasis {
                    current_volume: Some(120.0 * 60.0),
                    ..Default::default()
                },
                ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
            };
            let cuts = week_cards::week_edits(&analyse(athlete, &RuleIds::rule(1)));
            if cuts.is_empty() {
                return None;
            }
            Some(
                plan.week_volume(1)
                    - cuts
                        .iter()
                        .map(|e| {
                            60.0 * (week1_minutes / 3) as f64
                                - week_cards::week_edit_after_leaves(e)
                                    .into_iter()
                                    .next()
                                    .expect("a single leaf")
                                    .duration_sec
                                    .expect("a duration") as f64
                        })
                        .kotlin_sum(),
            )
        }
        let allowed = 120 + 3 * step_minutes;

        assert!(cut_to(allowed).is_none());
        assert!((cut_to(allowed + 3).expect("a cut") - allowed as f64 * 60.0).abs() <= 1.0);
        assert!(
            (cut_to(allowed + 3 * step_minutes).expect("a cut") - allowed as f64 * 60.0).abs()
                <= 1.0
        );
    }

    #[test]
    fn with_no_current_volume_a_run_past_the_longest_earlier_plan_run_plus_one_step_still_gets_an_advisory(
    ) {
        // Long runs of 10, 11 and 18 mi for an athlete with no recent runs: the first week sets the baseline.
        let plan = rule_fixtures::plan(
            &[
                ramp_week(0, 4.0, 10.0),
                ramp_week(1, 3.5, 11.0),
                ramp_week(2, 1.0, 18.0),
            ]
            .concat(),
            rule_fixtures::danjels(),
            None,
        );

        let advisories: Vec<Suggestion> = analyse(
            AnalysisInput {
                runs_per_week: 3,
                ..rule_fixtures::input(Some(plan), rule_fixtures::start())
            },
            &RuleIds::rule(1),
        )
        .into_iter()
        .filter(|s| s.reason.contains("longer than"))
        .collect();

        let advisory = single(advisories);
        assert!(
            advisory.reason.contains("Run 23")
                && advisory.reason.contains("18.0 mi")
                && advisory.reason.contains("12.0 mi"),
            "{}",
            advisory.reason
        );
    }

    #[test]
    fn a_single_run_past_the_per_run_limit_gets_one_advisory_naming_it_its_length_and_the_limit_and_is_never_cut_ac_79(
    ) {
        // 15 mi with a 9 mi long run, against a 6 mi longest recent run: at most 7 mi.
        let plan = rule_fixtures::plan(&ramp_week(0, 3.0, 9.0), rule_fixtures::danjels(), None);

        let rule1 = analyse(ramp_input(plan, 15.0), &RuleIds::rule(1));

        let advisory = single(rule1);
        assert!(advisory.target_workout_id.is_none());
        assert!(!advisory.writable);
        assert!(
            advisory.reason.contains("Run 3")
                && advisory.reason.contains("9.0 mi")
                && advisory.reason.contains("7.0 mi"),
            "{}",
            advisory.reason
        );
    }

    #[test]
    fn the_generators_own_plans_give_no_rule_1_suggestion_from_any_start_weekday_runs_a_week_or_length_ac_76(
    ) {
        for method in [rule_fixtures::danjels(), rule_fixtures::singles()] {
            // The marathon-capable athlete, whom every grid case fits.
            let current = plan_fixtures::athlete_volume(&method);
            let longest = plan_fixtures::athlete_longest_run(&method);
            for runs in 3..=7 {
                for weeks in [8, 20] {
                    let base = plan_fixtures::ramp_spec(
                        current,
                        Some(longest),
                        runs,
                        plan_fixtures::GENEROUS_CEILING,
                        weeks,
                        &method,
                        false,
                    );
                    let variants = vec![
                        base.clone(),
                        PlanSpec {
                            volume_ceiling: plan_generator::safe_ramp_peak(&base)
                                - progression_rule::volume_step(method.volume_unit()),
                            ..base.clone()
                        },
                        // AC 67: a typed current volume and no recent run.
                        plan_fixtures::spec_with_basis(&base, |basis| ProgressionBasis {
                            current_volume_edited: true,
                            recent_longest_run: None,
                            ..basis.clone()
                        }),
                    ];
                    for variant in variants {
                        plan_fixtures::for_each_start_weekday(&variant, |spec| {
                            let analysis = AnalysisInput {
                                plan_basis: Some(spec.basis.clone()),
                                ..analysed_generated(spec, false)
                            };
                            let reasons: Vec<String> = analyse(analysis, &RuleIds::rule(1))
                                .iter()
                                .map(|s| s.reason.clone())
                                .collect();
                            assert!(
                                reasons.is_empty(),
                                "{:?} {runs} {weeks} {spec:?}: {reasons:?}",
                                method.id()
                            );
                        });
                    }
                }
            }
        }
    }

    #[test]
    fn a_generated_low_volume_plan_to_any_race_from_every_start_weekday_gives_no_rule_1_2_or_5_suggestion_cor_2_cor_3_test_8(
    ) {
        for method in [rule_fixtures::danjels(), rule_fixtures::singles()] {
            for miles in [5, 8] {
                for runs in [3, 5] {
                    for race in LOW_VOLUME_RACES {
                        for day in [
                            Weekday::Mon,
                            Weekday::Tue,
                            Weekday::Wed,
                            Weekday::Thu,
                            Weekday::Fri,
                            Weekday::Sat,
                            Weekday::Sun,
                        ] {
                            let request = plan_fixtures::request_at_miles(
                                &method, miles, 16, runs, race, day,
                            );
                            assert_no_volume_suggestions(
                                &request,
                                &format!(
                                    "{:?} {miles} mi runs={runs} {race} m from {day:?}",
                                    method.id()
                                ),
                            );
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn a_lead_in_kept_at_a_runs_share_of_week_1_the_minimum_or_more_gives_no_rule_1_2_or_5_suggestion_rr_1(
    ) {
        // A run's share of week 1 is exactly the minimum in the first three (1 mi, 20 min, 20 min), above it in the rest.
        let cases = [
            (rule_fixtures::danjels(), (5, 5)),
            (rule_fixtures::singles(), (6, 3)),
            (rule_fixtures::singles(), (8, 4)),
            (rule_fixtures::danjels(), (8, 3)),
            (rule_fixtures::singles(), (8, 3)),
        ];
        for (method, case) in cases {
            let (miles, runs) = case;
            for day in [
                Weekday::Tue,
                Weekday::Wed,
                Weekday::Thu,
                Weekday::Fri,
                Weekday::Sat,
                Weekday::Sun,
            ] {
                let request =
                    plan_fixtures::request_at_miles(&method, miles, 16, runs, FIVE_K_M, day);
                let label = format!("{:?} {miles} mi runs={runs} from {day:?}", method.id());
                let spec = match plan_request_validator::validate(&request) {
                    PlanValidation::Ok { spec } => spec,
                    _ => panic!("{label} does not validate"),
                };
                assert!(
                    plan_generator::generate(&spec)
                        .expect("a validated spec generates a plan")
                        .workouts
                        .iter()
                        .any(|w| w.week_index == 0),
                    "{label} keeps a lead-in run"
                );
                assert_no_volume_suggestions(&request, &label);
            }
        }
    }

    #[test]
    fn a_25_mi_a_week_marathoners_plan_at_the_default_or_a_typed_30_mi_ceiling_gives_no_rule_1_2_or_5_suggestion_cor_3(
    ) {
        for method in [rule_fixtures::danjels(), rule_fixtures::singles()] {
            for day in [Weekday::Mon, Weekday::Thu] {
                let request = plan_fixtures::request_at_miles(&method, 25, 16, 5, MARATHON_M, day);
                assert_no_volume_suggestions(
                    &request,
                    &format!("{:?} 25 mi from {day:?}", method.id()),
                );
                if method.id() == MethodId::Daniels {
                    // Race week is the marathon alone, longer than the last training week and the ceiling: the ceiling
                    // and the taper hold its easy running, as the generator does.
                    assert_no_volume_suggestions(
                        &PlanRequest {
                            volume_ceiling: Some(rule_fixtures::mi(30.0)),
                            ..request
                        },
                        &format!("{:?} 25 mi, 30 mi ceiling, from {day:?}", method.id()),
                    );
                }
            }
        }
    }

    #[test]
    fn a_race_longer_than_the_current_week_is_left_out_of_rule_1s_ceiling_a_shorter_one_is_not_and_rule_5_always_leaves_it_out(
    ) {
        let marathon = LeafStep::new(
            Some(step_labels::RACE),
            None,
            Some(MARATHON_M),
            Some(DistanceUnit::KM),
            rule_fixtures::d_bands().t,
            StepIntensity::Interval,
        );
        // A 24 mi peak three weeks before race week, then 22 and 20 mi; race week is a 2 mi shakeout and the marathon.
        let weeks = [20.0, 24.0, 22.0, 20.0];
        let mut workouts: Vec<PlanWorkout> = weeks
            .iter()
            .enumerate()
            .map(|(w, miles)| {
                rule_fixtures::workout(
                    (w + 1) as i64,
                    7 * w as i32,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        *miles,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", w + 1),
                )
            })
            .collect();
        workouts.push(rule_fixtures::workout(
            10,
            7 * weeks.len() as i32 + 1,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                2.0,
                step_labels::EASY,
            ))],
            "Run 10",
        ));
        workouts.push(rule_fixtures::workout(
            11,
            7 * weeks.len() as i32 + 5,
            vec![StepNode::Leaf(marathon)],
            "Run 11",
        ));
        let plan = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);
        let race_date = rule_fixtures::start() + Duration::days((7 * weeks.len() + 5) as i64);

        // Rule 1's ceiling drafts and rule 5's advisory for an athlete whose current week is [current] miles.
        fn flags(plan: &AnalysedPlan, race_date: NaiveDate, current: f64) -> Vec<String> {
            let input = AnalysisInput {
                volume_ceiling: Some(rule_fixtures::mi(25.0)),
                race_date: Some(race_date),
                athlete_basis: ProgressionBasis {
                    current_volume: Some(rule_fixtures::mi(current)),
                    ..Default::default()
                },
                ..rule_fixtures::input(Some(plan.clone()), rule_fixtures::start())
            };
            let suggestions = rules_engine::analyse(&input);
            let mut ids: Vec<String> = suggestions
                .iter()
                .filter(|s| s.rule_id == RuleIds::rule(1) && s.reason.contains("ceiling"))
                .map(|s| s.rule_id.clone())
                .collect();
            let mut seen = BTreeSet::new();
            ids.retain(|id| seen.insert(id.clone()));
            ids.extend(
                suggestions
                    .iter()
                    .filter(|s| s.rule_id == RuleIds::rule(5))
                    .map(|s| s.rule_id.clone()),
            );
            ids
        }

        assert!(flags(&plan, race_date, 20.0).is_empty());
        // Rule 5 judges race week by its training, the 2 mi shakeout, whatever the race (COR-1).
        assert_eq!(vec![RuleIds::rule(1)], flags(&plan, race_date, 30.0));
    }

    #[test]
    fn qa_3_a_generated_plan_peaking_at_its_ceiling_read_back_at_its_written_paces_gets_no_rule_1_cut(
    ) {
        // A 27.6 mi a week runner's 13-week Daniels 10K at the default ceiling: the peak weeks sit exactly on the ceiling,
        // and their strides and recoveries, timed steps, measure a hair longer at the text's whole-second paces.
        let base = plan_fixtures::request(
            &rule_fixtures::danjels(),
            13,
            5,
            &BTreeSet::new(),
            Weekday::Sun,
            TEN_K_M,
            Weekday::Sat,
            None,
            Some(plan_fixtures::five_k_anchor()),
            Some(rule_fixtures::mi(27.55)),
            Some(rule_fixtures::mi(8.0)),
            Some(3),
            &PlanAvailability::none(),
            &BTreeMap::new(),
            PlanType::Race,
            None,
            None,
            None,
        );
        let spec = plan_fixtures::spec(&PlanRequest {
            volume_ceiling: plan_request_validator::default_ceiling(&base),
            ..base
        });
        let ceiling = spec.volume_ceiling;
        let analysis = AnalysisInput {
            plan_basis: Some(spec.basis.clone()),
            race_date: spec.race_date(),
            ..analysed_generated(&spec, true)
        };
        let plan = analysis.plan.clone().expect("a plan");
        assert!(
            (0..plan.week_count()).any(|week| plan.week_volume(week) > ceiling),
            "the read-back peak passes the ceiling by a hair"
        );
        let reasons: Vec<String> = analyse(analysis, &RuleIds::rule(1))
            .iter()
            .map(|s| s.reason.clone())
            .collect();
        assert_eq!(Vec::<String>::new(), reasons);
    }

    #[test]
    fn qa_3_rule_1s_cut_names_the_week_by_its_weekday_and_date_and_how_far_over_the_ceiling_it_is()
    {
        // 12 mi of easy running and a 10 mi long run against a 20 mi ceiling: 2.0 mi over.
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(10.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );

        let input = AnalysisInput {
            volume_ceiling: Some(rule_fixtures::mi(20.0)),
            ..rule_fixtures::input(Some(plan), rule_fixtures::start())
        };
        let suggestions = analyse(input, &RuleIds::rule(1));
        let cut = suggestions.first().expect("a cut");

        assert!(
            cut.reason.starts_with(
                "Week of Mon 1 Mar has 22.0 mi scheduled, 2.0 mi over the 20.0 mi ceiling"
            ),
            "{}",
            cut.reason
        );
        assert!(
            !cut.reason
                .contains(rule_fixtures::start().to_string().as_str()),
            "{}",
            cut.reason
        );
    }

    #[test]
    fn a_generated_plan_is_judged_by_the_basis_it_was_built_from_not_by_the_athletes_history_read_since(
    ) {
        // Built from a typed 30 mi a week; the athlete's history now shows 20 mi.
        let built = plan_fixtures::ramp_spec(
            rule_fixtures::mi(30.0),
            Some(rule_fixtures::mi(10.0)),
            5,
            plan_fixtures::GENEROUS_CEILING,
            16,
            &rule_fixtures::danjels(),
            true,
        );
        let history = ProgressionBasis {
            current_volume: Some(rule_fixtures::mi(20.0)),
            recent_longest_run: Some(rule_fixtures::mi(5.0)),
            ..Default::default()
        };
        let analysis = AnalysisInput {
            athlete_basis: history,
            ..analysed_generated(&built, false)
        };
        let judged = AnalysisInput {
            plan_basis: Some(built.basis.clone()),
            ..analysis.clone()
        };
        let reasons: Vec<String> = analyse(judged, &RuleIds::rule(1))
            .iter()
            .map(|s| s.reason.clone())
            .collect();
        assert_eq!(Vec::<String>::new(), reasons);
        assert!(!analyse(analysis, &RuleIds::rule(1)).is_empty());
    }

    #[test]
    fn rule_2_shortens_long_runs_in_flagged_future_weeks_to_cap_x_rest_over_1_minus_cap_ac_48() {
        let cap = rule_fixtures::danjels().long_run_max_share();
        // Rounded down to a whole tenth of a mile, so the proposed text reads as its title.
        let target = (cap * 6.0 / (1.0 - cap) * 10.0).floor() / 10.0 * METERS_PER_MILE;
        // Weeks 0-3 over 35%: weeks 0 and 2 are the exceptions, so 1 and 3 are flagged.
        let four_over = long_run_weeks(&[6.0, 6.0, 6.0, 6.0, 3.0]);
        let flagged = analyse(
            rule_fixtures::input(Some(four_over.clone()), rule_fixtures::start()),
            &RuleIds::rule(2),
        );

        let ids: Vec<Option<i64>> = flagged.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(13), Some(33)], ids);
        for s in &flagged {
            assert!((target - distance(s)).abs() <= 1e-6);
        }
        let later = analyse(
            rule_fixtures::input(Some(four_over), rule_fixtures::start() + Duration::days(14)),
            &RuleIds::rule(2),
        );
        let later_ids: Vec<Option<i64>> = later.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(33)], later_ids);

        // Two consecutive weeks over: only the first can be an exception.
        let consecutive = analyse(
            rule_fixtures::input(
                Some(long_run_weeks(&[6.0, 6.0, 3.0, 3.0])),
                rule_fixtures::start(),
            ),
            &RuleIds::rule(2),
        );
        let consecutive_ids: Vec<Option<i64>> =
            consecutive.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(13)], consecutive_ids);
    }

    #[test]
    fn rule_2_reasons_round_shares_to_whole_percentages_except_when_that_would_hide_the_breach() {
        let ordinary = analyse(
            rule_fixtures::input(
                Some(long_run_weeks_at_share(0.3943)),
                rule_fixtures::start(),
            ),
            &RuleIds::rule(2),
        );
        let near_limit = analyse(
            rule_fixtures::input(Some(long_run_weeks_at_share(0.354)), rule_fixtures::start()),
            &RuleIds::rule(2),
        );

        assert!(!ordinary.is_empty());
        assert!(
            ordinary
                .iter()
                .all(|s| s.reason.contains("39% of its week, above the 35% limit")),
            "{:?}",
            ordinary
        );
        assert!(!near_limit.is_empty());
        assert!(
            near_limit
                .iter()
                .all(|s| s.reason.contains("35.4% of its week, above the 35% limit")),
            "{:?}",
            near_limit
        );
    }

    #[test]
    fn rule_2_gives_an_advisory_not_a_writable_edit_when_easy_running_cannot_cover_the_cut_ac_48() {
        // Week 1's 6 mi long run has only 1 mi of top-level easy running; the cap needs about 2.8 mi off.
        let reps = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(1.0, step_labels::EASY)),
            StepNode::Repeat(RepeatBlock {
                reps: 5,
                steps: vec![rule_fixtures::easy_mi(1.0, step_labels::EASY)],
            }),
        ];
        let partly = rule_fixtures::plan(
            &long_run_weeks(&[6.0, 6.0, 6.0, 6.0, 3.0])
                .workouts
                .iter()
                .map(|classified| {
                    if classified.workout.id == 13 {
                        PlanWorkout {
                            doc: Some(WorkoutDoc {
                                steps: reps.clone(),
                            }),
                            ..classified.workout.clone()
                        }
                    } else {
                        classified.workout.clone()
                    }
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let result = analyse(
            rule_fixtures::input(Some(partly), rule_fixtures::start()),
            &RuleIds::rule(2),
        );
        let ids: Vec<Option<i64>> = result.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(33), None], ids);
        assert!(!result.last().expect("a suggestion").writable);
        assert!(result.last().expect("a suggestion").current_value.is_some());

        // Weeks of a long run alone have a 0 mi target: an advisory, never a 0 mi run.
        let alone = rule_fixtures::plan(
            &(0..3i64)
                .map(|it| {
                    rule_fixtures::workout(
                        it + 1,
                        (7 * it + 6) as i32,
                        vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                        &format!("Run {}", it + 1),
                    )
                })
                .collect::<Vec<_>>(),
            rule_fixtures::danjels(),
            None,
        );
        let flagged = single(analyse(
            rule_fixtures::input(Some(alone), rule_fixtures::start()),
            &RuleIds::rule(2),
        ));
        assert!(flagged.target_workout_id.is_none());
        assert!(
            flagged.reason.contains(
                date_format::format_short_date(rule_fixtures::start() + Duration::days(13))
                    .as_str()
            ),
            "{}",
            flagged.reason
        );
    }

    #[test]
    fn at_most_two_non_consecutive_long_run_weeks_over_35_percent_give_no_rule_2_suggestion_ac_49()
    {
        assert!(analyse(
            rule_fixtures::input(
                Some(long_run_weeks(&[6.0, 3.0, 6.0, 3.0, 3.0])),
                rule_fixtures::start(),
            ),
            &RuleIds::rule(2),
        )
        .is_empty());
    }

    #[test]
    fn volume_above_the_week_3_before_race_week_or_not_descending_after_it_gives_one_advisory_a_tie_none_ac_57(
    ) {
        let race_date = rule_fixtures::start() + Duration::days(4 * 7 + 5);

        fn rule5(miles: &[f64], race_date: NaiveDate) -> Vec<Suggestion> {
            let plan = rule_fixtures::plan(
                &miles
                    .iter()
                    .enumerate()
                    .map(|(w, m)| {
                        rule_fixtures::workout(
                            (w + 1) as i64,
                            (7 * w) as i32,
                            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                                *m,
                                step_labels::EASY,
                            ))],
                            &format!("Run {}", w + 1),
                        )
                    })
                    .collect::<Vec<_>>(),
                rule_fixtures::danjels(),
                None,
            );
            let input = AnalysisInput {
                race_date: Some(race_date),
                ..rule_fixtures::input(Some(plan), rule_fixtures::start())
            };
            analyse(input, &RuleIds::rule(5))
        }

        assert!(rule5(&[8.0, 10.0, 9.0, 8.0, 3.0], race_date).is_empty());
        assert!(rule5(&[10.0, 10.0, 9.0, 8.0, 3.0], race_date).is_empty());
        assert!(single(rule5(&[11.0, 10.0, 9.0, 8.0, 3.0], race_date))
            .target_workout_id
            .is_none());
        assert_eq!(1, rule5(&[8.0, 10.0, 10.0, 8.0, 3.0], race_date).len());
    }

    /// Mirrors `VolumeRulesCommonTest.kt`'s `only current and future weeks receive ceiling cuts`.
    ///
    /// The Kotlin file builds its `AnalysisInput` from the data class's own defaults (an empty
    /// `athleteBasis`, `activitiesFrom = start`), not the fixture's spike baseline, so this is the full
    /// literal rather than a struct update over `rule_fixtures::input`.
    #[test]
    fn only_current_and_future_weeks_receive_ceiling_cuts() {
        let start = rule_fixtures::start();
        let today = NaiveDate::from_ymd_opt(2027, 3, 8).expect("a real date");

        fn run(id: i64, day: i32) -> PlanWorkout {
            PlanWorkout {
                id,
                folder_id: 10,
                day,
                name: "Easy".to_string(),
                description: None,
                doc: Some(WorkoutDoc {
                    steps: vec![StepNode::Leaf(LeafStep::new(
                        Some(step_labels::EASY),
                        None,
                        Some(10.0 * METERS_PER_MILE),
                        Some(DistanceUnit::MI),
                        None,
                        StepIntensity::Active,
                    ))],
                }),
            }
        }

        let workouts = vec![run(1, 0), run(2, 7)];
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let plan = workout_classifier::classify(
            &folder,
            &workouts,
            &rule_fixtures::danjels(),
            None,
            &workout_classifier::labelled_paces(&workouts),
            None,
            false,
            DistanceUnit::MI,
            false,
        );
        let input = AnalysisInput {
            today,
            plan: Some(plan),
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: Some(rule_fixtures::mi(8.0)),
            activities: vec![],
            activities_from: start,
            wellness: vec![],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans: vec![],
            athlete_basis: Default::default(),
            plan_basis: None,
            goal_time_sec: None,
            goal_before_layoff: None,
            anchor: None,
            anchor_projected: false,
            anchor_name: None,
            realign_anchor: None,
            realign_anchor_projected: false,
            threshold_settings_id: None,
            threshold_anchor_folder_id: None,
            plan_intent: PlanIntent::NONE,
            revisable: Revisable::NotBuiltHere,
            realign_input: None,
            accepted_deviations: vec![],
            down_weeks_exempt: true,
            fixed_workout_ids: BTreeSet::new(),
            judged_weeks: None,
            plan_week_limits: BTreeMap::new(),
            chains_per_run: false,
            race_days: BTreeMap::new(),
        };
        let drafts = VolumeRules::rule1(&input);
        assert_eq!(
            vec![Some(today)],
            drafts.iter().map(|d| d.date).collect::<Vec<_>>()
        );
        assert_eq!(
            vec![2],
            drafts
                .iter()
                .flat_map(|d| &d.edits)
                .map(|c| c.run.workout.id)
                .collect::<Vec<_>>()
        );
    }
}
