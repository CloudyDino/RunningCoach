//! A synthetic stand-in for intervals.icu reading workout text back (QA-6), and the two
//! `WorkoutTextEditorTest` cases whose final read-back needs it — IcuText.kt.
//!
//! Test-only, as in the Kotlin (the `IcuText` object lives in the test source set). Each step is
//! the amount it was written with (a `mi` or `km` distance in metres, an `m` or `s` time in
//! seconds), its label and intensity, and a `/mi` or `/km` pace target in whole seconds of that
//! unit, as `secs/mi` or `secs/km`, or, given `pace_units`, converted to those units. Lines that are
//! no step, such as a note, are skipped. With `both_amounts`, a paced step also carries the amount
//! it was not written with, at its band's middle pace.
//!
//! `readBack` (a plan's workouts as intervals.icu lists them once written) is used only by tier-2
//! service tests and moves with them; [`doc`] and [`doc_dto`] are the parts the deferred
//! `WorkoutTextEditorTest` read-back cases need.

use std::sync::LazyLock;

use regex::Regex;
use runningcoach_data::dtos::{PaceTargetDto, StepDto, WorkoutDocDto};
use runningcoach_domain::constants::SECONDS_PER_MINUTE;
use runningcoach_domain::workout_model::{DistanceUnit, WorkoutDoc};

use crate::dto_mapping;

static AMOUNT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+(?:\.\d+)?)(mi|km|m|s)$").expect("a valid pattern"));
static PACE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^(\d+):(\d{2})/(mi|km)-(\d+):(\d{2})/(mi|km)$").expect("a valid pattern")
});
static SINGLE_PACE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+):(\d{2})/(mi|km)$").expect("a valid pattern"));
static REPEAT: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"^(\d+)x$").expect("a valid pattern"));
static WHITESPACE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\s+").expect("a valid pattern"));

/// [description]'s steps as intervals.icu's `workout_doc` holds them.
pub(crate) fn doc_dto(
    description: &str,
    pace_units: Option<&str>,
    both_amounts: bool,
) -> WorkoutDocDto {
    let mut top: Vec<StepDto> = Vec::new();
    let mut block: Option<(i32, Vec<StepDto>)> = None;

    for line in description.lines().map(str::trim) {
        if let Some(reps) = REPEAT.captures(line) {
            close(&mut block, &mut top);
            block = Some((
                reps.get(1)
                    .expect("a repeat count")
                    .as_str()
                    .parse()
                    .expect("a repeat count"),
                Vec::new(),
            ));
        } else if line.is_empty() {
            close(&mut block, &mut top);
        } else if let Some(rest) = line.strip_prefix("- ") {
            if let Some(step) = leaf(rest, pace_units, both_amounts) {
                match &mut block {
                    Some((_, steps)) => steps.push(step),
                    None => top.push(step),
                }
            }
        }
    }
    close(&mut block, &mut top);
    WorkoutDocDto {
        distance: None,
        duration: None,
        steps: top,
    }
}

/// [description] read back into the domain's steps, as the app maps intervals.icu's `workout_doc`.
pub(crate) fn doc(description: &str, pace_units: Option<&str>) -> WorkoutDoc {
    dto_mapping::doc(Some(&doc_dto(description, pace_units, false)), false).expect("the doc maps")
}

/// The open repeat block as a top-level step, or nothing; the block is then closed.
fn close(block: &mut Option<(i32, Vec<StepDto>)>, top: &mut Vec<StepDto>) {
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

/// One `- ` line as a step; null when the line names no amount.
fn leaf(text: &str, pace_units: Option<&str>, both_amounts: bool) -> Option<StepDto> {
    let tokens: Vec<&str> = WHITESPACE.split(text).collect();
    let at = tokens.iter().position(|token| AMOUNT.is_match(token))?;
    let amount = AMOUNT.captures(tokens[at]).expect("an amount");
    let number: f64 = amount
        .get(1)
        .expect("a number")
        .as_str()
        .parse()
        .expect("a number");
    let unit = amount.get(2).expect("a unit").as_str();
    let distance = [DistanceUnit::MI, DistanceUnit::KM]
        .into_iter()
        .find(|it| it.label() == unit)
        .map(|it| number * it.metres());
    let duration = match unit {
        "m" => Some(number * SECONDS_PER_MINUTE as f64),
        "s" => Some(number),
        _ => None,
    };
    let band = tokens.iter().find_map(|token| PACE.captures(token));
    let pace = band.as_ref().map(|band| {
        let written = format!("secs/{}", band.get(3).expect("a unit").as_str());
        // Seconds per written unit to seconds per [pace_units]' unit, through seconds per mile.
        let factor = pace_units
            .map(|units| {
                dto_mapping::seconds_per_mile_factor(&written).expect("a factor")
                    / dto_mapping::seconds_per_mile_factor(units).expect("a factor")
            })
            .unwrap_or(1.0);
        let minutes = |group: usize| {
            band.get(group)
                .expect("minutes")
                .as_str()
                .parse::<f64>()
                .expect("minutes")
        };
        let seconds = |group: usize| {
            band.get(group)
                .expect("seconds")
                .as_str()
                .parse::<f64>()
                .expect("seconds")
        };
        PaceTargetDto {
            start: Some((minutes(1) * SECONDS_PER_MINUTE as f64 + seconds(2)) * factor),
            end: Some((minutes(4) * SECONDS_PER_MINUTE as f64 + seconds(5)) * factor),
            units: Some(pace_units.unwrap_or(&written).to_string()),
            value: None,
        }
    });
    // A single pace (5:00/km) reads back as one value, which the app widens into a band.
    let single = if band.is_none() {
        tokens.iter().find_map(|token| SINGLE_PACE.captures(token))
    } else {
        None
    };
    if let Some(single) = single {
        let minutes: f64 = single
            .get(1)
            .expect("minutes")
            .as_str()
            .parse()
            .expect("minutes");
        let seconds: f64 = single
            .get(2)
            .expect("seconds")
            .as_str()
            .parse()
            .expect("seconds");
        let unit = single.get(3).expect("a unit").as_str();
        let secs = minutes * SECONDS_PER_MINUTE as f64 + seconds;
        let metres = [DistanceUnit::MI, DistanceUnit::KM]
            .into_iter()
            .find(|it| it.label() == unit)
            .expect("a known unit")
            .metres();
        return Some(StepDto {
            text: prefix_text(&tokens, at),
            distance: distance
                .or_else(|| both_amounts.then(|| duration.expect("a duration") / (secs / metres))),
            duration: duration
                .or_else(|| both_amounts.then(|| distance.expect("a distance") * (secs / metres))),
            intensity: intensity_of(&tokens),
            pace: Some(PaceTargetDto {
                start: None,
                end: None,
                units: Some(format!("secs/{unit}")),
                value: Some(secs),
            }),
            reps: None,
            steps: None,
        });
    }
    // The other amount at the band's middle, in seconds per metre of the unit the pace was written in.
    let middle = band.as_ref().filter(|_| both_amounts).map(|band| {
        let unit = band.get(3).expect("a unit").as_str();
        let metres = [DistanceUnit::MI, DistanceUnit::KM]
            .into_iter()
            .find(|it| it.label() == unit)
            .expect("a known unit")
            .metres();
        let minutes = |group: usize| {
            band.get(group)
                .expect("minutes")
                .as_str()
                .parse::<f64>()
                .expect("minutes")
        };
        let seconds = |group: usize| {
            band.get(group)
                .expect("seconds")
                .as_str()
                .parse::<f64>()
                .expect("seconds")
        };
        (minutes(1) * SECONDS_PER_MINUTE as f64
            + seconds(2)
            + (minutes(4) * SECONDS_PER_MINUTE as f64 + seconds(5)))
            / 2.0
            / metres
    });
    Some(StepDto {
        text: prefix_text(&tokens, at),
        distance: distance.or_else(|| middle.map(|middle| duration.expect("a duration") / middle)),
        duration: duration.or_else(|| middle.map(|middle| distance.expect("a distance") * middle)),
        intensity: intensity_of(&tokens),
        pace,
        reps: None,
        steps: None,
    })
}

/// The tokens before the amount, joined; null when they are blank (a line that is only an amount).
fn prefix_text(tokens: &[&str], at: usize) -> Option<String> {
    let joined = tokens[..at].join(" ");
    if joined.trim().is_empty() {
        None
    } else {
        Some(joined)
    }
}

/// The first `intensity=` token's value, or null.
fn intensity_of(tokens: &[&str]) -> Option<String> {
    tokens
        .iter()
        .find_map(|token| token.strip_prefix("intensity="))
        .map(str::to_string)
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_domain::constants::METERS_PER_MILE as MPM;
    use runningcoach_domain::workout_encoder as encoder;
    use runningcoach_domain::workout_model::{
        step_labels, DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
        WorkoutDoc,
    };
    use runningcoach_domain::workout_text_editor;

    fn easy() -> PaceBand {
        PaceBand::new(560.0, 580.0)
    }
    fn sprint() -> PaceBand {
        PaceBand::new(360.0, 390.0)
    }
    fn walk() -> PaceBand {
        PaceBand::new(720.0, 840.0)
    }

    // Read back as intervals.icu returns it: every paced step has a distance AND a duration, and no
    // unit.
    fn read_back(
        label: Option<&str>,
        seconds: i32,
        pace: PaceBand,
        intensity: StepIntensity,
    ) -> LeafStep {
        LeafStep::new(
            label,
            Some(seconds),
            Some(seconds as f64 / pace.mid_sec_per_mi() * MPM),
            None,
            Some(pace),
            intensity,
        )
    }

    /// Easy running with strides and a walk in `unit`: the walk back and the walk are written as
    /// distances, which no running distance counts (QA-24), with paces per `unit`. Mirrors
    /// `WorkoutTextEditorTest.kt`'s `walksIn` helper.
    fn walks_in(unit: DistanceUnit) -> (String, Vec<StepNode>) {
        let in_unit =
            |label: Option<&str>, amount: f64, pace: PaceBand, intensity: StepIntensity| {
                let metres = amount * unit.metres();
                LeafStep::new(
                    label,
                    Some((metres / MPM * pace.mid_sec_per_mi()) as i32),
                    Some(metres),
                    None,
                    Some(pace),
                    intensity,
                )
            };
        let (easy_amount, walk_back, walk_amount) = if unit == DistanceUnit::MI {
            (3.0, 0.1, 0.25)
        } else {
            (5.0, 0.2, 0.4)
        };
        let written = vec![
            StepNode::Leaf(LeafStep {
                duration_sec: None,
                distance_unit: Some(unit),
                ..in_unit(None, easy_amount, easy(), StepIntensity::Active)
            }),
            StepNode::Repeat(RepeatBlock {
                reps: 6,
                steps: vec![
                    LeafStep {
                        distance_m: None,
                        ..read_back(
                            Some(step_labels::STRIDES),
                            20,
                            sprint(),
                            StepIntensity::Interval,
                        )
                    },
                    LeafStep {
                        duration_sec: None,
                        distance_unit: Some(unit),
                        ..in_unit(
                            Some(step_labels::WALK_BACK),
                            walk_back,
                            walk(),
                            StepIntensity::Rest,
                        )
                    },
                ],
            }),
            StepNode::Leaf(LeafStep {
                duration_sec: None,
                distance_unit: Some(unit),
                ..in_unit(
                    Some(step_labels::WALK),
                    walk_amount,
                    walk(),
                    StepIntensity::Rest,
                )
            }),
        ];
        let doc = vec![
            StepNode::Leaf(in_unit(None, easy_amount, easy(), StepIntensity::Active)),
            StepNode::Repeat(RepeatBlock {
                reps: 6,
                steps: vec![
                    read_back(
                        Some(step_labels::STRIDES),
                        20,
                        sprint(),
                        StepIntensity::Interval,
                    ),
                    in_unit(
                        Some(step_labels::WALK_BACK),
                        walk_back,
                        walk(),
                        StepIntensity::Rest,
                    ),
                ],
            }),
            StepNode::Leaf(in_unit(
                Some(step_labels::WALK),
                walk_amount,
                walk(),
                StepIntensity::Rest,
            )),
        ];
        (
            encoder::encode(&written, unit).expect("the written form encodes"),
            doc,
        )
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a single pace written alone keeps its text when only the
    /// amount changes, and becomes a band when re-paced`.
    #[test]
    fn a_single_pace_written_alone_keeps_its_text_when_only_the_amount_changes_and_becomes_a_band_when_re_paced(
    ) {
        let description = "- Easy 10km 6:00/km Pace";
        let doc = dto_mapping::doc(Some(&doc_dto(description, None, false)), true).expect("a doc");
        let read = match doc.steps.as_slice() {
            [StepNode::Leaf(read)] => read.clone(),
            _ => panic!("a single leaf step"),
        };
        let shorter = LeafStep {
            distance_m: Some(8000.0),
            ..read.clone()
        };

        assert_eq!(
            "- Easy 8km 6:00/km Pace intensity=active",
            workout_text_editor::edit(
                description,
                &[StepNode::Leaf(read.clone())],
                &[StepNode::Leaf(shorter)]
            )
            .expect("the edit applies")
        );

        let easy = easy();
        let repaced = LeafStep {
            pace: Some(easy),
            ..read.clone()
        };
        assert_eq!(
            format!(
                "- Easy 10km {} Pace intensity=active",
                easy.wire_text(DistanceUnit::KM)
            ),
            workout_text_editor::edit(
                description,
                &[StepNode::Leaf(read.clone())],
                &[StepNode::Leaf(repaced)]
            )
            .expect("the edit applies")
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a walk written as a distance is rewritten as that
    /// distance and its new target, the other lines untouched`. The edit assertions are already
    /// mirrored in `workout_text_editor.rs`; this is the full test, with the final read-back.
    #[test]
    fn a_walk_written_as_a_distance_is_rewritten_as_that_distance_and_its_new_target_the_other_lines_untouched(
    ) {
        for unit in [DistanceUnit::MI, DistanceUnit::KM] {
            let (description, doc) = walks_in(unit);
            let slower = PaceBand::new(780.0, 900.0);
            let repaced = |leaf: &StepNode| match leaf {
                StepNode::Leaf(leaf) if leaf.is_walk() => StepNode::Leaf(LeafStep {
                    pace: Some(slower),
                    ..leaf.clone()
                }),
                other => other.clone(),
            };
            let after: Vec<StepNode> = doc
                .iter()
                .map(|node| match node {
                    StepNode::Repeat(block) => StepNode::Repeat(RepeatBlock {
                        reps: block.reps,
                        steps: block
                            .steps
                            .iter()
                            .map(|it| match repaced(&StepNode::Leaf(it.clone())) {
                                StepNode::Leaf(leaf) => leaf,
                                _ => unreachable!(),
                            })
                            .collect(),
                    }),
                    other => repaced(other),
                })
                .collect();

            let edited = workout_text_editor::edit_in_unit(&description, &doc, &after, unit)
                .expect("the edit applies");

            let lines: Vec<&str> = description.split('\n').collect();
            let walk_lines: Vec<usize> = lines
                .iter()
                .enumerate()
                .filter(|(_, line)| line.contains("walk"))
                .map(|(i, _)| i)
                .collect();
            assert_eq!(2, walk_lines.len());
            let edited_lines: Vec<&str> = edited.split('\n').collect();
            assert_eq!(lines.len(), edited_lines.len());
            lines.iter().enumerate().for_each(|(i, line)| {
                if !walk_lines.contains(&i) {
                    assert_eq!(*line, edited_lines[i]);
                }
            });
            // Each walk keeps the amount its line wrote, in its unit, at the new target per that unit.
            for i in walk_lines {
                let amount = lines[i]
                    .split(' ')
                    .find(|it| {
                        it.ends_with(unit.label()) && it.starts_with(|c: char| c.is_ascii_digit())
                    })
                    .expect("the walk line writes an amount");
                let target = slower.wire_text(unit);
                assert_eq!(
                    lines[i].replace(&walk().wire_text(unit), &target),
                    edited_lines[i]
                );
                assert!(edited_lines[i].contains(amount) && edited_lines[i].contains(&target));
            }
            // Read back, every step but the walks' targets is as it was.
            let read = |text: &str| {
                WorkoutDoc {
                    steps: super::doc(text, None).steps,
                }
                .leaves()
                .into_iter()
                .map(|leaf| LeafStep { pace: None, ..leaf })
                .collect::<Vec<_>>()
            };
            assert_eq!(read(&description), read(&edited));
        }
    }
}
