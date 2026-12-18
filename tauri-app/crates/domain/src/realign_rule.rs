//! RealignRule.kt — the automatic Realign card.
//!
//! The applied plan built here realigned as of today, when the plan is above the athlete's recent
//! running ([`too_hard`]), or after rule 0's layoff while its return window reaches today, unless it
//! was already realigned around that layoff or built after it. Both give one card, with the too-hard
//! reason. Mirrors `rules/RealignRule.kt` exactly.
//!
//! Part of the mutually-dependent rules-engine cycle: [`drafts`] is one of the rule functions
//! [`RulesEngine`](crate::rules_engine) flattens over the input, and it calls
//! [`Realigner::propose`], which calls back into the engine's `planChecks`.

use chrono::Duration;

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::analytics;
use crate::calendar_math::week_index_from;
use crate::date_format::format_short_date;
use crate::fingerprint::fingerprint;
use crate::hard_days::WorkoutKind;
use crate::layoff_rule::LayoffRule;
use crate::new_territory;
use crate::progression_rule;
use crate::realigner::Realigner;
use crate::rule_draft::{whole_percent, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::suggestion_action::SuggestionAction;
use crate::volume_math::VOLUME_EPSILON;
use crate::week_volume::WeekVolume;
use crate::workout_model::Zone;

/// Upcoming plan weeks the progression check reads (coordinator ruling R1): app default (no book
/// source).
const PROGRESSION_WEEKS: i32 = 4;

/// A completed plan week run at or under this share of its planned volume is under-completed
/// (Daniels ch. 9's first return level after a break).
const UNDER_COMPLETED_SHARE: f64 = 0.5;

/// Consecutive under-completed plan weeks that make a plan too hard: app default (no book source).
const UNDER_COMPLETED_WEEKS: usize = 2;

/// An athlete who ran this share of the plan's recent weeks is only a little behind it (coordinator
/// ruling R1): app default (no book source).
const KEPT_UP_SHARE: f64 = 0.85;

/// The too-hard card's fingerprint compares this and the plan's folder, so a rejected card stays
/// away for that plan.
const TOO_HARD: &str = "too hard";

const TOO_HARD_CITATION: &str = "Daniels' Running Formula ch. 13 (raise weekly mileage by about a mile per weekly run, after holding each level) and ch. 9 (half of prior volume is the first step back); Hudson & Fitzgerald, Run Faster from the 5K to the Marathon (a new peak at most half above the last cycle's)";

/// The automatic Realign card (SPEC AC 133, 147, 235; too-hard SPEC AC 5–27).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RealignRule;

impl RealignRule {
    /// The Realign card for `input`, when its record can be realigned and the plan is too hard or a
    /// layoff's return window reaches today.
    pub fn drafts(input: &AnalysisInput) -> Vec<RuleDraft> {
        if input.realign_input.is_none() {
            return Vec::new();
        }
        // A rejected too-hard card stays away, but leaves a layoff its own card (COR-4).
        let plan = input.plan.as_ref();
        // Why the plan is too hard, when it is and its card was not rejected (QA-12).
        let why = plan
            .and_then(|p| too_hard(input, p))
            .filter(|_| {
                !input.rejected_fingerprints.contains(&fingerprint(
                    RuleIds::REALIGN,
                    None,
                    "",
                    &too_hard_values(plan.expect("a plan to check")),
                ))
            });
        let too_hard_plan = plan.filter(|_| why.is_some());
        let layoff = LayoffRule::layoff(input).filter(|l| !input.plan_intent.realigned_around(*l));
        if too_hard_plan.is_none() && layoff.is_none() {
            return Vec::new();
        }
        let proposal = Realigner::propose(
            input,
            None,
            None,
            too_hard_plan.is_some(),
            why.as_deref(),
        );
        let from = if input.first_changeable_day() == input.today {
            "today"
        } else {
            "tomorrow"
        };
        let (reason, compared): (String, Vec<String>) = if too_hard_plan.is_some() {
            (
                format!(
                    "This plan is above your recent running: {} Rebuild from {}.",
                    first_char_lowercase(why.as_deref().expect("a too-hard plan has a why")),
                    from
                ),
                too_hard_values(too_hard_plan.expect("a too-hard plan")),
            )
        } else {
            let missed = layoff.expect("a layoff realignment has a layoff");
            let days = format!(
                "{} missed days ({} to {})",
                missed.days(),
                format_short_date(missed.first),
                format_short_date(missed.last)
            );
            let rebuilt = if proposal.shifted().is_some() {
                "its workouts move later by whole weeks".to_string()
            } else {
                format!("it is rebuilt from {} from your current fitness", from)
            };
            (
                format!(
                    "Realign the plan after {}: {}, returning first with easy running.",
                    days, rebuilt
                ),
                Realigner::compared_values(missed),
            )
        };
        let mut draft = RuleDraft::new(
            RuleIds::REALIGN,
            &reason,
            if too_hard_plan.is_some() {
                TOO_HARD_CITATION
            } else {
                LayoffRule::CITATION
            },
            None,
            None,
            None,
            None,
            None,
            compared,
        );
        // The card shows the proposal's diff and notes itself.
        draft.action = Some(SuggestionAction::Realign { proposal });
        vec![draft]
    }

    /// What the too-hard card for `plan` compares: its marker and the plan's folder, so a rejection
    /// holds for that plan.
    fn too_hard_values(plan: &AnalysedPlan) -> Vec<String> {
        vec![TOO_HARD.to_string(), plan.folder.id.to_string()]
    }
}

/// Kotlin's `replaceFirstChar(Char::lowercase)`.
fn first_char_lowercase(s: &str) -> String {
    let mut chars = s.chars();
    match chars.next() {
        Some(first) => first.to_lowercase().collect::<String>() + chars.as_str(),
        None => String::new(),
    }
}

/// Why `plan` is above the athlete's recent running, as the card says it (QA-12), or null when it is
/// not (too-hard SPEC AC 10–16, rulings R1, R2).
fn too_hard(input: &AnalysisInput, plan: &AnalysedPlan) -> Option<String> {
    let start = plan.folder.start_date?;
    // Full plan weeks before today's week: a lead-in is part pre-plan, and pre-plan weeks were not
    // run to this plan.
    let completed: Vec<i32> = (plan.lead_in_weeks()..completed_week(plan, input.today)).collect();
    let upcoming: Vec<f64> = (week_index_from(start, input.first_changeable_day())..plan.week_count())
        .map(|i| {
            plan.week(i)
                .iter()
                .filter(|w| w.kind != WorkoutKind::Race)
                .map(|w| w.volume)
                .sum()
        })
        .collect();
    if completed.is_empty() || upcoming.is_empty() {
        return None;
    }
    let unit = plan.method.volume_unit();
    // The completed plan weeks current volume reads, each planned and as run, counted runs only, but
    // for those under limited or away days or a return window: such a week says nothing of how the
    // plan fits (COR-3).
    let recent: Vec<i32> = take_last(&completed, analytics::CURRENT_VOLUME_WEEKS as usize);
    let ran = analytics::weekly_volumes(
        &input.activities,
        start + Duration::weeks(recent.first().copied()? as i64),
        start + Duration::weeks(recent.last().copied()? as i64),
    );
    let held = input
        .plan_intent
        .held_week_indexes(start, plan.requested_start_date);
    let eligible: Vec<(i32, WeekVolume)> = recent
        .iter()
        .copied()
        .zip(ran.iter().cloned())
        .filter(|(i, week)| {
            !held.contains(i)
                && !analytics::left_out_of_current_volume(
                    week,
                    unit,
                    &input.calendar_spans,
                    &input.injury_reports,
                    input.today,
                )
        })
        .collect();
    let weeks: Vec<(f64, f64)> = eligible
        .iter()
        .map(|(i, week)| (plan.week_volume(*i), week.volume(unit)))
        .collect();
    let basis = &input.athlete_basis;
    let current = basis.current_volume;
    let tolerance = progression_rule::rounding_tolerance(unit) + VOLUME_EPSILON;
    let step = progression_rule::per_session_step(
        unit,
        plan.paces.get(&Zone::E).map(|p| p.fast_sec_per_mi),
    );
    let rise = progression_rule::build_rise(input.runs_per_week, step);
    // Current volume trails a plan that has just risen, so the progression check skips an athlete
    // keeping up (R1).
    let kept_up = weeks.iter().map(|w| w.1).sum::<f64>() + VOLUME_EPSILON
        >= KEPT_UP_SHARE * weeks.iter().map(|w| w.0).sum::<f64>();
    let above_progression = current.is_some()
        && !kept_up
        && {
            let current_v = current.expect("a current volume was checked");
            safe_levels(current_v, input.runs_per_week, step)
                .iter()
                .zip(upcoming.iter())
                .any(|(safe, volume)| volume > safe + rise + tolerance)
        };
    // The plan's default target was held to the peak it was built under, which today's 52 weeks may
    // have dropped since (COR-1); a record from before that peak was stored is not held to one at
    // all.
    let peak = input
        .realign_input
        .as_ref()
        .and_then(|ri| ri.build_peak_week)
        .map(|it| it.max(basis.peak_week.unwrap_or(0.0)))
        .filter(|it| *it > 0.0);
    let above_peak = peak.is_some()
        && upcoming
            .iter()
            .fold(f64::NEG_INFINITY, f64::max)
            > new_territory::cap(peak.expect("a peak was checked"), current.unwrap_or(0.0))
            + tolerance;
    let latest: Vec<i32> = eligible
        .iter()
        .rev()
        .take(UNDER_COMPLETED_WEEKS)
        .map(|(i, _)| *i)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .collect();
    let last_weeks: Vec<(f64, f64)> = take_last(&weeks, UNDER_COMPLETED_WEEKS);
    let under_completed = latest.len() == UNDER_COMPLETED_WEEKS
        && latest.windows(2).all(|w| w[1] == w[0] + 1)
        // A week the plan leaves empty asks nothing of the athlete.
        && last_weeks
            .iter()
            .all(|(planned_week, ran_week)| {
                *planned_week > 0.0 && *ran_week <= *planned_week * UNDER_COMPLETED_SHARE + VOLUME_EPSILON
            });
    if under_completed {
        let share = last_weeks.iter().map(|w| w.1).sum::<f64>()
            / last_weeks.iter().map(|w| w.0).sum::<f64>();
        Some(format!(
            "You ran about {}% of the last two weeks' plan.",
            whole_percent(share)
        ))
    } else if above_progression {
        Some("The plan rises faster than your recent running.".to_string())
    } else if above_peak {
        Some("The plan's peak is more than 1.5 times your biggest week of the past year.".to_string())
    } else {
        None
    }
}

/// `minOf(weekIndexFrom(start, today), plan.weekCount)` — the exclusive upper bound of the completed
/// weeks.
fn completed_week(plan: &AnalysedPlan, today: chrono::NaiveDate) -> i32 {
    let start = plan.folder.start_date.expect("a dated folder");
    week_index_from(start, today).min(plan.week_count())
}

/// The most each of the next [`PROGRESSION_WEEKS`] weeks may safely hold from `current` volume.
fn safe_levels(current: f64, runs_per_week: i32, step: f64) -> Vec<f64> {
    let first = progression_rule::allowed_after(
        current,
        progression_rule::BUILD_HOLD_WEEKS,
        runs_per_week,
        step,
    );
    progression_rule::levels(first, runs_per_week, step, PROGRESSION_WEEKS)
}

/// Kotlin's `takeLast` on a `Vec`.
fn take_last<T>(v: &[T], n: usize) -> Vec<T>
where
    T: Clone,
{
    if v.len() > n {
        v[v.len() - n..].to_vec()
    } else {
        v.to_vec()
    }
}