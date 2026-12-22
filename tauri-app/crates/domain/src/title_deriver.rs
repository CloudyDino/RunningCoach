//! Derives a workout title from its parsed steps, ported from `TitleDeriver.kt` (which was itself ported from
//! `R/scripts/plan_naming.py`). A title reads `<volume> + <feature>` with an additive `+`, so the volume is only
//! the easy, non-repeat portion, never a repeat-inclusive total; a distance is stated in the plan's unit, miles
//! or kilometres ([distance_figure], QA-6), and a metric rep as [metric_distance_text] shows it (`400 m`,
//! `1 km`). Idempotent: deriving with its own output as the current name returns that output.

use crate::decimal_format::{distance_figure, format_decimal, DecimalError};
use crate::num::kotlin_round;
use crate::num::KotlinSum;
use crate::time_format::{step_duration_text, whole_minutes};
use crate::workout_model::{
    metric_distance_text, step_labels, DistanceUnit, LeafStep, StepIntensity, StepNode, TitleStyle,
    WorkoutDoc,
};
use std::sync::LazyLock;

const BASE_EASY: &str = "Easy";
const BASE_LONG: &str = "Long Run";
const BASE_RACE: &str = "Race";

// Hand-written race titles are upper-case (`RACE ...`); generated ones carry a race-labelled step.
const RACE_NAME_MARKER: &str = "RACE";

// Absorbs intervals.icu's float error converting mi to m; a 1 mi rep (9 m off a round 100) stays in the plan's unit.
const METRIC_REP_TOLERANCE_M: f64 = 2.0;
const METRIC_REP_ROUNDING_M: f64 = 100.0;

// Insertion-ordered, so a step labelled with several names takes the first: T, I, R, then sub-T.
const WORK_KINDS: [(&str, &str); 4] = [
    (step_labels::T, "Threshold"),
    (step_labels::I, "Interval"),
    (step_labels::R, "Repetition"),
    (step_labels::SUB_T, "Sub-T"),
];
const STRIDE_LABELS: [&str; 2] = [step_labels::STRIDE, step_labels::STRIDES];
const HILL_SPRINT_LABELS: [&str; 2] = [step_labels::HILL_SPRINT, step_labels::HILL_SPRINTS];

static TRAILING_VOLUME: LazyLock<fancy_regex::Regex> =
    LazyLock::new(|| fancy_regex::Regex::new(r"\s+\d+(?:\.\d+)?\s*(?:mi|km|min)$").unwrap());

/// [doc]'s title, a distance stated in [unit]. Errors only when a distance cannot be formatted (a non-finite
/// metre count), which generated and parsed workouts never carry.
pub fn derive(
    doc: &WorkoutDoc,
    current_name: Option<&str>,
    style: TitleStyle,
    unit: DistanceUnit,
) -> Result<String, DecimalError> {
    let base = current_name
        .and_then(|n| {
            let stripped = TRAILING_VOLUME.replace_all(n, "");
            let trimmed = stripped.trim();
            if trimmed.is_empty() {
                None
            } else {
                Some(trimmed.to_string())
            }
        })
        .unwrap_or_else(|| default_base(doc).to_string());
    if let Some(feature) = feature_title(doc, style, unit)? {
        return Ok(feature);
    }
    if base.contains(RACE_NAME_MARKER)
        || doc.leaves().iter().any(|l| l.has_label(step_labels::RACE))
    {
        return Ok(base);
    }
    let leaves = doc.leaves();
    Ok(match style {
        TitleStyle::Distance => {
            let total: f64 = leaves
                .iter()
                .map(|l| l.distance_m.unwrap_or(0.0))
                .kotlin_sum();
            format!("{base} {}", distance(total, unit)?)
        }
        TitleStyle::Minutes => {
            let total_sec: i32 = leaves.iter().map(|l| l.duration_sec.unwrap_or(0)).sum();
            format!("{base} {} min", whole_minutes(total_sec as f64))
        }
    })
}

fn default_base(doc: &WorkoutDoc) -> &'static str {
    let leaves = doc.leaves();
    if leaves.iter().any(|l| l.has_label(step_labels::RACE)) {
        BASE_RACE
    } else if leaves.iter().any(|l| l.has_label(step_labels::LONG)) {
        BASE_LONG
    } else {
        BASE_EASY
    }
}

/// Title for a repeat session, strides/hill-sprint run or embedded threshold touch; None for a plain run.
fn feature_title(
    doc: &WorkoutDoc,
    style: TitleStyle,
    unit: DistanceUnit,
) -> Result<Option<String>, DecimalError> {
    for node in &doc.steps {
        let block = match node {
            StepNode::Repeat(b) => b,
            _ => continue,
        };
        // Only an INTERVAL work step names a feature title.
        let work = block
            .work()
            .filter(|w| w.intensity == StepIntensity::Interval);
        let kind = work.and_then(|w| {
            WORK_KINDS
                .iter()
                .find(|entry| w.has_label(entry.0))
                .map(|entry| entry.1)
        });
        if let (Some(w), Some(kind)) = (work, kind) {
            let reps = if block.reps == 1 {
                String::new()
            } else {
                format!("{} x ", block.reps)
            };
            return Ok(Some(format!(
                "{}{} @ {}",
                reps,
                rep_amount(w, style, unit)?,
                kind
            )));
        }
        let first = match block.steps.first() {
            Some(f) => f,
            None => continue,
        };
        let feature = if STRIDE_LABELS.iter().any(|l| first.has_label(l)) {
            Some("Strides")
        } else if HILL_SPRINT_LABELS.iter().any(|l| first.has_label(l)) {
            Some("Hill Sprints")
        } else {
            None
        };
        if let Some(feature) = feature {
            return Ok(Some(format!(
                "{} {} + {} {}",
                BASE_EASY,
                distance(easy_distance(doc, None), unit)?,
                block.reps,
                feature
            )));
        }
    }
    // A single threshold rep inside an easy run; threshold inside a repeat block is handled above.
    let top_leaves: Vec<&LeafStep> = doc
        .steps
        .iter()
        .filter_map(|n| match n {
            StepNode::Leaf(l) => Some(l),
            _ => None,
        })
        .collect();
    if let Some(idx) = top_leaves.iter().position(|l| l.has_label(step_labels::T)) {
        let touch = top_leaves[idx];
        return Ok(Some(format!(
            "{} {} + {} Threshold",
            BASE_EASY,
            distance(easy_distance(doc, Some(idx)), unit)?,
            step_duration_text(touch.duration_sec.unwrap_or(0))
        )));
    }
    Ok(None)
}

/// [metres] as a title states a run's distance in [unit]: `4.5 mi`, `7.2 km`, `16 km`.
fn distance(metres: f64, unit: DistanceUnit) -> Result<String, DecimalError> {
    Ok(format!(
        "{} {}",
        distance_figure(metres, unit)?,
        unit.label()
    ))
}

/// Metres of the top-level steps outside repeat blocks, minus the leaf at index [exclude]: the number before a
/// title's `+`. `exclude` is a position in the top-level leaf list, mirroring the Kotlin reference-identity
/// exclusion of the threshold touch step.
fn easy_distance(doc: &WorkoutDoc, exclude: Option<usize>) -> f64 {
    doc.steps
        .iter()
        .filter_map(|n| match n {
            StepNode::Leaf(l) => Some(l),
            _ => None,
        })
        .enumerate()
        .filter(|(i, _)| Some(*i) != exclude)
        .map(|(_, l)| l.distance_m.unwrap_or(0.0))
        .kotlin_sum()
}

/// One rep's work: its duration in a minutes-budget plan, else its distance: a round metric rep, or any rep of a
/// kilometre plan, as [metric_distance_text] shows it, others in [unit].
fn rep_amount(
    work: &LeafStep,
    style: TitleStyle,
    unit: DistanceUnit,
) -> Result<String, DecimalError> {
    let distance = work.distance_m;
    if style == TitleStyle::Minutes || distance.is_none() || distance == Some(0.0) {
        return Ok(step_duration_text(work.duration_sec.unwrap_or(0)));
    }
    let distance = distance.unwrap();
    let nearest = kotlin_round(distance / METRIC_REP_ROUNDING_M) * METRIC_REP_ROUNDING_M;
    let round = (distance - nearest).abs() < METRIC_REP_TOLERANCE_M;
    if round {
        metric_distance_text(nearest)
    } else if unit == DistanceUnit::KM {
        metric_distance_text(distance)
    } else {
        Ok(format!(
            "{} {}",
            format_decimal(distance / unit.metres())?,
            unit.label()
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::workout_model::{PaceBand, StepNode};

    fn pace() -> PaceBand {
        PaceBand::new(540.0, 570.0)
    }

    fn leaf(
        label: &str,
        duration_sec: Option<i32>,
        distance_m: Option<f64>,
        distance_unit: Option<DistanceUnit>,
        intensity: StepIntensity,
    ) -> LeafStep {
        LeafStep {
            label: Some(label.to_string()),
            duration_sec,
            distance_m,
            distance_unit,
            pace: Some(pace()),
            intensity,
            unread_pace_units: None,
            stated_pace: None,
        }
    }

    #[test]
    fn titles_retain_their_distance_unit() {
        let easy = leaf(
            step_labels::EASY,
            None,
            Some(2200.0),
            Some(DistanceUnit::KM),
            StepIntensity::Active,
        );
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy)],
        };
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::KM).unwrap(),
            "Easy 2.2 km"
        );
    }

    #[test]
    fn a_plain_mile_run_takes_its_distance_base() {
        let easy = leaf(
            step_labels::EASY,
            Some(1800),
            Some(4800.0),
            Some(DistanceUnit::MI),
            StepIntensity::Active,
        );
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy)],
        };
        // Miles state exactly one decimal: 4800 m = 2.98 mi -> "3.0 mi".
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "Easy 3.0 mi"
        );
    }

    #[test]
    fn a_repeat_interval_session_names_its_kind() {
        let work = leaf("T", Some(300), None, None, StepIntensity::Interval);
        let block = StepNode::Repeat(crate::workout_model::RepeatBlock {
            reps: 4,
            steps: vec![work],
        });
        let doc = WorkoutDoc { steps: vec![block] };
        // A rep with no distance shows its duration.
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "4 x 5 min @ Threshold"
        );
    }

    #[test]
    fn a_strides_block_reads_easy_plus_feature() {
        let stride = leaf(
            step_labels::STRIDES,
            Some(20),
            None,
            None,
            StepIntensity::Active,
        );
        let easy = leaf(
            step_labels::EASY,
            Some(1800),
            Some(4800.0),
            Some(DistanceUnit::MI),
            StepIntensity::Active,
        );
        let block = StepNode::Repeat(crate::workout_model::RepeatBlock {
            reps: 6,
            steps: vec![stride],
        });
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy), block],
        };
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "Easy 3.0 mi + 6 Strides"
        );
    }

    #[test]
    fn an_embedded_threshold_touch_is_subtracted_from_the_easy_volume() {
        let easy = leaf(
            step_labels::EASY,
            Some(1800),
            Some(4800.0),
            Some(DistanceUnit::MI),
            StepIntensity::Active,
        );
        let touch = leaf("T", Some(300), None, None, StepIntensity::Interval);
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy), StepNode::Leaf(touch)],
        };
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "Easy 3.0 mi + 5 min Threshold"
        );
    }

    #[test]
    fn a_race_labelled_session_is_titled_race() {
        let race = leaf(
            step_labels::RACE,
            Some(3600),
            Some(10000.0),
            Some(DistanceUnit::MI),
            StepIntensity::Active,
        );
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(race)],
        };
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "Race"
        );
    }

    #[test]
    fn a_current_name_keeps_its_base_but_loses_a_trailing_volume() {
        let easy = leaf(
            step_labels::EASY,
            Some(1800),
            Some(4800.0),
            Some(DistanceUnit::MI),
            StepIntensity::Active,
        );
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy)],
        };
        // "Long Run 5 mi" keeps its "Long Run" base (the trailing volume is stripped), then the derived volume follows.
        assert_eq!(
            derive(
                &doc,
                Some("Long Run 5 mi"),
                TitleStyle::Distance,
                DistanceUnit::MI
            )
            .unwrap(),
            "Long Run 3.0 mi"
        );
    }

    #[test]
    fn minutes_style_states_the_whole_minute_total() {
        let easy = leaf(
            step_labels::EASY,
            Some(1800),
            None,
            None,
            StepIntensity::Active,
        );
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(easy)],
        };
        assert_eq!(
            derive(&doc, None, TitleStyle::Minutes, DistanceUnit::MI).unwrap(),
            "Easy 30 min"
        );
    }

    #[test]
    fn a_round_metric_rep_is_shown_metric() {
        // 400 m rep in a mile plan: a round metric rep stays metric.
        let work = leaf(
            "I",
            Some(180),
            Some(400.0),
            Some(DistanceUnit::MI),
            StepIntensity::Interval,
        );
        let block = StepNode::Repeat(crate::workout_model::RepeatBlock {
            reps: 6,
            steps: vec![work],
        });
        let doc = WorkoutDoc { steps: vec![block] };
        assert_eq!(
            derive(&doc, None, TitleStyle::Distance, DistanceUnit::MI).unwrap(),
            "6 x 400 m @ Interval"
        );
    }
}
