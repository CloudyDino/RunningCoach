//! Port of `RaceReadiness.kt`.

use std::collections::BTreeMap;

use chrono::{Datelike, NaiveDate};

use crate::calendar_math;
use crate::constants::{
    FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, SECONDS_PER_HOUR, SECONDS_PER_MINUTE,
    TEN_K_M,
};
use crate::daniels_bands;
use crate::distance_band::DistanceBand;
use crate::english_date_format::format_english_date;
use crate::plan_readiness::{GeneratedPlanReadiness, PlanReadinessState};
use crate::plan_request_validator;
use crate::race_plan_fit::{self, PlanFit, RaceNeeds};
use crate::time_format::{count_of, format_minutes};
use crate::training_method::MethodId;
use crate::workout_model::VolumeUnit;

/// The athlete's readiness signals as of today (SPEC AC 153), each None when there is none: current
/// volume by distance (`weekly_distance_m`) and by time (`weekly_time_sec`), the longest counted run
/// of the last [`Analytics::READINESS_LONGEST_RUN_WEEKS`] completed weeks (`longest_run_m`), the run
/// pattern's `runs_per_week`, and how many of the last [`HISTORY_WEEKS`] completed weeks hold a
/// counted run (`weeksWithRuns`).
#[derive(Debug, Clone, PartialEq)]
pub struct ReadinessSignals {
    pub weekly_distance_m: Option<f64>,
    pub longest_run_m: Option<f64>,
    pub runs_per_week: Option<i32>,
    pub weekly_time_sec: Option<f64>,
    pub weeks_with_runs: i32,
}

impl ReadinessSignals {
    pub fn new(
        weekly_distance_m: Option<f64>,
        longest_run_m: Option<f64>,
        runs_per_week: Option<i32>,
        weekly_time_sec: Option<f64>,
        weeks_with_runs: i32,
    ) -> ReadinessSignals {
        ReadinessSignals {
            weekly_distance_m,
            longest_run_m,
            runs_per_week,
            weekly_time_sec,
            weeks_with_runs,
        }
    }
}

/// One readiness signal, in the order a note names them.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum ReadinessSignal {
    WeeklyDistance,
    LongestRun,
    RunsPerWeek,
    WeeklyTime,
    HistoryWeeks,
}

/// A `signal` whose `value` (None: none) is under its `threshold`, both in metres, seconds, runs or
/// weeks.
#[derive(Debug, Clone, PartialEq)]
pub struct ReadinessFailure {
    pub signal: ReadinessSignal,
    pub value: Option<f64>,
    pub threshold: f64,
}

impl ReadinessFailure {
    pub fn new(signal: ReadinessSignal, value: Option<f64>, threshold: f64) -> ReadinessFailure {
        ReadinessFailure {
            signal,
            value,
            threshold,
        }
    }
}

/// A race the athlete could run instead: the shorter `suggested_m` distance (None: none) or a race
/// on or after `earliest_race_date`.
#[derive(Debug, Clone, PartialEq)]
pub struct RaceAlternative {
    pub suggested_m: Option<f64>,
    pub earliest_race_date: NaiveDate,
}

impl RaceAlternative {
    pub fn new(suggested_m: Option<f64>, earliest_race_date: NaiveDate) -> RaceAlternative {
        RaceAlternative {
            suggested_m,
            earliest_race_date,
        }
    }
}

/// Whether the athlete can be ready to finish the race: the `weeks_needed` a finishing plan takes,
/// and `instead` when the plan has fewer; `has_base` when the athlete already runs every week of that
/// plan, its peak included (QA-10).
#[derive(Debug, Clone, PartialEq)]
pub struct CompletionCheck {
    pub weeks_needed: i32,
    pub instead: Option<RaceAlternative>,
    pub has_base: bool,
}

impl CompletionCheck {
    /// Kotlin's constructor: `has_base` defaults to false.
    pub fn new(weeks_needed: i32, instead: Option<RaceAlternative>) -> CompletionCheck {
        CompletionCheck {
            weeks_needed,
            instead,
            has_base: false,
        }
    }
}

/// Whether the athlete has the base to train to improve at the race: the thresholds it misses
/// (`failures`); with none, the `minimum_weeks` a performance plan needs and `instead` when the plan
/// has fewer.
#[derive(Debug, Clone, PartialEq)]
pub struct PerformanceCheck {
    pub failures: Vec<ReadinessFailure>,
    pub minimum_weeks: i32,
    pub instead: Option<RaceAlternative>,
}

impl PerformanceCheck {
    pub fn new(
        failures: Vec<ReadinessFailure>,
        minimum_weeks: i32,
        instead: Option<RaceAlternative>,
    ) -> PerformanceCheck {
        PerformanceCheck {
            failures,
            minimum_weeks,
            instead,
        }
    }
}

/// One line of a readiness note: its `text`, and whether it is `good` news.
#[derive(Debug, Clone, PartialEq)]
pub struct ReadinessLine {
    pub text: String,
    pub good: bool,
}

impl ReadinessLine {
    pub fn new(text: String, good: bool) -> ReadinessLine {
        ReadinessLine { text, good }
    }
}

/// The plan builder's non-blocking readiness note for a `distance_m` race the plan has `full_weeks`
/// to reach, from the athlete's `weekly_distance_m` and `longest_run_m` (None: none): the `completion`
/// check, always, then the `performance` check when it shows (None: it does not).
#[derive(Debug, Clone, PartialEq)]
pub struct ReadinessNote {
    pub distance_m: f64,
    pub weekly_distance_m: Option<f64>,
    pub longest_run_m: Option<f64>,
    pub full_weeks: i32,
    pub completion: CompletionCheck,
    pub performance: Option<PerformanceCheck>,
}

impl ReadinessNote {
    pub fn new(
        distance_m: f64,
        weekly_distance_m: Option<f64>,
        longest_run_m: Option<f64>,
        full_weeks: i32,
        completion: CompletionCheck,
        performance: Option<PerformanceCheck>,
    ) -> ReadinessNote {
        ReadinessNote {
            distance_m,
            weekly_distance_m,
            longest_run_m,
            full_weeks,
            completion,
            performance,
        }
    }

    /// The note's lines, completion first: the athlete's figures read by `value`, the thresholds by
    /// `threshold` and a race distance's name by `race_name`.
    ///
    /// Kotlin has two overloads; the four-argument one is [`ReadinessNote::lines_with_plan`], which
    /// judges the generated plan by its `plan` state (user decisions 2026-12-08): while its preview
    /// is [`PlanReadinessState::Pending`], a line that would say the athlete is in a good spot reads
    /// [`CHECKING_LINE`] instead and no good performance line shows; a plan that falls short of the
    /// race's needs replaces both checks with one line saying so and what would close the gap
    /// ([`ReadinessNote::plan_fit_line`]); a plan that meets them leaves the note as it is.
    pub fn lines(
        &self,
        value: &dyn Fn(ReadinessSignal, f64) -> String,
        threshold: &dyn Fn(ReadinessSignal, f64) -> String,
        race_name: &dyn Fn(f64) -> String,
    ) -> Vec<ReadinessLine> {
        self.lines_with_plan(value, threshold, race_name, None)
    }

    /// [`ReadinessNote::lines`], judging the generated plan by its `plan` state as described there.
    pub fn lines_with_plan(
        &self,
        value: &dyn Fn(ReadinessSignal, f64) -> String,
        threshold: &dyn Fn(ReadinessSignal, f64) -> String,
        race_name: &dyn Fn(f64) -> String,
        plan: Option<&PlanReadinessState>,
    ) -> Vec<ReadinessLine> {
        let race = race_name(self.distance_m);
        let completion = self.completion_line(&race, value, race_name);
        let performance = self
            .performance
            .as_ref()
            .map(|p| self.performance_line(p, &race, threshold, race_name));
        match plan {
            None => {
                let mut lines = vec![completion];
                if let Some(p) = performance {
                    lines.push(p);
                }
                lines
            }
            Some(PlanReadinessState::Pending) => {
                let mut lines = vec![if completion.good {
                    ReadinessLine::new(CHECKING_LINE.to_string(), false)
                } else {
                    completion
                }];
                if let Some(p) = &performance {
                    if !p.good {
                        lines.push(p.clone());
                    }
                }
                lines
            }
            Some(PlanReadinessState::Assessed(readiness)) => {
                let fit = &readiness.fit;
                let mut judged = if fit.meets() {
                    let mut v = vec![completion];
                    if let Some(p) = performance {
                        v.push(p);
                    }
                    v
                } else {
                    vec![self.plan_fit_line(readiness, &race, value, threshold)]
                };
                if let Some(w) = waived_cap_line(fit, value) {
                    judged.push(w);
                }
                judged
            }
        }
    }

    fn completion_line(
        &self,
        race: &str,
        value: &dyn Fn(ReadinessSignal, f64) -> String,
        race_name: &dyn Fn(f64) -> String,
    ) -> ReadinessLine {
        let weekly = self.weekly_distance_m.unwrap_or(0.0);
        let longest = self.longest_run_m.unwrap_or(0.0);
        let from = if weekly <= 0.0 && longest <= 0.0 {
            "with no recent running".to_string()
        } else {
            format!(
                "from {} a week and a longest recent run of {}",
                value(ReadinessSignal::WeeklyDistance, weekly),
                value(ReadinessSignal::LongestRun, longest)
            )
        };
        // Past a finishing plan's peak, its weeks are behind the athlete: "takes 1 week" would read
        // oddly (QA-10).
        let plan = if self.completion.has_base {
            format!("{from}, you already have the base a beginner's plan builds.")
        } else {
            format!(
                "{from}, a beginner's plan takes {} and you have {}.",
                count_of(self.completion.weeks_needed as i64, "week"),
                self.full_weeks
            )
        };
        match &self.completion.instead {
            None => ReadinessLine::new(
                format!("You're in a good spot to finish a {race}: {plan}"),
                true,
            ),
            Some(instead) => ReadinessLine::new(
                format!(
                    "Not yet in a good spot to finish a {race}: {plan} Focus on finishing: consider {}.",
                    consider_instead(instead, race_name)
                ),
                false,
            ),
        }
    }

    /// The line for a generated plan that falls short of its race's needs: how short (a half or 15K
    /// long run of at least [`WALK_BREAK_LONG_RUN_SHARE`] of its need expects walk breaks; a marathon
    /// plan may not get the runner to the finish comfortably), the plan's peak week and longest run
    /// against the needs, then its fix. When a run cap keeps the long run short
    /// ([`PlanFit::cap_limited`]), at any distance, nothing more would help, and the runner may not
    /// finish comfortably: walk breaks, a shorter race or this distance later (user decision
    /// 2026-12-09). Otherwise one more run a week when that plan meets the needs; else the earliest
    /// later race whose plan does, where one does, a shorter race (never for the 5K or the mile) and,
    /// where it holds the plan back from a need, a higher typed ceiling.
    fn plan_fit_line(
        &self,
        readiness: &GeneratedPlanReadiness,
        race: &str,
        value: &dyn Fn(ReadinessSignal, f64) -> String,
        threshold: &dyn Fn(ReadinessSignal, f64) -> String,
    ) -> ReadinessLine {
        let fit = &readiness.fit;
        let band = DistanceBand::of(self.distance_m);
        let marathon = band == DistanceBand::Marathon;
        let volume = |v: f64| {
            if fit.unit == VolumeUnit::DistanceM {
                value(ReadinessSignal::LongestRun, v)
            } else {
                format_minutes(v)
            }
        };
        let status = if marathon || fit.cap_limited() {
            format!("You may not be ready to finish a {race} comfortably with this plan.")
        } else if (band == DistanceBand::HalfMarathon || band == DistanceBand::FifteenK)
            && !fit.long_run_met()
            && fit.longest >= WALK_BREAK_LONG_RUN_SHARE * fit.needed_long_run - fit.tolerance
        {
            format!("The long run is short of the {race} target; expect walk breaks.")
        } else {
            format!("Not yet in a good spot to finish a {race} with this plan.")
        };
        let needs = race_plan_fit::needs(self.distance_m);
        let at_pace = if fit.unit == VolumeUnit::TimeSec {
            format!(
                " (about {} and {} at your easy pace)",
                format_minutes(fit.needed_peak),
                format_minutes(fit.needed_long_run)
            )
        } else {
            String::new()
        };
        let figures = format!(
            "This plan builds to {} a week and a {} long run; a finishing plan peaks at {} a week and reaches a {} long run{at_pace}.",
            volume(fit.peak),
            volume(fit.longest),
            threshold(ReadinessSignal::WeeklyDistance, needs.peak_week_m),
            threshold(ReadinessSignal::LongestRun, needs.long_run_m)
        );
        let fix: Vec<String> = if fit.cap_limited() {
            vec![self.cap_limited_fix(fit, &needs, race, value)]
        } else if readiness.more_runs.is_some() {
            vec![format!(
                "With {} runs a week, this plan would meet those needs.",
                readiness.more_runs.expect("checked just above")
            )]
        } else {
            let mut options: Vec<String> = Vec::new();
            if let Some(ceiling) = readiness.limiting_ceiling {
                options.push(format!(
                    "Your weekly ceiling of {} holds this plan back; raising it, if that's safe for you, lets it build further.",
                    volume(ceiling)
                ));
            }
            if let Some(considered) = consider(readiness.later_race_date, self.distance_m) {
                options.push(considered);
            }
            options
        };
        let mut parts = vec![status, figures];
        parts.extend(fix);
        ReadinessLine::new(parts.join(" "), false)
    }

    /// What a runner can do when the plan's run cap keeps the long run short of the `needs` (user
    /// decision 2026-12-09): walk breaks, a shorter race (never short of the 5K or the mile), or this
    /// distance later. The cap named is Daniels' 150 minutes at the runner's easy pace, or, where
    /// holding the current volume waives it, the plan's own.
    fn cap_limited_fix(
        &self,
        fit: &PlanFit,
        needs: &RaceNeeds,
        race: &str,
        value: &dyn Fn(ReadinessSignal, f64) -> String,
    ) -> String {
        let mut options: Vec<&str> = vec!["plan walk breaks"];
        if self.distance_m > FIVE_K_M {
            options.push("choose a shorter race");
        }
        options.push("come back to this distance once your easy pace is faster");
        let minutes = cap_minutes();
        let cap = if fit.cap_waived() {
            format!(
                "This plan's runs go to {}, past Daniels' {} minutes only to hold your current volume",
                value(
                    ReadinessSignal::LongestRun,
                    fit.run_cap.expect("cap waived implies a run cap")
                ),
                minutes
            )
        } else if fit.pace_max_run.is_some() {
            format!(
                "Daniels caps a long run at {} minutes, {} at your easy pace",
                minutes,
                value(
                    ReadinessSignal::LongestRun,
                    fit.pace_max_run.expect("checked just above")
                )
            )
        } else {
            "This plan's runs are capped".to_string()
        };
        format!(
            "{cap}, short of the {} long run a {race} needs: {}, or {}.",
            value(ReadinessSignal::LongestRun, needs.long_run_m),
            options[..options.len() - 1].join(", "),
            options[options.len() - 1]
        )
    }

    fn performance_line(
        &self,
        check: &PerformanceCheck,
        race: &str,
        threshold: &dyn Fn(ReadinessSignal, f64) -> String,
        race_name: &dyn Fn(f64) -> String,
    ) -> ReadinessLine {
        if !check.failures.is_empty() {
            // Short of finishing, the base is for later: the completion line's advice comes first.
            if self.completion.instead.is_some() {
                return ReadinessLine::new(
                    format!(
                        "Focus on finishing this one first; to race a {race} for time later, build to {}.",
                        build_to(&check.failures, threshold)
                    ),
                    false,
                );
            }
            return base_first_line(race, &check.failures, threshold);
        }
        match &check.instead {
            None => ReadinessLine::new(
                format!("You're ready to train to improve your {race} time."),
                true,
            ),
            Some(instead) => ReadinessLine::new(
                format!(
                    "You have the base to race a {race} for time, but {} is short of the {} a performance plan needs: consider {}.",
                    count_of(self.full_weeks as i64, "week"),
                    check.minimum_weeks,
                    consider_instead(instead, race_name)
                ),
                false,
            ),
        }
    }
}

/// The completion line while the preview a plan-fit judgement needs is being built.
pub const CHECKING_LINE: &str =
    "Checking whether this plan builds to the race's needs.";

// App default (Humphrey, Hansons Half-Marathon Method ch. 4, Table 4.4's 8 mi long runs, the
// research's floor): a half or 15K plan whose long run reaches 80% of the 10 mi need, 8 mi, is short
// with walk breaks rather than not ready.
const WALK_BREAK_LONG_RUN_SHARE: f64 = 0.8;

/// Before a race date is set, the performance check's base advice for a `distance_m` race: the
/// thresholds the athlete misses (`failures`). The completion check needs the date.
#[derive(Debug, Clone, PartialEq)]
pub struct BaseReadinessNote {
    pub distance_m: f64,
    pub failures: Vec<ReadinessFailure>,
}

impl BaseReadinessNote {
    pub fn new(distance_m: f64, failures: Vec<ReadinessFailure>) -> BaseReadinessNote {
        BaseReadinessNote {
            distance_m,
            failures,
        }
    }

    /// The note's line: the thresholds read by `threshold` and the race distance's name by `race_name`.
    pub fn line(
        &self,
        threshold: &dyn Fn(ReadinessSignal, f64) -> String,
        race_name: &dyn Fn(f64) -> String,
    ) -> ReadinessLine {
        base_first_line(race_name(self.distance_m).as_str(), &self.failures, threshold)
    }
}

/// The performance line under the tier: build the base to `failures`' thresholds before improving at
/// the `race`.
fn base_first_line(
    race: &str,
    failures: &[ReadinessFailure],
    threshold: &dyn Fn(ReadinessSignal, f64) -> String,
) -> ReadinessLine {
    ReadinessLine::new(
        format!(
            "To race a {race} for time, build your base first: {} before focusing on improving this distance.",
            targets(failures, threshold)
        ),
        false,
    )
}

/// What reaching each of `failures`' thresholds takes: the volumes to raise first, then the habits.
fn targets(
    failures: &[ReadinessFailure],
    threshold: &dyn Fn(ReadinessSignal, f64) -> String,
) -> String {
    let (raised, habits): (Vec<&ReadinessFailure>, Vec<&ReadinessFailure>) =
        failures.iter().partition(|f| RAISED.contains(&f.signal));
    let raises: Vec<String> = raised
        .iter()
        .enumerate()
        .map(|(i, f)| {
            let shown = threshold(f.signal, f.threshold);
            let target = match f.signal {
                ReadinessSignal::WeeklyDistance => format!("your weekly mileage to {shown}"),
                ReadinessSignal::LongestRun => format!("your long run to {shown}"),
                _ => format!("your weekly running to {shown}"),
            };
            if i == 0 {
                format!("raise {target}")
            } else {
                target
            }
        })
        .collect();
    let runs: Vec<String> = habits
        .iter()
        .map(|f| {
            let shown = threshold(f.signal, f.threshold);
            if f.signal == ReadinessSignal::RunsPerWeek {
                format!("run {shown} times a week")
            } else {
                format!("run every week for {shown} weeks")
            }
        })
        .collect();
    let mut all = raises;
    all.extend(runs);
    phrases(&all)
}

/// The thresholds of `failures` to build to: "25 mi/week, a long run of 11 mi and 4 runs/week".
fn build_to(
    failures: &[ReadinessFailure],
    threshold: &dyn Fn(ReadinessSignal, f64) -> String,
) -> String {
    let parts: Vec<String> = failures
        .iter()
        .map(|f| {
            let shown = threshold(f.signal, f.threshold);
            match f.signal {
                ReadinessSignal::WeeklyDistance | ReadinessSignal::WeeklyTime => {
                    format!("{shown}/week")
                }
                ReadinessSignal::LongestRun => format!("a long run of {shown}"),
                ReadinessSignal::RunsPerWeek => format!("{shown} runs/week"),
                ReadinessSignal::HistoryWeeks => {
                    format!("a run every week for {shown} weeks")
                }
            }
        })
        .collect();
    phrases(&parts)
}

/// `parts` as one phrase: "a", "a and b", "a, b and c".
fn phrases(parts: &[String]) -> String {
    if parts.len() == 1 {
        parts[0].clone()
    } else {
        format!(
            "{} and {}",
            parts[..parts.len() - 1].join(", "),
            parts[parts.len() - 1]
        )
    }
}

// The signals a base is built by raising; the rest are habits.
const RAISED: [ReadinessSignal; 3] = [
    ReadinessSignal::WeeklyDistance,
    ReadinessSignal::LongestRun,
    ReadinessSignal::WeeklyTime,
];

/// The line for a plan whose runs go past Daniels' 150 minutes to hold the current volume
/// ([`PlanFit::cap_waived`], user decision 2026-12-09): the runs a week that would keep every run
/// within it, never more than the athlete's free days.
fn waived_cap_line(
    fit: &PlanFit,
    value: &dyn Fn(ReadinessSignal, f64) -> String,
) -> Option<ReadinessLine> {
    if !fit.cap_waived() {
        return None;
    }
    let cap = fit.pace_max_run.expect("cap waived implies a pace max run");
    let runs = fit.runs_within_cap();
    let fix = if runs.is_none() || runs.expect("checked just above") > *plan_request_validator::runs_per_week().end() {
        "More runs a week would bring them within it.".to_string()
    } else if runs.expect("checked just above") > fit.free_days {
        "Freeing more days to run would bring them within it.".to_string()
    } else {
        format!(
            "With {} runs a week, every run could stay within it.",
            runs.expect("checked just above")
        )
    };
    Some(ReadinessLine::new(
        format!(
            "To keep your current {} a week on {} runs, this plan's runs go past Daniels' {}-minute cap, {} at your easy pace. {fix}",
            value(ReadinessSignal::WeeklyDistance, fit.current_volume),
            fit.runs_per_week,
            cap_minutes(),
            value(ReadinessSignal::LongestRun, cap)
        ),
        false,
    ))
}

/// "Consider a race on or after 3 Jun 2027, or a shorter race.": the later race only where one was
/// found, a shorter race never for the 5K or the mile; None with neither.
fn consider(later_race_date: Option<NaiveDate>, distance_m: f64) -> Option<String> {
    let mut options: Vec<String> = Vec::new();
    if let Some(date) = later_race_date {
        options.push(format!("a race on or after {}", format_english_date(date)));
    }
    if distance_m > FIVE_K_M {
        options.push("a shorter race".to_string());
    }
    if options.is_empty() {
        return None;
    }
    Some(format!("Consider {}.", options.join(", or ")))
}

/// `instead` as the races to consider: "a 10K, or a race on or after 3 Jun 2027".
fn consider_instead(
    instead: &RaceAlternative,
    race_name: &dyn Fn(f64) -> String,
) -> String {
    let mut parts: Vec<String> = Vec::new();
    if let Some(m) = instead.suggested_m {
        parts.push(format!("a {}", race_name(m)));
    }
    parts.push(format!(
        "a race on or after {}",
        format_english_date(instead.earliest_race_date)
    ));
    parts.join(", or ")
}

/// Daniels' 150-minute cap in minutes, as Kotlin's `DanielsBands.MAX_RUN_SEC / SECONDS_PER_MINUTE`
/// (Int division): 150.
fn cap_minutes() -> i32 {
    (daniels_bands::MAX_RUN_SEC / SECONDS_PER_MINUTE as f64) as i32
}

// Whether the athlete is ready for a race distance, in two tiers (Kotlin's `object RaceReadiness`
// doc, now this module's):
//
// Completion: the weeks a book's finishing plan takes from where the athlete is, joining it at the
// last week whose volume and long run, and every earlier week's, the athlete already runs:
// Humphrey's Hansons Half-Marathon Method ch. 4 Just Finish plan for the half and the 15K, and
// Hudson's Run Faster ch. 12 level-1 plans for the other distances; or, where fewer, the weeks
// Daniels' Running Formula ch. 16's novice plan takes from run-walking (a steady 10K in its 9th
// week, which a 5K or mile takes too; the marathon in 18). It reads distance whatever the method.
//
// Performance: Pfitzinger's lowest tier, 25 mi a week with week-1 long runs of 9, 10 and 12 mi for
// the 10K, half and marathon (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9), each less a
// 1 mi tolerance; the marathon also needs 4 runs a week (Daniels' Running Formula ch. 16). Singles
// also needs 4 h a week, and the marathon 7 h with consistent history (Copeland, The Norwegian
// Singles Method ch. 4, 6). The minimum weeks are Advanced Marathoning ch. 9's 12 for the marathon,
// Faster Road Racing ch. 9–12's 8 for the 10K to the half, and the shortest plan for shorter races.
//
// The default distance is the longest whose performance tier the athlete meets, else the longest
// whose finishing plan fits 12 weeks.
//
// App defaults (no book source): the 1 mi tolerance, the 15K taking the half's rows, "consistent"
// as a counted run in each of the last 26 weeks, the 8-week longest-run window and the suggestion's
// order and 12-week horizon.

/// The completed weeks of history a Singles marathon needs a counted run in each of (SPEC AC 155).
pub const HISTORY_WEEKS: i32 = 26;

// Pfitzinger's lowest weekly tier (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9).
const WEEKLY_MILES: i32 = 25;

// The books' week-1 long runs (Faster Road Racing ch. 9–12; Advanced Marathoning ch. 9).
const TEN_K_BOOK_LONGEST_MILES: i32 = 9;
const HALF_BOOK_LONGEST_MILES: i32 = 10;
const MARATHON_BOOK_LONGEST_MILES: i32 = 12;

// App default (no book source): how far under the books' week-1 long run a recent long run may be.
const LONGEST_RUN_TOLERANCE_MILES: i32 = 1;

// Daniels' Running Formula ch. 16: 4–5 days a week for the marathon.
const MARATHON_RUNS: i32 = 4;

// Copeland, The Norwegian Singles Method ch. 4 and ch. 6.
const SINGLES_WEEKLY_HOURS: i32 = 4;
const SINGLES_MARATHON_WEEKLY_HOURS: i32 = 7;

// Advanced Marathoning ch. 9; Faster Road Racing ch. 9–12; the shortest plan the builder makes.
const MARATHON_MIN_WEEKS: i32 = 12;
const MIDDLE_MIN_WEEKS: i32 = 8;
const SHORT_MIN_WEEKS: i32 = calendar_math::PLAN_WEEKS_MIN;

// App default (no book source): the plan a suggestion, made before a race date is set, must fit, the
// length of Faster Road Racing ch. 9–12's schedules.
const SUGGESTION_WEEKS: i32 = 12;

// Daniels' Running Formula ch. 16, Table 16.2: from run-walking, a steady 10K in the novice plan's
// 9th week and the marathon after its 18.
const NOVICE_TEN_K_WEEKS: i32 = 9;
const NOVICE_MARATHON_WEEKS: i32 = 18;

// The distances a suggestion picks from, longest first (SPEC AC 156).
const SUGGESTIONS: [f64; 4] = [MARATHON_M, HALF_MARATHON_M, TEN_K_M, FIVE_K_M];

/// A book's finishing plan: each week's volume and long run in miles, in plan order, and the
/// `from_scratch_weeks` a plan taking a runner with no base to the distance has.
#[derive(Debug, Clone, Copy)]
struct FinishingPlan {
    weeks: &'static [(i32, i32)],
    from_scratch_weeks: i32,
}

// Each week as volume to long run: the Sunday run, else race week's longest before the race, whose
// volume leaves the race out. Hudson's printed first and peak volumes are used as given; his other
// weeks sum the day cells, a timed stretch at 10 min a mile, rounded half up.

// Hudson, Run Faster ch. 12, 5K level 1.
const FINISH_5K: FinishingPlan = FinishingPlan {
    weeks: &[
        (12, 4),
        (15, 5),
        (16, 6),
        (17, 6),
        (18, 6),
        (19, 6),
        (17, 6),
        (20, 6),
        (21, 6),
        (26, 6),
        (21, 6),
        (17, 6),
    ],
    from_scratch_weeks: NOVICE_TEN_K_WEEKS,
};

// Hudson, Run Faster ch. 12, 10K level 1.
const FINISH_10K: FinishingPlan = FinishingPlan {
    weeks: &[
        (16, 4),
        (18, 5),
        (20, 6),
        (20, 6),
        (22, 7),
        (23, 7),
        (24, 7),
        (27, 7),
        (23, 4),
        (29, 8),
        (28, 8),
        (29, 8),
        (27, 7),
        (21, 7),
    ],
    from_scratch_weeks: NOVICE_TEN_K_WEEKS,
};

// Humphrey, Hansons Half-Marathon Method ch. 4, Table 4.4 (Just Finish): a plan for the absolute
// novice, so one with no base starts at its week 1.
const FINISH_HALF: FinishingPlan = FinishingPlan {
    weeks: &[
        (7, 3),
        (9, 3),
        (13, 4),
        (16, 5),
        (18, 6),
        (20, 6),
        (23, 7),
        (25, 8),
        (26, 6),
        (28, 8),
        (28, 6),
        (32, 10),
        (31, 8),
        (32, 10),
        (31, 8),
        (32, 10),
        (24, 6),
        (16, 4),
    ],
    from_scratch_weeks: 18,
};

// Hudson, Run Faster ch. 12, marathon level 1.
const FINISH_MARATHON: FinishingPlan = FinishingPlan {
    weeks: &[
        (15, 3),
        (18, 4),
        (20, 5),
        (23, 6),
        (27, 7),
        (35, 7),
        (35, 8),
        (38, 9),
        (45, 10),
        (42, 11),
        (42, 12),
        (44, 14),
        (42, 16),
        (43, 14),
        (45, 18),
        (41, 14),
        (50, 22),
        (50, 23),
        (46, 18),
        (25, 10),
    ],
    from_scratch_weeks: NOVICE_MARATHON_WEEKS,
};

/// `band`'s finishing plan; the 15K takes the half's.
fn finishing_plan(band: DistanceBand) -> FinishingPlan {
    match band {
        DistanceBand::UpTo5K => FINISH_5K,
        DistanceBand::TenK => FINISH_10K,
        DistanceBand::FifteenK | DistanceBand::HalfMarathon => FINISH_HALF,
        DistanceBand::Marathon => FINISH_MARATHON,
    }
}

/// The last week of `plan` the athlete joins at: every week to it within `signals`' volume and
/// longest run; 0 for none.
fn join_week(plan: &FinishingPlan, signals: &ReadinessSignals) -> i32 {
    let volume = signals.weekly_distance_m.unwrap_or(0.0);
    let longest = signals.longest_run_m.unwrap_or(0.0);
    // Kotlin's `runningReduce { … }.takeWhile { … }.size`: the running maxima, the leading weeks
    // within the athlete's, counted.
    let mut reached: Option<(i32, i32)> = None;
    let mut joined = 0;
    for &(miles, long_miles) in plan.weeks {
        reached = Some(match reached {
            None => (miles, long_miles),
            Some((reached_miles, reached_long)) => {
                (reached_miles.max(miles), reached_long.max(long_miles))
            }
        });
        let (reached_miles, reached_long) = reached.expect("set just above");
        if (reached_miles as f64) * METERS_PER_MILE <= volume
            && (reached_long as f64) * METERS_PER_MILE <= longest
        {
            joined += 1;
        } else {
            break;
        }
    }
    joined
}

/// The full weeks, race week included, a finishing plan for a `distance_m` race takes from where
/// `signals` are.
pub fn completion_weeks(distance_m: f64, signals: &ReadinessSignals) -> i32 {
    let plan = finishing_plan(DistanceBand::of(distance_m));
    let joined = join_week(&plan, signals);
    if joined == 0 {
        plan.from_scratch_weeks
    } else {
        plan.from_scratch_weeks.min(plan.weeks.len() as i32 - joined + 1)
    }
}

/// A distance band's fewest full weeks (SPEC AC 159) and the signals it needs at their thresholds,
/// whatever the method (AC 154).
struct Entry {
    minimum_weeks: i32,
    thresholds: BTreeMap<ReadinessSignal, f64>,
}

fn weekly_threshold() -> (ReadinessSignal, f64) {
    (
        ReadinessSignal::WeeklyDistance,
        WEEKLY_MILES as f64 * METERS_PER_MILE,
    )
}

fn longest_threshold(book_miles: i32) -> (ReadinessSignal, f64) {
    (
        ReadinessSignal::LongestRun,
        (book_miles - LONGEST_RUN_TOLERANCE_MILES) as f64 * METERS_PER_MILE,
    )
}

/// `band`'s row; the 15K takes the half's thresholds (SPEC AC 154).
fn entry(band: DistanceBand) -> Entry {
    match band {
        DistanceBand::UpTo5K => Entry {
            minimum_weeks: SHORT_MIN_WEEKS,
            thresholds: BTreeMap::new(),
        },
        DistanceBand::TenK => Entry {
            minimum_weeks: MIDDLE_MIN_WEEKS,
            thresholds: BTreeMap::from([
                weekly_threshold(),
                longest_threshold(TEN_K_BOOK_LONGEST_MILES),
            ]),
        },
        DistanceBand::FifteenK | DistanceBand::HalfMarathon => Entry {
            minimum_weeks: MIDDLE_MIN_WEEKS,
            thresholds: BTreeMap::from([
                weekly_threshold(),
                longest_threshold(HALF_BOOK_LONGEST_MILES),
            ]),
        },
        DistanceBand::Marathon => Entry {
            minimum_weeks: MARATHON_MIN_WEEKS,
            thresholds: BTreeMap::from([
                weekly_threshold(),
                longest_threshold(MARATHON_BOOK_LONGEST_MILES),
                (ReadinessSignal::RunsPerWeek, MARATHON_RUNS as f64),
            ]),
        },
    }
}

/// What `method` needs of a `band` race beyond the distance thresholds (SPEC AC 155); every method
/// answers.
fn method_thresholds(method: MethodId, band: DistanceBand) -> BTreeMap<ReadinessSignal, f64> {
    match method {
        MethodId::Daniels => BTreeMap::new(),
        MethodId::Singles => {
            if band == DistanceBand::Marathon {
                BTreeMap::from([
                    (
                        ReadinessSignal::WeeklyTime,
                        SINGLES_MARATHON_WEEKLY_HOURS as f64 * SECONDS_PER_HOUR as f64,
                    ),
                    (ReadinessSignal::HistoryWeeks, HISTORY_WEEKS as f64),
                ])
            } else {
                BTreeMap::from([(
                    ReadinessSignal::WeeklyTime,
                    SINGLES_WEEKLY_HOURS as f64 * SECONDS_PER_HOUR as f64,
                )])
            }
        }
    }
}

/// The longest of the marathon, half and 10K whose performance tier `signals` already meet for
/// `method` (Daniels unless given; Kotlin's default argument, so callers pass it); else the longest
/// of the marathon, half, 10K and 5K whose finishing plan they already join and whose
/// [`completion_weeks`] fit [`SUGGESTION_WEEKS`]; the 5K when none does, as with no recent running
/// (AC 156–158).
pub fn suggest(signals: &ReadinessSignals, method: MethodId) -> f64 {
    SUGGESTIONS
        .iter()
        .find(|&&d| d > FIVE_K_M && failures(d, signals, method).is_empty())
        .or_else(|| {
            SUGGESTIONS.iter().find(|&&d| {
                join_week(&finishing_plan(DistanceBand::of(d)), signals) > 0
                    && completion_weeks(d, signals) <= SUGGESTION_WEEKS
            })
        })
        .copied()
        .unwrap_or(FIVE_K_M)
}

/// Each threshold of a `distance_m` race that `signals` miss, in signal order; a signal with no
/// value misses (AC 154, 155).
pub fn failures(
    distance_m: f64,
    signals: &ReadinessSignals,
    method: MethodId,
) -> Vec<ReadinessFailure> {
    let band = DistanceBand::of(distance_m);
    // Kotlin's `entry(band).thresholds + methodThresholds(method, band)`, a map union; a
    // `BTreeMap` iterates in signal order, as `.entries.sortedBy { it.key }` does.
    let mut thresholds = entry(band).thresholds;
    thresholds.extend(method_thresholds(method, band));
    thresholds
        .iter()
        .filter_map(|(&signal, &threshold)| {
            let value = match signal {
                ReadinessSignal::WeeklyDistance => signals.weekly_distance_m,
                ReadinessSignal::LongestRun => signals.longest_run_m,
                ReadinessSignal::RunsPerWeek => signals.runs_per_week.map(|r| r as f64),
                ReadinessSignal::WeeklyTime => signals.weekly_time_sec,
                ReadinessSignal::HistoryWeeks => Some(signals.weeks_with_runs as f64),
            };
            match value {
                None => Some(ReadinessFailure::new(signal, None, threshold)),
                Some(v) if v < threshold => Some(ReadinessFailure::new(signal, Some(v), threshold)),
                _ => None,
            }
        })
        .collect()
}

/// The fewest full weeks a `distance_m` race's plan should have (SPEC AC 159).
pub fn minimum_weeks(distance_m: f64) -> i32 {
    entry(DistanceBand::of(distance_m)).minimum_weeks
}

/// The note for a `distance_m` race from `start_date` to `race_date`. The completion check always
/// shows: the plan's full weeks against [`completion_weeks`], with, when they fall short, the longest
/// of the [`SUGGESTIONS`] shorter than `distance_m` whose finishing plan they fit. With no `failures`
/// the performance check shows once completion passes: the plan's weeks against
/// [`minimum_weeks`], with, when they fall short, the longest shorter distance whose thresholds pass
/// and whose minimum weeks fit; a base already there adds nothing to a completion line that falls
/// short, and an athlete who joins no week of the finishing plan, as with no recent running, has no
/// base to improve from (QA-11). With failures it shows only when `goal_set`, a goal the user typed
/// (user feedback 2026-12-05): the base to build first, or, short of completion, later. A shorter
/// race is offered only when the plan has the shortest plan's weeks. Either check's earliest race
/// date is the first with `race_date`'s weekday whose plan has the weeks it needs, and never fewer
/// than the shortest plan.
pub fn note(
    distance_m: f64,
    signals: &ReadinessSignals,
    method: MethodId,
    start_date: NaiveDate,
    race_date: NaiveDate,
    goal_set: bool,
) -> ReadinessNote {
    let full_weeks = plan_request_validator::full_weeks(start_date, race_date);
    let instead = |weeks: i32, fits: &dyn Fn(f64) -> bool| -> Option<RaceAlternative> {
        if full_weeks >= weeks {
            return None;
        }
        let folder_start = calendar_math::monday_on_or_before(start_date);
        let plan_weeks = weeks.max(calendar_math::PLAN_WEEKS_MIN);
        let earliest = folder_start
            + chrono::Duration::weeks(
                (calendar_math::lead_in_weeks(folder_start, Some(start_date)) + plan_weeks - 1)
                    as i64,
            )
            + chrono::Duration::days(race_date.weekday().num_days_from_monday() as i64);
        // No plan is shorter than the shortest, so fewer weeks fit no shorter race either.
        let shorter = SUGGESTIONS
            .iter()
            .find(|&&d| d < distance_m && full_weeks >= SHORT_MIN_WEEKS && fits(d));
        Some(RaceAlternative::new(shorter.copied(), earliest))
    };
    let needed = completion_weeks(distance_m, signals);
    let finishing = finishing_plan(DistanceBand::of(distance_m));
    let joined = join_week(&finishing, signals);
    let completion = CompletionCheck {
        weeks_needed: needed,
        instead: instead(needed, &|d: f64| completion_weeks(d, signals) <= full_weeks),
        has_base: joined == finishing.weeks.len() as i32,
    };
    let finishing_ok = completion.instead.is_none();
    let failures_list = failures(distance_m, signals, method);
    // A distance with no tier (the 5K, the mile) still needs a base from real running, at least the
    // finishing plan's first week, before the athlete is ready to improve at it: never beside "with
    // no recent running" (QA-11).
    let shows = if failures_list.is_empty() {
        finishing_ok && joined > 0
    } else {
        goal_set
    };
    let performance = if shows {
        let minimum = minimum_weeks(distance_m);
        let short = if failures_list.is_empty() {
            instead(minimum, &|d: f64| {
                failures(d, signals, method).is_empty() && minimum_weeks(d) <= full_weeks
            })
        } else {
            None
        };
        Some(PerformanceCheck::new(
            failures_list.clone(),
            minimum,
            short,
        ))
    } else {
        None
    };
    ReadinessNote::new(
        distance_m,
        signals.weekly_distance_m,
        signals.longest_run_m,
        full_weeks,
        completion,
        performance,
    )
}

/// The note for a `distance_m` race before a race date is set: the performance check's base advice,
/// None when `failures` are none.
pub fn base_note(
    distance_m: f64,
    signals: &ReadinessSignals,
    method: MethodId,
) -> Option<BaseReadinessNote> {
    let failures_list = failures(distance_m, signals, method);
    (!failures_list.is_empty())
        .then(|| BaseReadinessNote::new(distance_m, failures_list))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::{HALF_MARATHON_M, METERS_PER_MILE};
    use crate::english_date_format::format_english_date;
    use crate::training_method::MethodId;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `RaceReadinessCommonTest.kt` (desktop JVM copy).
    #[test]
    fn short_plan_suggests_a_later_race_and_preserves_its_weekday() {
        let signals = ReadinessSignals::new(
            Some(6.3 * METERS_PER_MILE),
            Some(7.1 * METERS_PER_MILE),
            Some(3),
            None,
            26,
        );
        let note = note(
            HALF_MARATHON_M,
            &signals,
            MethodId::Daniels,
            d(2027, 3, 10),
            d(2027, 5, 23),
            false,
        );
        assert_eq!(note.full_weeks, 10);
        assert_eq!(note.completion.weeks_needed, 18);
        assert_eq!(
            note.completion.instead.expect("short of 18 weeks").earliest_race_date,
            d(2027, 7, 18)
        );
        assert!(note.performance.is_none());
    }

    #[test]
    fn readiness_date_matches_desktop_english_presentation() {
        assert_eq!(format_english_date(d(2026, 12, 9)), "9 Dec 2026");
        assert_eq!(format_english_date(d(0, 1, 1)), "1 Jan 0001");
        assert_eq!(format_english_date(d(-1, 1, 1)), "1 Jan 0002");
        assert_eq!(format_english_date(d(10000, 1, 1)), "1 Jan +10000");
    }
}