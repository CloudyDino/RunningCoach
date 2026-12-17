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
pub const CHECKING_LINE: &str = "Checking whether this plan builds to the race's needs.";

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
        base_first_line(
            race_name(self.distance_m).as_str(),
            &self.failures,
            threshold,
        )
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
    let fix = match runs {
        Some(runs)
            if runs <= *plan_request_validator::runs_per_week().end() && runs <= fit.free_days =>
        {
            format!("With {runs} runs a week, every run could stay within it.")
        }
        Some(runs) if runs > fit.free_days => {
            "Freeing more days to run would bring them within it.".to_string()
        }
        _ => "More runs a week would bring them within it.".to_string(),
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
fn consider_instead(instead: &RaceAlternative, race_name: &dyn Fn(f64) -> String) -> String {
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
        plan.from_scratch_weeks
            .min(plan.weeks.len() as i32 - joined + 1)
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
        Some(PerformanceCheck::new(failures_list.clone(), minimum, short))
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
    (!failures_list.is_empty()).then(|| BaseReadinessNote::new(distance_m, failures_list))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::{
        FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, TEN_K_M,
    };
    use crate::decimal_format::{format_decimal, format_one_decimal};
    use crate::english_date_format::format_english_date;
    use crate::training_method::MethodId;

    const HOUR_SEC: f64 = 3600.0;
    const TICK_MILES: f64 = 1e-6;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn miles(value: f64) -> f64 {
        value * METERS_PER_MILE
    }

    // From Monday 8 Mar, Sunday 23 May is in full week 11.
    fn start() -> NaiveDate {
        d(2027, 3, 8)
    }

    fn eleven_weeks() -> NaiveDate {
        d(2027, 5, 23)
    }

    fn user_signals() -> ReadinessSignals {
        ReadinessSignals::new(
            Some(6.3 * METERS_PER_MILE),
            Some(7.1 * METERS_PER_MILE),
            Some(3),
            None,
            26,
        )
    }

    fn ready() -> ReadinessSignals {
        ReadinessSignals::new(
            Some(40.0 * METERS_PER_MILE),
            Some(13.0 * METERS_PER_MILE),
            Some(5),
            None,
            26,
        )
    }

    fn sig(weekly_miles: f64, longest_miles: f64, runs: Option<i32>) -> ReadinessSignals {
        sig_full(weekly_miles, longest_miles, runs, None, HISTORY_WEEKS)
    }

    fn sig_hours(
        weekly_miles: f64,
        longest_miles: f64,
        runs: Option<i32>,
        hours: f64,
    ) -> ReadinessSignals {
        sig_full(
            weekly_miles,
            longest_miles,
            runs,
            Some(hours),
            HISTORY_WEEKS,
        )
    }

    fn sig_hours_weeks(
        weekly_miles: f64,
        longest_miles: f64,
        runs: Option<i32>,
        hours: f64,
        weeks_with_runs: i32,
    ) -> ReadinessSignals {
        sig_full(
            weekly_miles,
            longest_miles,
            runs,
            Some(hours),
            weeks_with_runs,
        )
    }

    fn sig_full(
        weekly_miles: f64,
        longest_miles: f64,
        runs: Option<i32>,
        hours: Option<f64>,
        weeks_with_runs: i32,
    ) -> ReadinessSignals {
        ReadinessSignals::new(
            Some(weekly_miles * METERS_PER_MILE),
            Some(longest_miles * METERS_PER_MILE),
            runs,
            hours.map(|h| h * HOUR_SEC),
            weeks_with_runs,
        )
    }

    // Figures the athlete has to one decimal, thresholds whole, as the plan builder shows them in miles and hours.
    fn value(signal: ReadinessSignal, v: f64) -> String {
        match signal {
            ReadinessSignal::WeeklyDistance | ReadinessSignal::LongestRun => {
                format!("{} mi", format_one_decimal(v / METERS_PER_MILE))
            }
            _ => format_decimal(v).expect("finite"),
        }
    }

    fn threshold(signal: ReadinessSignal, v: f64) -> String {
        match signal {
            ReadinessSignal::WeeklyDistance | ReadinessSignal::LongestRun => {
                format!("{} mi", java_round(v / METERS_PER_MILE))
            }
            ReadinessSignal::WeeklyTime => format!("{} h", java_round(v / HOUR_SEC)),
            _ => format_decimal(v).expect("finite"),
        }
    }

    /// Kotlin's `Math.round(Double)`: ties toward positive infinity.
    fn java_round(v: f64) -> i64 {
        (v + 0.5).floor() as i64
    }

    fn race_name(distance_m: f64) -> String {
        if distance_m == METERS_PER_MILE {
            "mile".to_string()
        } else if distance_m == FIVE_K_M {
            "5K".to_string()
        } else if distance_m == FIFTEEN_K_M {
            "15K".to_string()
        } else if distance_m == TEN_K_M {
            "10K".to_string()
        } else if distance_m == HALF_MARATHON_M {
            "half marathon".to_string()
        } else if distance_m == MARATHON_M {
            "marathon".to_string()
        } else {
            panic!("unknown distance {distance_m}")
        }
    }

    /// Mirrors the test's private `note` helper: `RaceReadiness.note(distanceM, signals, DANIELS, START, raceDate, goalSet)`.
    fn note_from(
        distance_m: f64,
        signals: &ReadinessSignals,
        race_date: NaiveDate,
        goal_set: bool,
    ) -> ReadinessNote {
        note(
            distance_m,
            signals,
            MethodId::Daniels,
            start(),
            race_date,
            goal_set,
        )
    }

    fn lines_of(n: &ReadinessNote) -> Vec<ReadinessLine> {
        n.lines(&value, &threshold, &race_name)
    }

    // --- Mirrors of RaceReadinessCommonTest.kt (desktop JVM copy) ---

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
            note.completion
                .instead
                .expect("short of 18 weeks")
                .earliest_race_date,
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

    // --- Mirrors of RaceReadinessTest.kt (JVM-only) ---
    //
    // Test 1 (`shared date presentation matches desktop for each month and extended years`) is a
    // java.time-vs-Kotlin formatter cross-check and is NOT mirrored here; the Rust formatter is
    // covered by `readiness_date_matches_desktop_english_presentation` and the english_date_format
    // module's own tests. See docs/MIGRATION.md.

    #[test]
    fn the_suggestion_is_the_longest_distance_whose_performance_tier_the_athlete_meets_else_whose_finishing_plan_fits_12_weeks(
    ) {
        let fixtures = [
            // Pfitzinger's tier met: 25 mi and long runs of 8, 9 and 11 mi, the marathon with 4 runs a week.
            (sig(40.0, 13.0, Some(5)), MARATHON_M),
            (sig(44.0, 20.0, Some(5)), MARATHON_M),
            (sig(40.0, 13.0, Some(3)), HALF_MARATHON_M),
            (sig(29.0, 9.0, Some(5)), HALF_MARATHON_M),
            // The half's finishing plan would take 10 weeks, but the 10K's tier is met and the half's is not.
            (sig(26.0, 8.0, Some(4)), TEN_K_M),
            // The marathon's finishing plan fits 12 weeks from week 9, but its tier wants an 11 mi long run.
            (sig(45.0, 10.0, Some(5)), HALF_MARATHON_M),
            // Under every tier: joining the half's plan at week 7 leaves 12 weeks, a hair under its volume 13.
            (sig(23.0, 7.0, Some(4)), HALF_MARATHON_M),
            (sig(23.0 - TICK_MILES, 7.0, Some(4)), TEN_K_M),
            (sig(16.0, 4.0, Some(4)), TEN_K_M),
            (sig(15.0, 6.0, Some(4)), FIVE_K_M),
            (sig(6.3, 7.1, Some(3)), FIVE_K_M),
        ];
        for (s, expected) in fixtures {
            assert_eq!(expected, suggest(&s, MethodId::Daniels), "{s:?}");
        }
    }

    #[test]
    fn singles_suggestion_also_needs_copelands_4_h_a_week_for_a_tier_and_7_h_with_26_weeks_of_history_for_the_marathon(
    ) {
        // Under 4 h every tier misses: the half's finishing plan, joined at its last week, fits.
        assert_eq!(
            HALF_MARATHON_M,
            suggest(&sig_hours(40.0, 13.0, Some(5), 3.5), MethodId::Singles)
        );
        assert_eq!(
            MARATHON_M,
            suggest(&sig_hours(40.0, 13.0, Some(5), 3.5), MethodId::Daniels),
            "Daniels reads no hours"
        );
        assert_eq!(
            MARATHON_M,
            suggest(&sig_hours(45.0, 14.0, Some(6), 7.5), MethodId::Singles)
        );
        assert_eq!(
            HALF_MARATHON_M,
            suggest(
                &sig_hours_weeks(45.0, 14.0, Some(6), 7.5, 20),
                MethodId::Singles
            )
        );
        assert_eq!(
            HALF_MARATHON_M,
            suggest(&sig_hours(45.0, 14.0, Some(6), 6.5), MethodId::Singles)
        );
        assert_eq!(
            TEN_K_M,
            suggest(&sig_hours(26.0, 8.0, Some(4), 4.0), MethodId::Singles)
        );
    }

    #[test]
    fn singles_completion_fallback_reads_no_hours_so_under_4_h_a_week_it_can_still_suggest_the_marathon(
    ) {
        // 45 mi with a 10 mi long run on 3.5 h a week meets no Singles tier, but already joins the marathon's finishing
        // plan within its 12 weeks; Daniels meets the half's tier first.
        let signals = sig_hours(45.0, 10.0, Some(5), 3.5);

        assert!(failures(HALF_MARATHON_M, &signals, MethodId::Daniels).is_empty());
        assert!(failures(TEN_K_M, &signals, MethodId::Singles)
            .iter()
            .any(|f| f.signal == ReadinessSignal::WeeklyTime));
        assert_eq!(MARATHON_M, suggest(&signals, MethodId::Singles));
        assert_eq!(HALF_MARATHON_M, suggest(&signals, MethodId::Daniels));
    }

    #[test]
    fn no_recent_running_suggests_a_5k() {
        assert_eq!(
            FIVE_K_M,
            suggest(
                &ReadinessSignals::new(None, None, None, None, 0),
                MethodId::Daniels
            )
        );
    }

    #[test]
    fn each_threshold_passes_at_its_value_and_fails_just_under_it_a_missing_value_failing() {
        let ready = sig_hours(25.0, 11.0, Some(4), 7.0);
        let tick = 1e-6;
        let daniels = |dd: f64, s: &ReadinessSignals| {
            failures(dd, s, MethodId::Daniels)
                .iter()
                .map(|f| f.signal)
                .collect::<Vec<_>>()
        };
        let singles = |dd: f64, s: &ReadinessSignals| {
            failures(dd, s, MethodId::Singles)
                .iter()
                .map(|f| f.signal)
                .collect::<Vec<_>>()
        };

        for distance in [
            METERS_PER_MILE,
            FIVE_K_M,
            TEN_K_M,
            FIFTEEN_K_M,
            HALF_MARATHON_M,
            MARATHON_M,
        ] {
            assert!(daniels(distance, &ready).is_empty(), "{distance}");
            assert!(singles(distance, &ready).is_empty(), "{distance}");
        }
        assert!(
            daniels(FIVE_K_M, &ReadinessSignals::new(None, None, None, None, 0)).is_empty(),
            "AC 154 5K: none"
        );
        assert_eq!(
            vec![ReadinessSignal::WeeklyDistance],
            daniels(
                TEN_K_M,
                &ReadinessSignals {
                    weekly_distance_m: Some(miles(25.0) - tick),
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::LongestRun],
            daniels(
                TEN_K_M,
                &ReadinessSignals {
                    longest_run_m: Some(miles(8.0) - tick),
                    ..ready.clone()
                }
            )
        );
        assert!(daniels(
            TEN_K_M,
            &ReadinessSignals {
                longest_run_m: Some(miles(8.0)),
                ..ready.clone()
            }
        )
        .is_empty());
        assert_eq!(
            vec![ReadinessSignal::LongestRun],
            daniels(
                FIFTEEN_K_M,
                &ReadinessSignals {
                    longest_run_m: Some(miles(9.0) - tick),
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::LongestRun],
            daniels(
                HALF_MARATHON_M,
                &ReadinessSignals {
                    longest_run_m: Some(miles(9.0) - tick),
                    ..ready.clone()
                }
            )
        );
        assert!(daniels(
            HALF_MARATHON_M,
            &ReadinessSignals {
                longest_run_m: Some(miles(9.0)),
                runs_per_week: Some(3),
                ..ready.clone()
            }
        )
        .is_empty());
        assert_eq!(
            vec![ReadinessSignal::LongestRun],
            daniels(
                MARATHON_M,
                &ReadinessSignals {
                    longest_run_m: Some(miles(11.0) - tick),
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::RunsPerWeek],
            daniels(
                MARATHON_M,
                &ReadinessSignals {
                    runs_per_week: Some(3),
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::RunsPerWeek],
            daniels(
                MARATHON_M,
                &ReadinessSignals {
                    runs_per_week: None,
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::WeeklyTime],
            singles(
                METERS_PER_MILE,
                &ReadinessSignals {
                    weekly_time_sec: Some(14_400.0 - tick),
                    ..ready.clone()
                }
            )
        );
        assert!(singles(
            HALF_MARATHON_M,
            &ReadinessSignals {
                weekly_time_sec: Some(14_400.0),
                ..ready.clone()
            }
        )
        .is_empty());
        assert_eq!(
            vec![ReadinessSignal::WeeklyTime],
            singles(
                MARATHON_M,
                &ReadinessSignals {
                    weekly_time_sec: Some(25_200.0 - tick),
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::HistoryWeeks],
            singles(
                MARATHON_M,
                &ReadinessSignals {
                    weeks_with_runs: 25,
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![ReadinessSignal::WeeklyTime],
            singles(
                TEN_K_M,
                &ReadinessSignals {
                    weekly_time_sec: None,
                    ..ready.clone()
                }
            )
        );
        assert_eq!(
            vec![
                ReadinessFailure::new(ReadinessSignal::WeeklyDistance, None, miles(25.0)),
                ReadinessFailure::new(ReadinessSignal::LongestRun, None, miles(11.0)),
            ],
            failures(
                MARATHON_M,
                &ReadinessSignals {
                    weekly_distance_m: None,
                    longest_run_m: None,
                    ..ready.clone()
                },
                MethodId::Daniels
            )
        );
    }

    #[test]
    fn the_minimum_weeks_are_12_for_the_marathon_8_for_the_10k_to_the_half_and_6_for_shorter_races()
    {
        assert_eq!(
            vec![6, 6, 8, 8, 8, 12],
            [
                METERS_PER_MILE,
                FIVE_K_M,
                TEN_K_M,
                FIFTEEN_K_M,
                HALF_MARATHON_M,
                MARATHON_M
            ]
            .map(minimum_weeks)
        );
    }

    #[test]
    fn the_join_point_is_the_last_week_whose_volume_and_long_run_and_every_earlier_weeks_the_athlete_runs(
    ) {
        // Each distance's (weekly, longest) in miles to the weeks its finishing plan takes, at and just under each boundary.
        let fixtures: [(f64, Vec<(ReadinessSignals, i32)>); 4] = [
            (
                FIVE_K_M,
                vec![
                    (sig(0.0, 0.0, None), 9),
                    (sig(12.0, 4.0, Some(4)), 9),
                    (sig(18.0 - TICK_MILES, 6.0, Some(4)), 9),
                    (sig(18.0, 6.0, Some(4)), 8),
                    (sig(26.0, 6.0, Some(4)), 1),
                ],
            ),
            (
                TEN_K_M,
                vec![
                    (sig(16.0, 4.0, Some(4)), 9),
                    (sig(24.0, 7.0 - TICK_MILES, Some(4)), 9),
                    (sig(24.0, 7.0, Some(4)), 8),
                    (sig(29.0, 8.0, Some(4)), 1),
                ],
            ),
            (
                HALF_MARATHON_M,
                vec![
                    (sig(7.0 - TICK_MILES, 3.0, Some(4)), 18),
                    (sig(7.0, 3.0, Some(4)), 18),
                    (sig(9.0, 3.0, Some(4)), 17),
                    (sig(28.0, 8.0, Some(4)), 8),
                    // Week 13's 31 mi follows week 12's 32: joining past week 11 needs the 32.
                    (sig(31.0, 10.0, Some(4)), 8),
                    (sig(32.0, 10.0, Some(4)), 1),
                ],
            ),
            (
                MARATHON_M,
                vec![
                    (sig(15.0, 3.0, Some(4)), 18),
                    (sig(23.0, 6.0, Some(4)), 17),
                    (sig(45.0, 18.0 - TICK_MILES, Some(4)), 7),
                    (sig(45.0, 18.0, Some(4)), 5),
                    (sig(50.0, 23.0, Some(4)), 1),
                ],
            ),
        ];
        for (distance, cases) in fixtures {
            for (s, weeks) in cases {
                assert_eq!(weeks, completion_weeks(distance, &s), "{distance} {s:?}");
            }
        }
        // The mile reads the 5K's plan and the 15K the half's.
        assert_eq!(
            8,
            completion_weeks(METERS_PER_MILE, &sig(18.0, 6.0, Some(4)))
        );
        assert_eq!(8, completion_weeks(FIFTEEN_K_M, &sig(28.0, 8.0, Some(4))));
    }

    #[test]
    fn the_users_6_3_mi_weeks_and_7_1_mi_long_run_are_in_a_good_spot_for_a_10k_in_11_weeks_told_with_a_goal_what_racing_it_takes(
    ) {
        // Without a typed goal the line under the tier waits for one (user feedback 2026-12-05).
        assert_eq!(
            1,
            lines_of(&note_from(TEN_K_M, &user_signals(), eleven_weeks(), false)).len()
        );
        let note = note_from(TEN_K_M, &user_signals(), eleven_weeks(), true);

        assert_eq!(11, note.full_weeks);
        assert_eq!(
            vec![
                ReadinessLine::new(
                    "You're in a good spot to finish a 10K: from 6.3 mi a week and a longest recent run of 7.1 mi, a \
                     beginner's plan takes 9 weeks and you have 11."
                        .to_string(),
                    true,
                ),
                ReadinessLine::new(
                    "To race a 10K for time, build your base first: raise your weekly mileage to 25 mi and your long run \
                     to 8 mi before focusing on improving this distance."
                        .to_string(),
                    false,
                ),
            ],
            lines_of(&note)
        );
    }

    #[test]
    fn a_both_checks_pass() {
        let note = note_from(HALF_MARATHON_M, &ready(), eleven_weeks(), true);

        assert_eq!(
            vec![
                ReadinessLine::new(
                    // Past the finishing plan's peak, its weeks are behind the athlete (QA-10).
                    "You're in a good spot to finish a half marathon: from 40.0 mi a week and a longest recent run of \
                     13.0 mi, you already have the base a beginner's plan builds."
                        .to_string(),
                    true,
                ),
                ReadinessLine::new(
                    "You're ready to train to improve your half marathon time.".to_string(),
                    true
                ),
            ],
            lines_of(&note)
        );
    }

    #[test]
    fn b_completion_passes_but_the_base_is_short_of_the_performance_tier() {
        let note = note_from(
            HALF_MARATHON_M,
            &sig(20.0, 9.0, Some(4)),
            d(2027, 6, 20),
            true,
        );

        assert_eq!(15, note.full_weeks);
        assert_eq!(13, note.completion.weeks_needed);
        assert!(note.completion.instead.is_none());
        assert_eq!(
            vec![ReadinessSignal::WeeklyDistance],
            note.performance
                .as_ref()
                .unwrap()
                .failures
                .iter()
                .map(|f| f.signal)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            "To race a half marathon for time, build your base first: raise your weekly mileage to 25 mi before focusing \
             on improving this distance.",
            lines_of(&note).last().unwrap().text
        );
    }

    #[test]
    fn c_completion_falls_short_offering_a_shorter_race_or_the_earliest_date_and_with_no_goal_shows_no_performance_line(
    ) {
        let note = note_from(HALF_MARATHON_M, &user_signals(), eleven_weeks(), false);

        assert_eq!(
            CompletionCheck::new(
                18,
                Some(RaceAlternative::new(Some(TEN_K_M), d(2027, 7, 11)))
            ),
            note.completion
        );
        assert!(note.performance.is_none());
        assert_eq!(
            vec![ReadinessLine::new(
                "Not yet in a good spot to finish a half marathon: from 6.3 mi a week and a longest recent run of 7.1 mi, \
                 a beginner's plan takes 18 weeks and you have 11. Focus on finishing: consider a 10K, or a race on or \
                 after 11 Jul 2027."
                    .to_string(),
                false,
            )],
            lines_of(&note)
        );
        // The earliest date is the first race on the same weekday whose plan has the 18 weeks; no shorter race fits 5 weeks.
        assert_eq!(
            18,
            note_from(HALF_MARATHON_M, &user_signals(), d(2027, 7, 11), false).full_weeks
        );
        assert!(
            note_from(HALF_MARATHON_M, &user_signals(), d(2027, 7, 11), false)
                .completion
                .instead
                .is_none()
        );
        assert_eq!(
            RaceAlternative::new(None, d(2027, 7, 11)),
            note_from(HALF_MARATHON_M, &user_signals(), d(2027, 4, 11), false)
                .completion
                .instead
                .unwrap()
        );
        // A 5K needing 4 weeks in a 3-week plan: the earliest date still gives the shortest plan, 6 weeks.
        let close = note_from(FIVE_K_M, &sig(21.0, 6.0, Some(4)), d(2027, 3, 28), false);
        assert_eq!(
            CompletionCheck::new(4, Some(RaceAlternative::new(None, d(2027, 4, 18)))),
            close.completion
        );
    }

    #[test]
    fn d_the_base_is_there_but_the_weeks_are_short_of_a_performance_plan_offering_a_shorter_race_or_a_later_date(
    ) {
        // From Monday 8 Mar, Sunday 25 Apr is in full week 7: a 10K needs 8, a 5K 6.
        let note = note_from(TEN_K_M, &ready(), d(2027, 4, 25), true);

        assert!(note.completion.instead.is_none());
        assert_eq!(
            PerformanceCheck::new(
                vec![],
                8,
                Some(RaceAlternative::new(Some(FIVE_K_M), d(2027, 5, 2)))
            ),
            note.performance.clone().unwrap()
        );
        assert_eq!(
            ReadinessLine::new(
                "You have the base to race a 10K for time, but 7 weeks is short of the 8 a performance plan needs: \
                 consider a 5K, or a race on or after 2 May 2027."
                    .to_string(),
                false,
            ),
            lines_of(&note).last().unwrap().clone()
        );
    }

    #[test]
    fn short_of_completion_a_goal_shows_the_base_to_build_later_and_without_one_the_performance_line_under_the_tier_never_shows(
    ) {
        let no_goal = note_from(HALF_MARATHON_M, &user_signals(), eleven_weeks(), false);
        let goal = note_from(HALF_MARATHON_M, &user_signals(), eleven_weeks(), true);
        assert_eq!(1, lines_of(&no_goal).len());
        assert_eq!(
            vec![false, false],
            lines_of(&goal).iter().map(|l| l.good).collect::<Vec<_>>()
        );
        assert_eq!(
            "Focus on finishing this one first; to race a half marathon for time later, build to 25 mi/week and a long \
             run of 9 mi.",
            lines_of(&goal).last().unwrap().text
        );
        assert_eq!(
            1,
            lines_of(&note_from(TEN_K_M, &user_signals(), eleven_weeks(), false)).len(),
            "completion passes, still no goal"
        );
        assert_eq!(
            2,
            lines_of(&note_from(TEN_K_M, &user_signals(), eleven_weeks(), true)).len(),
            "completion passes: the base first"
        );
        // Every threshold missed is named, the habits too.
        assert_eq!(
            "Focus on finishing this one first; to race a marathon for time later, build to 25 mi/week, a long run of \
             11 mi and 4 runs/week.",
            lines_of(&note_from(
                MARATHON_M,
                &sig(15.0, 6.0, Some(3)),
                d(2027, 5, 30),
                true
            ))
            .last()
            .unwrap()
            .text
        );
    }

    #[test]
    fn the_performance_line_never_says_ready_while_completion_falls_short_and_says_nothing_when_the_base_is_already_there(
    ) {
        // Marathon, 40 mi weeks and a 13 mi long run, 12 weeks out: Pfitzinger's tier passes, but the finishing plan's
        // week 9 is 45 mi, so it takes 13 weeks.
        for goal_set in [true, false] {
            let marathon = note_from(MARATHON_M, &ready(), d(2027, 5, 30), goal_set);

            assert_eq!(12, marathon.full_weeks);
            assert_eq!(13, marathon.completion.weeks_needed);
            assert!(marathon.performance.is_none(), "goal set: {goal_set}");
            assert_eq!(
                vec![false],
                lines_of(&marathon)
                    .iter()
                    .map(|l| l.good)
                    .collect::<Vec<_>>()
            );
            assert!(lines_of(&marathon)
                .iter()
                .all(|l| !l.text.contains("ready to train")));
        }
        // Half, 25 mi weeks and a 9 mi long run: the finishing plan takes 11 weeks; with 8 to 10 only the completion line
        // shows, and with 11 both lines are green.
        let half_base = sig(25.0, 9.0, Some(4));
        for race in [d(2027, 5, 2), d(2027, 5, 9), d(2027, 5, 16)] {
            let half = note_from(HALF_MARATHON_M, &half_base, race, true);

            assert_eq!(11, half.completion.weeks_needed);
            assert_eq!(
                vec![false],
                lines_of(&half).iter().map(|l| l.good).collect::<Vec<_>>(),
                "{race}"
            );
            assert!(
                lines_of(&half)
                    .iter()
                    .all(|l| !l.text.contains("ready to train")),
                "{race}"
            );
        }
        assert_eq!(
            ReadinessLine::new(
                "You're ready to train to improve your half marathon time.".to_string(),
                true
            ),
            lines_of(&note_from(
                HALF_MARATHON_M,
                &half_base,
                eleven_weeks(),
                true
            ))
            .last()
            .unwrap()
            .clone()
        );
    }

    #[test]
    fn a_shorter_race_is_offered_only_when_the_plan_has_the_shortest_plans_6_weeks() {
        // A 10K from 26 mi weeks and a 6 mi long run takes 9 weeks, a 5K 1.
        let base = sig(26.0, 6.0, Some(4));

        assert_eq!(
            RaceAlternative::new(None, d(2027, 5, 9)),
            note_from(TEN_K_M, &base, d(2027, 3, 28), false)
                .completion
                .instead
                .unwrap(),
            "3 weeks: no plan fits"
        );
        assert!(
            note_from(TEN_K_M, &base, d(2027, 4, 11), false)
                .completion
                .instead
                .and_then(|i| i.suggested_m)
                .is_none(),
            "5 weeks"
        );
        assert_eq!(
            FIVE_K_M,
            note_from(TEN_K_M, &base, d(2027, 4, 18), false)
                .completion
                .instead
                .unwrap()
                .suggested_m
                .unwrap(),
            "6 weeks"
        );
    }

    #[test]
    fn one_week_to_the_race_reads_as_one_week() {
        let note = note_from(TEN_K_M, &ready(), d(2027, 3, 14), true);

        assert_eq!(
            vec![
                ReadinessLine::new(
                    "You're in a good spot to finish a 10K: from 40.0 mi a week and a longest recent run of 13.0 mi, you \
                     already have the base a beginner's plan builds."
                        .to_string(),
                    true,
                ),
                ReadinessLine::new(
                    "You have the base to race a 10K for time, but 1 week is short of the 8 a performance plan needs: \
                     consider a race on or after 2 May 2027."
                        .to_string(),
                    false,
                ),
            ],
            lines_of(&note)
        );
    }

    #[test]
    fn before_a_race_date_is_set_the_base_advice_names_the_thresholds_missed_and_none_shows_with_the_base_there(
    ) {
        let novice = sig(15.0, 6.0, Some(4));
        let base = base_note(MARATHON_M, &novice, MethodId::Daniels)
            .expect("a marathon has a tier to miss");

        assert_eq!(
            failures(MARATHON_M, &novice, MethodId::Daniels),
            base.failures
        );
        assert_eq!(
            ReadinessLine::new(
                "To race a marathon for time, build your base first: raise your weekly mileage to 25 mi and your long run \
                 to 11 mi before focusing on improving this distance."
                    .to_string(),
                false,
            ),
            base.line(&threshold, &race_name)
        );
        assert!(
            base_note(FIVE_K_M, &novice, MethodId::Daniels).is_none(),
            "a 5K has no tier"
        );
        assert!(base_note(MARATHON_M, &ready(), MethodId::Daniels).is_none());
        assert_eq!(
            vec![ReadinessSignal::WeeklyTime],
            base_note(FIVE_K_M, &novice, MethodId::Singles)
                .unwrap()
                .failures
                .iter()
                .map(|f| f.signal)
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn a_first_race_at_a_distance_with_a_goal_set_shows_both_checks_completion_first() {
        // A novice's first marathon, with no running yet and a goal typed.
        let note = note_from(
            MARATHON_M,
            &ReadinessSignals::new(None, None, None, None, 0),
            d(2027, 7, 11),
            true,
        );

        assert_eq!(
            vec![
                ReadinessLine::new(
                    "You're in a good spot to finish a marathon: with no recent running, a beginner's plan takes 18 weeks \
                     and you have 18."
                        .to_string(),
                    true,
                ),
                ReadinessLine::new(
                    "To race a marathon for time, build your base first: raise your weekly mileage to 25 mi, your long run \
                     to 11 mi and run 4 times a week before focusing on improving this distance."
                        .to_string(),
                    false,
                ),
            ],
            lines_of(&note)
        );
    }

    #[test]
    fn qa_11_with_no_recent_running_a_5k_which_has_no_tier_never_reads_as_ready_to_improve_beside_the_beginners_plan(
    ) {
        // An empty account, a goal typed: the completion line from scratch, and no performance line at all.
        let none = note_from(
            FIVE_K_M,
            &ReadinessSignals::new(None, None, None, None, 0),
            d(2027, 6, 6),
            true,
        );

        assert_eq!(
            vec![ReadinessLine::new(
                "You're in a good spot to finish a 5K: with no recent running, a beginner's plan takes 9 weeks and you \
                 have 13."
                    .to_string(),
                true,
            )],
            lines_of(&none)
        );
        // Running the 5K finishing plan's first week (12 mi, a 4 mi long run), the athlete has a base to improve from.
        let running = note_from(FIVE_K_M, &sig(12.0, 4.0, Some(4)), d(2027, 6, 6), true);
        assert_eq!(
            "You're ready to train to improve your 5K time.",
            lines_of(&running).last().unwrap().text
        );
    }

    #[test]
    fn qa_10_an_athlete_past_the_finishing_plans_peak_already_has_the_base_never_a_beginners_plan_of_1_week(
    ) {
        // 43.3 mi a week and a 14 mi long run, past the half's Just Finish peak of 32 mi and 10 mi.
        let note = note_from(
            HALF_MARATHON_M,
            &sig(43.3, 14.0, Some(6)),
            eleven_weeks(),
            false,
        );

        assert!(note.completion.has_base);
        let completion = lines_of(&note).first().unwrap().text.clone();
        assert!(
            completion.contains("you already have the base a beginner's plan builds"),
            "{completion}"
        );
        assert!(!completion.contains("takes 1 week"), "{completion}");
        // A week short of the peak, the plan's last week is still ahead.
        let short = note_from(
            HALF_MARATHON_M,
            &sig(31.0, 14.0, Some(6)),
            eleven_weeks(),
            false,
        );
        assert!(!short.completion.has_base);
        assert!(
            lines_of(&short)
                .first()
                .unwrap()
                .text
                .contains("a beginner's plan takes"),
            "{}",
            lines_of(&short).first().unwrap().text
        );
    }

    #[test]
    fn singles_reads_the_same_finishing_plans_and_its_performance_tier_needs_copelands_4_h_a_week()
    {
        let under_hours = sig_hours(40.0, 13.0, Some(5), 3.5);
        let singles = note(
            TEN_K_M,
            &under_hours,
            MethodId::Singles,
            start(),
            eleven_weeks(),
            true,
        );

        assert_eq!(
            note_from(TEN_K_M, &under_hours, eleven_weeks(), false).completion,
            singles.completion
        );
        assert_eq!(
            "To race a 10K for time, build your base first: raise your weekly running to 4 h before focusing on improving \
             this distance.",
            singles
                .lines(&value, &threshold, &race_name)
                .last()
                .unwrap()
                .text
        );
        let enough = note(
            TEN_K_M,
            &ReadinessSignals {
                weekly_time_sec: Some(4.0 * HOUR_SEC),
                ..under_hours
            },
            MethodId::Singles,
            start(),
            eleven_weeks(),
            true,
        );
        assert_eq!(
            "You're ready to train to improve your 10K time.",
            enough
                .lines(&value, &threshold, &race_name)
                .last()
                .unwrap()
                .text
        );
    }

    #[test]
    fn a_novices_marathon_is_a_good_spot_to_finish_from_18_weeks_out() {
        let novice = sig(15.0, 6.0, Some(4));

        assert!(
            note_from(MARATHON_M, &novice, d(2027, 7, 4), true)
                .completion
                .instead
                .is_some(),
            "17 weeks"
        );
        assert!(
            note_from(MARATHON_M, &novice, d(2027, 7, 11), true)
                .completion
                .instead
                .is_none(),
            "18 weeks"
        );
    }

    #[test]
    fn a_lead_in_leaves_the_weeks_to_the_race_at_full_weeks_and_moves_the_earliest_date_with_them()
    {
        // From Wednesday 10 Mar the lead-in is no full week, so Sunday 23 May is 10 full weeks out and 18 end on 18 Jul.
        let lead_in = note(
            HALF_MARATHON_M,
            &user_signals(),
            MethodId::Daniels,
            start() + chrono::Duration::days(2),
            eleven_weeks(),
            false,
        );

        assert_eq!(10, lead_in.full_weeks);
        assert_eq!(
            d(2027, 7, 18),
            lead_in.completion.instead.unwrap().earliest_race_date
        );
    }
}
