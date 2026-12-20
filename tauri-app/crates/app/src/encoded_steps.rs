//! The app's read of the text [`WorkoutEncoder`] writes, as intervals.icu parses it into a
//! `workout_doc` and [`dto_mapping`] maps that: each line's label, its amount, its `/mi` or `/km`
//! pace target and its intensity, a paced step with its other amount at its band's middle pace, as
//! intervals.icu reports both for a paced step. Used to prove that a workout of steps alone comes
//! back exactly from its encoded text before an Accept writes over it.
//!
//! Mirrors Kotlin's `EncodedSteps.kt` (`object EncodedSteps`); its `private` helpers stay private
//! here. The JVM `EncodedStepsTest`'s parameterized `every workout of a generated plan...` case is
//! deferred to tier 2 (it needs `PlanFixtures`, `IcuText.readBack` and `AcceptService.restorable`);
//! the other five JVM cases and both commonTest cases are mirrored below. See DECISIONS batch 39.

use std::sync::LazyLock;

use regex::Regex;
use runningcoach_data::dtos::{PaceTargetDto, StepDto, WorkoutDocDto};
use runningcoach_domain::constants::SECONDS_PER_MINUTE;
use runningcoach_domain::workout_model::{DistanceUnit, LeafStep, StepNode, WorkoutDoc};

use crate::dto_mapping;

static AMOUNT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+(?:\.\d+)?)(mi|km|m|s)$").expect("a valid pattern"));
static PACE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$").expect("a valid pattern")
});
static REPEAT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+)x$").expect("a valid pattern"));
static WHITESPACE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("a valid pattern"));

const PACE_WORD: &str = "Pace";
const INTENSITY: &str = "intensity=";

/// Floating-point noise between two derivations of one amount, far below any amount the text can
/// state.
const EPSILON: f64 = 1e-6;

/// Whether `text` reads back as `doc`: the same nodes, repeats and steps, each with the same
/// label, intensity, unit, time, distance and pace band, nothing rounded away.
pub fn reproduces(doc: &WorkoutDoc, text: &str) -> bool {
    let Some(dto) = parse(text) else {
        return false;
    };
    let Some(back) = dto_mapping::doc(Some(&dto), false) else {
        return false;
    };
    same_steps(&doc.steps, &back.steps)
}

/// `text`'s steps as intervals.icu's `workout_doc` holds them; None when a line is not as
/// [`WorkoutEncoder`] writes one.
pub fn parse(text: &str) -> Option<WorkoutDocDto> {
    let mut top: Vec<StepDto> = Vec::new();
    let mut block: Option<(i32, Vec<StepDto>)> = None;

    for line in text.lines() {
        if line.is_empty() {
            close_block(&mut block, &mut top);
        } else if let Some(captures) = REPEAT.captures(line) {
            let reps: i32 = captures.get(1)?.as_str().parse().ok()?;
            close_block(&mut block, &mut top);
            block = Some((reps, Vec::new()));
        } else {
            let rest = line.strip_prefix("- ")?;
            let step = leaf(rest)?;
            match block.as_mut() {
                Some((_, steps)) => steps.push(step),
                None => top.push(step),
            }
        }
    }
    close_block(&mut block, &mut top);
    Some(WorkoutDocDto {
        distance: None,
        duration: None,
        steps: top,
    })
}

/// The Kotlin `close()`: an open repeat block joins the top level, if any. Named `close_block`
/// because Rust, unlike the Kotlin, cannot overload it with the float-comparing [`close`].
fn close_block(block: &mut Option<(i32, Vec<StepDto>)>, top: &mut Vec<StepDto>) {
    if let Some((reps, steps)) = block.take() {
        top.push(StepDto {
            text: None,
            distance: None,
            duration: None,
            reps: Some(reps),
            steps: Some(steps),
            intensity: None,
            pace: None,
        });
    }
}

/// `[<label> ]<amount>[ <pace> Pace] intensity=<wire>`, as [`WorkoutEncoder`] writes it, else None.
fn leaf(text: &str) -> Option<StepDto> {
    let tokens: Vec<&str> = WHITESPACE.split(text.trim()).collect();
    let at = tokens.iter().position(|token| AMOUNT.is_match(token))?;
    let rest = &tokens[at + 1..];
    let pace = if rest.len() == 3 && rest[1] == PACE_WORD {
        PACE.captures(rest[0])
    } else {
        None
    };
    let intensity = rest
        .last()
        .filter(|last| last.starts_with(INTENSITY) && (rest.len() == 1 || pace.is_some()))
        .map(|last| {
            last.strip_prefix(INTENSITY)
                .expect("starts_with checked")
                .to_string()
        })?;
    let amount = AMOUNT.captures(tokens[at])?;
    let number = amount.get(1)?.as_str();
    let unit = amount.get(2)?.as_str();
    let value: f64 = number.parse().ok()?;
    let mut distance = [DistanceUnit::MI, DistanceUnit::KM]
        .iter()
        .find(|candidate| candidate.label() == unit)
        .map(|candidate| value * candidate.metres());
    let mut duration = match unit {
        "m" => Some(value * f64::from(SECONDS_PER_MINUTE)),
        "s" => Some(value),
        _ => None,
    };
    // Seconds per metre at the band's middle, from which the amount the text does not state is
    // derived. A pace whose two units differ is not a step this reader accepts, so the whole line
    // reads as None, as the Kotlin's non-local `return null` does.
    let target = if let Some(pace_caps) = &pace {
        let fu = pace_caps
            .get(3)
            .expect("the pattern has six groups")
            .as_str();
        let su = pace_caps
            .get(6)
            .expect("the pattern has six groups")
            .as_str();
        if fu != su {
            return None;
        }
        let fm: f64 = pace_caps
            .get(1)
            .expect("the pattern has six groups")
            .as_str()
            .parse()
            .ok()?;
        let fs: f64 = pace_caps
            .get(2)
            .expect("the pattern has six groups")
            .as_str()
            .parse()
            .ok()?;
        let sm: f64 = pace_caps
            .get(4)
            .expect("the pattern has six groups")
            .as_str()
            .parse()
            .ok()?;
        let ss: f64 = pace_caps
            .get(5)
            .expect("the pattern has six groups")
            .as_str()
            .parse()
            .ok()?;
        let fast = fm * f64::from(SECONDS_PER_MINUTE) + fs;
        let slow = sm * f64::from(SECONDS_PER_MINUTE) + ss;
        let middle = (fast + slow) / 2.0 / metres(fu);
        duration = duration.or(distance.map(|distance| distance * middle));
        distance = distance.or(duration.map(|duration| duration / middle));
        Some(PaceTargetDto {
            start: Some(fast),
            end: Some(slow),
            units: Some(format!("secs/{fu}")),
            value: None,
        })
    } else {
        None
    };
    let label = tokens[..at].join(" ");
    let label = if label.is_empty() { None } else { Some(label) };
    Some(StepDto {
        text: label,
        distance,
        duration,
        reps: None,
        steps: None,
        intensity: Some(intensity),
        pace: target,
    })
}

/// The metres in one unit, as the Kotlin `metres(label)` reads it; the pace pattern only ever
/// matches `mi` or `km`.
fn metres(label: &str) -> f64 {
    [DistanceUnit::MI, DistanceUnit::KM]
        .iter()
        .find(|unit| unit.label() == label)
        .map(|unit| unit.metres())
        .expect("a pace unit is mi or km")
}

/// The Kotlin `same(a, b)` over two node lists.
fn same_steps(a: &[StepNode], b: &[StepNode]) -> bool {
    a.len() == b.len()
        && a.iter().zip(b).all(|(x, y)| match (x, y) {
            (StepNode::Leaf(x), StepNode::Leaf(y)) => same_leaf(x, y),
            (StepNode::Repeat(x), StepNode::Repeat(y)) => {
                x.reps == y.reps && same_leaves(&x.steps, &y.steps)
            }
            _ => false,
        })
}

/// The Kotlin recursion `same(x.steps, y.steps)` over two repeat blocks' steps: a `List<LeafStep>`
/// widens to the `List<StepNode>` the list overload takes, and every element is a leaf, so this
/// compares them pairwise as leaves, size included.
fn same_leaves(a: &[LeafStep], b: &[LeafStep]) -> bool {
    a.len() == b.len() && a.iter().zip(b).all(|(x, y)| same_leaf(x, y))
}

/// The Kotlin `same(x, y)` over two leaf steps; `stated_pace` is not compared, as in the Kotlin.
fn same_leaf(x: &LeafStep, y: &LeafStep) -> bool {
    x.label == y.label
        && x.intensity == y.intensity
        && x.unread_pace_units == y.unread_pace_units
        && x.distance_unit == y.distance_unit
        && x.duration_sec == y.duration_sec
        && close(x.distance_m, y.distance_m)
        && close(
            x.pace.as_ref().map(|pace| pace.fast_sec_per_mi),
            y.pace.as_ref().map(|pace| pace.fast_sec_per_mi),
        )
        && close(
            x.pace.as_ref().map(|pace| pace.slow_sec_per_mi),
            y.pace.as_ref().map(|pace| pace.slow_sec_per_mi),
        )
}

/// The Kotlin `close(a, b)`: two Nones are equal, a None and a Some are not, two Some's are within
/// [`EPSILON`].
fn close(a: Option<f64>, b: Option<f64>) -> bool {
    match (a, b) {
        (None, None) => true,
        (Some(a), Some(b)) => (a - b).abs() <= EPSILON,
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use runningcoach_domain::workout_encoder;
    use runningcoach_domain::workout_model::{
        DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, WorkoutDoc,
    };

    use super::{parse, reproduces};
    use crate::dto_mapping;
    use crate::testing;

    // Mirrors EncodedStepsCommonTest.`repeatedStepsMustReadBackExactly`.
    #[test]
    fn repeated_steps_must_read_back_exactly() {
        let text = "4x\n- I 3m 6:30/mi-6:45/mi Pace intensity=interval\n- walk 90s 18:00/mi-24:00/mi Pace intensity=rest";
        let doc = dto_mapping::doc(parse(text).as_ref(), false).expect("the dto maps");
        let encoded =
            workout_encoder::encode(&doc.steps, DistanceUnit::MI).expect("the steps encode");
        assert!(reproduces(&doc, &encoded));
        assert!(!reproduces(&doc, &text.replace("4x", "5x")));
        assert!(!reproduces(&doc, &text.replace("walk", "jog")));
    }

    // Mirrors EncodedStepsCommonTest.`roundedDistanceMustNotBeAcceptedAsExact`.
    #[test]
    fn rounded_distance_must_not_be_accepted_as_exact() {
        let doc = WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some("easy"),
                None,
                Some(5005.0),
                Some(DistanceUnit::KM),
                Some(PaceBand::new(540.0, 600.0)),
                StepIntensity::Active,
            ))],
        };
        let encoded =
            workout_encoder::encode(&doc.steps, DistanceUnit::MI).expect("the steps encode");
        assert!(!reproduces(&doc, &encoded));
    }

    // Mirrors EncodedStepsTest's `read(text)`: `[text]'s steps as intervals.icu reports them, a
    // paced step with both its amounts, as the app maps them.
    fn read(text: &str) -> WorkoutDoc {
        dto_mapping::doc(Some(&testing::doc_dto(text, None, true)), false)
            .expect("the text reads back")
    }

    // Mirrors EncodedStepsTest's `reproduced(doc)`.
    fn reproduced(doc: &WorkoutDoc) -> bool {
        reproduces(
            doc,
            &workout_encoder::encode(&doc.steps, DistanceUnit::MI).expect("the steps encode"),
        )
    }

    // Mirrors EncodedStepsTest's companion `SESSION`: a session of steps alone as the app writes
    // one: a paced warm-up, repeats with walks, strides with walk backs.
    const SESSION: &str = "- warm up 10m 9:00/mi-10:00/mi Pace intensity=warmup\n\n4x\n- I 3m 6:30/mi-6:45/mi Pace intensity=interval\n- walk 90s 18:00/mi-24:00/mi Pace intensity=rest\n\n6x\n- strides 20s intensity=active\n- walk back 60s 18:00/mi-24:00/mi Pace intensity=rest\n\n- cool down 10m 9:00/mi-10:00/mi Pace intensity=cooldown";

    // Mirrors EncodedStepsTest.`a session of steps alone with repeats, strides and walks reads back
    // from its encoded text step for step`.
    #[test]
    fn a_session_of_steps_alone_with_repeats_strides_and_walks_reads_back_from_its_encoded_text_step_for_step(
    ) {
        let doc = read(SESSION);
        let encoded =
            workout_encoder::encode(&doc.steps, DistanceUnit::MI).expect("the steps encode");
        assert!(reproduces(&doc, &encoded), "{encoded}");
        // Every paced step carries the distance intervals.icu derives for it, which the read
        // reproduces too.
        assert!(
            doc.leaves()
                .iter()
                .filter(|leaf| leaf.pace.is_some())
                .all(|leaf| leaf.distance_m.is_some() && leaf.duration_sec.is_some()),
            "{:?}",
            doc.leaves()
        );
        assert_eq!(
            doc,
            dto_mapping::doc(parse(&encoded).as_ref(), false).expect("the text reads back")
        );
    }

    // Mirrors EncodedStepsTest.`a km distance to three decimals does not read back exactly, stated
    // alone or with its derived time`.
    #[test]
    fn a_km_distance_to_three_decimals_does_not_read_back_exactly_stated_alone_or_with_its_derived_time(
    ) {
        // Stated in km, it is written to two decimals (5.01km); read back with its time, it is
        // written as a rounded time.
        let easy = PaceBand::new(540.0, 600.0);
        let stated = WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some("easy"),
                None,
                Some(5005.0),
                Some(DistanceUnit::KM),
                Some(easy),
                StepIntensity::Active,
            ))],
        };
        assert_eq!(
            "- easy 5.01km 9:00/mi-10:00/mi Pace intensity=active",
            workout_encoder::encode(&stated.steps, DistanceUnit::MI).expect("the step encodes")
        );
        assert!(!reproduced(&stated));
        assert!(!reproduced(&read(
            "- easy 5.005km 9:00/mi-10:00/mi Pace intensity=active"
        )));
    }

    // Mirrors EncodedStepsTest.`a pace with a fraction of a second does not read back exactly,
    // alone or in a repeat`. Kotlin's `timed.copy(pace = ...)` becomes a clone with the field set.
    #[test]
    fn a_pace_with_a_fraction_of_a_second_does_not_read_back_exactly_alone_or_in_a_repeat() {
        let timed = read("- easy 30m 9:00/mi-10:00/mi Pace intensity=active")
            .leaves()
            .into_iter()
            .next()
            .expect("the text has a single leaf");
        let mut fractional = timed.clone();
        fractional.pace = Some(PaceBand::new(540.4, 600.0));
        assert!(!reproduced(&WorkoutDoc {
            steps: vec![StepNode::Leaf(fractional)]
        }));
        let walk = read("- walk 90s 18:00/mi-24:00/mi Pace intensity=rest")
            .leaves()
            .into_iter()
            .next()
            .expect("the text has a single leaf");
        let mut walk_paced = walk.clone();
        walk_paced.pace = Some(PaceBand::new(1080.0, 1440.6));
        assert!(!reproduced(&WorkoutDoc {
            steps: vec![StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: vec![timed, walk_paced],
            })]
        }));
    }

    // Mirrors EncodedStepsTest.`a per-km pace, written back per mile, does not read back exactly`.
    #[test]
    fn a_per_km_pace_written_back_per_mile_does_not_read_back_exactly() {
        assert!(!reproduced(&read(
            "- easy 30m 5:35/km-6:13/km Pace intensity=active"
        )));
    }

    // Mirrors EncodedStepsTest.`a stride's time, a walk's label or a repeat count changed on the
    // way back is not the same session`.
    #[test]
    fn a_strides_time_a_walks_label_or_a_repeat_count_changed_on_the_way_back_is_not_the_same_session(
    ) {
        let doc = read(SESSION);
        let text = workout_encoder::encode(&doc.steps, DistanceUnit::MI).expect("the steps encode");
        assert!(!reproduces(
            &doc,
            &text.replace("- strides 20s", "- strides 21s")
        ));
        assert!(!reproduces(
            &doc,
            &text.replace("- walk back 60s", "- walk-back 60s")
        ));
        assert!(!reproduces(&doc, &text.replace("6x", "5x")));
        assert!(!reproduces(
            &doc,
            &text.replace("intensity=rest", "intensity=active")
        ));
    }
}
