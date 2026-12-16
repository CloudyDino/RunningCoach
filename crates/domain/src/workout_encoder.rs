//! Writes steps as intervals.icu workout text, ported from `WorkoutEncoder.kt`, honouring the silent-failure
//! traps in `R/AGENTS.md` §8: whole seconds instead of fractional minutes, a pace target on every step but a
//! timed stride or hill sprint, the label before the amount, and `km` for metric distances (`5000m` parses as
//! minutes, `5k` not at all). Paces are written per mile or per kilometre, in the plan's unit (QA-6).

use crate::constants::SECONDS_PER_MINUTE;
use crate::decimal_format::{format_decimal, DecimalError};
use crate::workout_model::{DistanceUnit, LeafStep, StepAmount, StepNode};

/// A step that cannot be written: no pace target on a step that needs one, or no amount at all. Mirrors the
/// `IllegalArgumentException` the Kotlin encoder throws.
#[derive(Debug, Clone, PartialEq)]
pub struct EncodeError(pub String);

impl std::fmt::Display for EncodeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.0)
    }
}
impl std::error::Error for EncodeError {}

// Below this a whole-minute step stays in seconds, so a short recovery reads `60s` rather than `1m`.
const MIN_MINUTES_AMOUNT_SEC: i32 = 120;

/// Top-level nodes separated by blank lines; a repeat block is its `<N>x` line followed by its step lines.
/// Paces are written per `pace_unit`.
pub fn encode(steps: &[StepNode], pace_unit: DistanceUnit) -> Result<String, EncodeError> {
    let mut parts: Vec<String> = Vec::new();
    for node in steps {
        match node {
            StepNode::Leaf(step) => parts.push(encode_leaf(step, pace_unit)?),
            StepNode::Repeat(block) => {
                let mut lines = vec![format!("{}x", block.reps)];
                for step in &block.steps {
                    lines.push(encode_leaf(step, pace_unit)?);
                }
                parts.push(lines.join("\n"));
            }
        }
    }
    Ok(parts.join("\n\n"))
}

/// `- [<label> ]<amount> <fast>/<unit>-<slow>/<unit> Pace intensity=<wire>`, the pace per km in `pace_unit` km;
/// errors for a step with no amount, or no pace unless it is a stride or hill sprint ([may_omit_pace]), which is
/// written without its target. The step's band and intensity are written as given.
pub fn encode_leaf(step: &LeafStep, pace_unit: DistanceUnit) -> Result<String, EncodeError> {
    encode_leaf_with_amount(step, &amount(step)?, pace_unit)
}

/// [encode_leaf] with the amount text supplied, so an edit can keep a step's original amount.
pub fn encode_leaf_with_amount(
    step: &LeafStep,
    amount: &str,
    pace_unit: DistanceUnit,
) -> Result<String, EncodeError> {
    let pace = step.pace.as_ref();
    if pace.is_none() && !crate::workout_encodability::may_omit_pace(step) {
        return Err(EncodeError(format!(
            "Step '{}' has no pace target",
            step.label.as_deref().unwrap_or("null")
        )));
    }
    let mut parts: Vec<String> = Vec::new();
    if let Some(label) = step.label.as_deref() {
        if !label.trim().is_empty() {
            parts.push(label.to_string());
        }
    }
    parts.push(amount.to_string());
    if let Some(p) = pace {
        parts.push(p.wire_text(pace_unit));
        parts.push("Pace".to_string());
    }
    parts.push(format!("intensity={}", step.intensity.wire()));
    Ok(format!("- {}", parts.join(" ")))
}

/// The step's distance in its unit when it has one, else its duration as whole minutes (from 2 min) or whole
/// seconds.
pub fn amount(step: &LeafStep) -> Result<String, EncodeError> {
    match step.stated_amount() {
        Some(StepAmount::Distance { meters, unit }) if unit.is_some() => {
            let u = unit.unwrap();
            let figure = format_decimal(meters / u.metres()).map_err(decimal_to_encode)?;
            Ok(format!("{figure}{}", u.label()))
        }
        Some(StepAmount::Time { seconds }) => Ok(time_amount(seconds)),
        _ => Err(EncodeError(format!(
            "Step '{}' has no duration or distance",
            step.label.as_deref().unwrap_or("null")
        ))),
    }
}

/// [amount] as a suggestion's panes show it, alike in both: a distance with at least one decimal (`4.0mi`,
/// `3.6mi`, `2.33mi`) as titles state it. Display only; text is written with [amount].
pub fn shown_amount(step: &LeafStep) -> Result<String, EncodeError> {
    let written = amount(step)?;
    let is_distance = matches!(step.stated_amount(), Some(StepAmount::Distance { .. }));
    if !is_distance || written.contains('.') {
        return Ok(written);
    }
    let tail: String = written
        .chars()
        .rev()
        .take_while(|c| c.is_alphabetic())
        .collect();
    let unit: String = tail.chars().rev().collect();
    let base = written.strip_suffix(&unit).unwrap_or(written.as_str());
    Ok(format!("{base}.0{unit}"))
}

fn time_amount(seconds: i32) -> String {
    if seconds >= MIN_MINUTES_AMOUNT_SEC && seconds % SECONDS_PER_MINUTE == 0 {
        format!("{}m", seconds / SECONDS_PER_MINUTE)
    } else {
        format!("{seconds}s")
    }
}

fn decimal_to_encode(err: DecimalError) -> EncodeError {
    EncodeError(err.0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::METERS_PER_MILE;
    use crate::workout_model::{PaceBand, StepIntensity, StepNode, WorkoutDoc, step_labels};

    fn pace() -> PaceBand {
        PaceBand::new(540.0, 570.0)
    }

    fn long() -> LeafStep {
        LeafStep {
            label: Some(step_labels::LONG.to_string()),
            duration_sec: Some(5550),
            distance_m: Some(10.0 * METERS_PER_MILE),
            distance_unit: None,
            pace: Some(pace()),
            intensity: StepIntensity::Active,
            unread_pace_units: None,
            stated_pace: None,
        }
    }

    #[test]
    fn encodes_amounts_and_rejects_an_unpaced_workout() {
        let mut distance = long();
        distance.duration_sec = None;
        distance.distance_m = Some(1609.344 * 2.25);
        distance.distance_unit = Some(DistanceUnit::MI);
        assert_eq!(
            encode_leaf(&distance, DistanceUnit::MI).unwrap(),
            "- long 2.25mi 9:00/mi-9:30/mi Pace intensity=active"
        );
        let mut no_pace = distance.clone();
        no_pace.pace = None;
        assert!(encode_leaf(&no_pace, DistanceUnit::MI).is_err());
    }

    #[test]
    fn encodes_a_repeat_block_with_a_blank_line_before_it() {
        let work = LeafStep {
            label: Some("T".to_string()),
            duration_sec: Some(300),
            distance_m: None,
            distance_unit: None,
            pace: Some(PaceBand::new(560.0, 580.0)),
            intensity: StepIntensity::Interval,
            unread_pace_units: None,
            stated_pace: None,
        };
        // A timed stride needs no pace target, so it encodes without one.
        let stride = LeafStep {
            label: Some("stride".to_string()),
            duration_sec: Some(20),
            distance_m: None,
            distance_unit: None,
            pace: None,
            intensity: StepIntensity::Active,
            unread_pace_units: None,
            stated_pace: None,
        };
        let block = StepNode::Repeat(crate::workout_model::RepeatBlock {
            reps: 4,
            steps: vec![work, stride],
        });
        let text = encode(&[block], DistanceUnit::MI).unwrap();
        assert_eq!(
            text,
            "4x\n- T 5m 9:20/mi-9:40/mi Pace intensity=interval\n- stride 20s intensity=active"
        );
    }

    #[test]
    fn shown_amount_gives_a_whole_mi_distance_a_decimal() {
        let mut step = long();
        step.duration_sec = None;
        step.distance_m = Some(10.0 * METERS_PER_MILE);
        step.distance_unit = Some(DistanceUnit::MI);
        assert_eq!(shown_amount(&step).unwrap(), "10.0mi");
        assert_eq!(amount(&step).unwrap(), "10mi");
    }
}