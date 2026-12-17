//! Rewrites an existing workout's description for an edited step list — WorkoutTextEditor.kt.
//!
//! intervals.icu reads every paced step back with both a distance and a duration and nothing saying which one
//! the author wrote, so re-encoding a read-back doc silently turns `3mi` into `1710s`. Here every unchanged step
//! line is copied verbatim, and a changed step keeps its original line's unit, plus its amount text when that
//! amount is unchanged. An inserted step (such as a split-off injury-cut marker) takes the unit of the line it is
//! placed next to. A written step's pace is per mile or per kilometre as its line's, else as the line beside it, else
//! as the description's first pace (QA-6).

use std::collections::BTreeMap;
use std::sync::OnceLock;

use fancy_regex::Regex;

use crate::num::kotlin_round;
use crate::workout_classifier::{is_fully_encodable, may_omit_pace};
use crate::workout_encoder::{amount, encode_leaf, encode_leaf_with_amount, shown_amount};
use crate::workout_model::{DistanceUnit, LeafStep, StepNode, VolumeUnit, WorkoutDoc};

macro_rules! pattern {
    ($name:ident, $pattern:expr) => {
        fn $name() -> &'static Regex {
            static RE: OnceLock<Regex> = OnceLock::new();
            RE.get_or_init(|| Regex::new($pattern).expect("a valid pattern"))
        }
    };
}

pattern!(step_line, r"^\s*-\s");
pattern!(repeat_line, r"(?:^|\s)(\d+)x\s*$");
pattern!(distance_amount, r"^\d+(?:\.\d+)?(mi|km)$");
pattern!(time_amount, r"^(?:\d+(?:\.\d+)?[hms])+$");
pattern!(pace_target, r"\d+:\d{2}/(mi|km)\b");

// One pace written alone (`5:00/km`), not either end of a range.
pattern!(single_pace, r"(?<![-\d:])\d+:\d{2}/(?:mi|km)(?![-\w])");

/// `description` with `before` (the doc intervals.icu parsed from it) edited into `after`, the plan's unit for a
/// step written where no line says its pace unit; null when the description's step lines do not line up with
/// `before`, or a changed step's unit cannot be known.
pub fn edit(description: &str, before: &[StepNode], after: &[StepNode]) -> Option<String> {
    edit_in_unit(description, before, after, DistanceUnit::MI)
}

/// [`edit`] with the pace unit a step written where no line says its pace unit takes.
pub fn edit_in_unit(
    description: &str,
    before: &[StepNode],
    after: &[StepNode],
    pace_unit: DistanceUnit,
) -> Option<String> {
    let lines: Vec<String> = description.split('\n').map(str::to_string).collect();
    let located = locate(&lines, before)?;
    let mut edits = Edits {
        lines,
        pace_unit: pace_unit_of(description).unwrap_or(pace_unit),
        replaced: BTreeMap::new(),
    };
    // One blank line between top-level nodes, as the Kotlin `TOP_LEVEL_SEPARATOR = listOf("")`.
    if edits.apply(&located, after, &["".to_string()]) {
        Some(edits.render())
    } else {
        None
    }
}

/// `description` with each line intervals.icu parsed into one of `steps` written as
/// [`encode_leaf_with_amount`] writes that step, in the line's unit with its amount as [`shown_amount`] shows it;
/// every other line, and a step the encoder cannot write, stays as it is. Null when the description's step lines
/// do not line up with `steps`. For display: two texts normalised alike differ only where their steps do, whatever
/// amount text each line had, and [`edit`] still lines the result up with `steps`.
pub fn normalised(description: &str, steps: &[StepNode]) -> Option<String> {
    let mut lines: Vec<String> = description.split('\n').map(str::to_string).collect();
    let pace_unit = pace_unit_of(description).unwrap_or(DistanceUnit::MI);
    let located = locate(&lines, steps)?;
    for located in &located {
        normalise(&mut lines, located, pace_unit);
    }
    Some(lines.join("\n"))
}

/// `steps`' top-level single steps as `description`'s lines write them: each in its line's unit and carrying only
/// that amount, so its amount is the one an [`edit`] writes for it. A repeat block, or a step that cannot be
/// written in its line's unit, is null. Null when the description's step lines do not line up with `steps`.
pub fn as_written(description: &str, steps: &[StepNode]) -> Option<Vec<Option<LeafStep>>> {
    let lines: Vec<String> = description.split('\n').map(str::to_string).collect();
    let located = locate(&lines, steps)?;
    Some(
        located
            .iter()
            .map(|located| match &located.node {
                StepNode::Leaf(leaf) => amount_of(&lines[located.lines[0]])
                    .and_then(|amount| in_unit(leaf, amount.unit)),
                StepNode::Repeat(_) => None,
            })
            .collect(),
    )
}

fn normalise(lines: &mut Vec<String>, located: &Located, pace_unit: DistanceUnit) {
    match &located.node {
        StepNode::Leaf(node) => {
            let i = located.lines[0];
            if let Some(encoded) = encoded_in_place(node, &lines[i], pace_unit) {
                lines[i] = encoded;
            }
        }
        StepNode::Repeat(_) => {
            for child in &located.children {
                normalise(lines, child, pace_unit);
            }
        }
    }
}

/// `step` as the encoder writes it in `line`'s unit and pace unit (else `pace_unit`), its amount as shown; null
/// when it cannot be written so.
fn encoded_in_place(step: &LeafStep, line: &str, pace_unit: DistanceUnit) -> Option<String> {
    let amount = amount_of(line)?;
    let in_line_unit = in_unit(step, amount.unit)?;
    let doc = WorkoutDoc {
        steps: vec![StepNode::Leaf(in_line_unit.clone())],
    };
    if !is_fully_encodable(Some(&doc)) {
        return None;
    }
    encode_leaf_with_amount(
        &in_line_unit,
        &shown_amount(&in_line_unit).ok()?,
        amount.pace_unit.unwrap_or(pace_unit),
    )
    .ok()
}

/// A step node of the original doc with the description line indices it was parsed from. Kotlin's
/// `Located` holds a `StepNode` reference and `RepeatBlock.steps` is a `List<LeafStep>` used where a
/// `List<StepNode>` is expected (Kotlin lists are covariant); Rust holds the node, which is small and
/// compared structurally either way.
struct Located {
    node: StepNode,
    lines: Vec<usize>,
    children: Vec<Located>,
}

/// The amount token of a step line; `unit` is null for a time amount. `pace_unit` is the line's pace unit, null
/// with no pace.
struct Amount {
    token: String,
    unit: Option<DistanceUnit>,
    pace_unit: Option<DistanceUnit>,
}

/// The unit of the first pace target in `text` (`5:49/km-6:28/km`), null with none.
fn pace_unit_of(text: &str) -> Option<DistanceUnit> {
    pace_target()
        .captures(text)
        .ok()?
        .and_then(|caps| caps.get(1))
        .map(|g| unit_named(g.as_str()))
}

fn unit_named(label: &str) -> DistanceUnit {
    if label == DistanceUnit::MI.label() {
        DistanceUnit::MI
    } else {
        DistanceUnit::KM
    }
}

fn is_step(line: &str) -> bool {
    step_line().is_match(line).unwrap_or(false)
}

/// A step line intervals.icu parses as a step: a bullet with an amount; a bullet with none (`- Bring water`) is
/// a note.
fn is_parsed_step(line: &str) -> bool {
    is_step(line) && amount_of(line).is_some()
}

fn repeat_reps(line: &str) -> Option<i32> {
    if is_step(line) {
        return None;
    }
    repeat_line()
        .captures(line)
        .ok()?
        .and_then(|caps| caps.get(1))?
        .as_str()
        .parse()
        .ok()
}

fn locate(lines: &[String], nodes: &[StepNode]) -> Option<Vec<Located>> {
    let mut cursor = 0usize;
    let mut located = Vec::with_capacity(nodes.len());
    for node in nodes {
        let at = next_structural(lines, &mut cursor)?;
        match node {
            StepNode::Leaf(_) => {
                if is_parsed_step(&lines[at]) {
                    located.push(Located {
                        node: node.clone(),
                        lines: vec![at],
                        children: Vec::new(),
                    });
                } else {
                    return None;
                }
            }
            StepNode::Repeat(block) => {
                if repeat_reps(&lines[at]) != Some(block.reps) {
                    return None;
                }
                let mut children = Vec::with_capacity(block.steps.len());
                for (i, step) in block.steps.iter().enumerate() {
                    let child = at + 1 + i;
                    if child >= lines.len() || !is_parsed_step(&lines[child]) {
                        return None;
                    }
                    children.push(Located {
                        node: StepNode::Leaf(step.clone()),
                        lines: vec![child],
                        children: Vec::new(),
                    });
                }
                cursor = at + 1 + block.steps.len();
                let mut all_lines = vec![at];
                all_lines.extend(children.iter().flat_map(|c| c.lines.iter().copied()));
                located.push(Located {
                    node: node.clone(),
                    lines: all_lines,
                    children,
                });
            }
        }
    }
    if next_structural(lines, &mut cursor).is_none() {
        Some(located)
    } else {
        None
    }
}

/// `nextStructural` as in Kotlin: the next line that is a parsed step or a repeat header, advancing the
/// cursor past it.
fn next_structural(lines: &[String], cursor: &mut usize) -> Option<usize> {
    while *cursor < lines.len()
        && !is_parsed_step(&lines[*cursor])
        && repeat_reps(&lines[*cursor]).is_none()
    {
        *cursor += 1;
    }
    if *cursor < lines.len() {
        *cursor += 1;
        Some(*cursor - 1)
    } else {
        None
    }
}

fn amount_of(line: &str) -> Option<Amount> {
    let pace_unit = pace_unit_of(line);
    let trimmed = line.trim();
    // `removePrefix("-")` keeps the string when the prefix is absent.
    let without_bullet = trimmed.strip_prefix('-').unwrap_or(trimmed);
    // Kotlin splits the trimmed string on `\s+`; `split_whitespace` ignores surrounding whitespace
    // itself, so the extra `trim` the Kotlin performs changes no token.
    without_bullet.split_whitespace().find_map(|token| {
        distance_amount()
            .captures(token)
            .ok()?
            .and_then(|caps| {
                Some(Amount {
                    token: token.to_string(),
                    unit: Some(unit_named(caps.get(1)?.as_str())),
                    pace_unit,
                })
            })
            .or_else(|| {
                if time_amount().is_match(token).unwrap_or(false) {
                    Some(Amount {
                        token: token.to_string(),
                        unit: None,
                        pace_unit,
                    })
                } else {
                    None
                }
            })
    })
}

/// A step with no original line, its pace per `pace_unit`; refused when it carries a distance without saying its
/// unit, or has no pace target the encoder could write ([`writes_pace`]).
fn encode_new_leaf(step: &LeafStep, pace_unit: DistanceUnit) -> Option<String> {
    if (step.distance_m.is_some() && step.distance_unit.is_none()) || !writes_pace(step) {
        return None;
    }
    encode_leaf(step, pace_unit).ok()
}

/// Whether the encoder can write `step`'s target: it has a pace, or is a stride or hill sprint run by feel. A
/// step written outside the app may have none (a heart-rate target), and an edit of its line is then refused, not
/// thrown.
fn writes_pace(step: &LeafStep) -> bool {
    step.pace.is_some() || may_omit_pace(step)
}

/// `node` written new, beside `neighbour`'s line when it has one, its paces per that line's unit, else
/// `pace_unit`.
fn encode_new(
    node: &StepNode,
    pace_unit: DistanceUnit,
    neighbour: Option<&Amount>,
) -> Option<Vec<String>> {
    let unit = neighbour.and_then(|n| n.pace_unit).unwrap_or(pace_unit);
    match node {
        StepNode::Leaf(leaf) => {
            encode_new_leaf(&in_unit_of(leaf, neighbour), unit).map(|s| vec![s])
        }
        StepNode::Repeat(block) => {
            let mut lines = vec![format!("{}x", block.reps)];
            for step in &block.steps {
                lines.push(encode_new_leaf(&in_unit_of(step, neighbour), unit)?);
            }
            Some(lines)
        }
    }
}

/// `leaf` in `neighbour`'s unit when it carries that amount: a read-back leaf has both a distance and a
/// duration, so without this an inserted step would be written as a distance next to timed steps.
fn in_unit_of(leaf: &LeafStep, neighbour: Option<&Amount>) -> LeafStep {
    match neighbour {
        Some(neighbour) => in_unit(leaf, neighbour.unit).unwrap_or_else(|| leaf.clone()),
        None => leaf.clone(),
    }
}

/// `leaf` written in `unit` (time when null), converting its other amount at its pace; null when it cannot be.
fn in_unit(leaf: &LeafStep, unit: Option<DistanceUnit>) -> Option<LeafStep> {
    // The same one estimate the rules measure volume with, so written amounts agree with them. A walk is
    // written as the distance it covers, though no running distance counts it (QA-24): this is the step's
    // amount, not volume.
    let time = leaf.volume(VolumeUnit::TimeSec, false);
    let seconds = if time > 0.0 {
        Some(kotlin_round(time) as i32)
    } else {
        None
    };
    let metres = leaf.volume(VolumeUnit::DistanceM, true);
    let metres = if metres > 0.0 { Some(metres) } else { None };
    match unit {
        None => seconds.map(|s| LeafStep {
            duration_sec: Some(s),
            distance_m: None,
            distance_unit: None,
            ..leaf.clone()
        }),
        Some(unit) => metres.map(|m| LeafStep {
            distance_m: Some(m),
            distance_unit: Some(unit),
            duration_sec: None,
            ..leaf.clone()
        }),
    }
}

fn rewrite_leaf(
    before: &LeafStep,
    line: &str,
    after: &LeafStep,
    pace_unit: DistanceUnit,
) -> Option<String> {
    if after == before {
        return Some(line.to_string());
    }
    let original = amount_of(line)?;
    let unit = original.unit;
    // A step that cannot be written in its line's unit is refused rather than switched to another unit.
    let step = in_unit(after, unit).filter(writes_pace)?;
    let amount_unchanged = if unit.is_some() {
        step.distance_m == before.distance_m
    } else {
        step.duration_sec == before.duration_sec
    };
    let line_pace_unit = original.pace_unit.unwrap_or(pace_unit);
    let amount_text = if amount_unchanged {
        original.token
    } else {
        amount(&step).ok()?
    };
    let encoded = encode_leaf_with_amount(&step, &amount_text, line_pace_unit).ok()?;
    // A single pace the edit leaves as it was keeps its own text, rather than the band it reads back as.
    let single = single_pace()
        .find(line)
        .ok()?
        .map(|m| m.as_str().to_string());
    let pace = step.pace;
    if let (Some(single), Some(pace)) = (single, pace) {
        if Some(pace) == before.pace {
            return Some(encoded.replace(&pace.wire_text(line_pace_unit), &single));
        }
    }
    Some(encoded)
}

/// Edits of `lines`; a step written where no line beside it says its pace unit has its pace per `pace_unit`.
struct Edits {
    lines: Vec<String>,
    pace_unit: DistanceUnit,
    replaced: BTreeMap<usize, Vec<String>>,
}

impl Edits {
    fn current(&self, i: usize) -> Vec<String> {
        self.replaced
            .get(&i)
            .cloned()
            .unwrap_or_else(|| vec![self.lines[i].clone()])
    }

    fn render(&self) -> String {
        self.lines
            .iter()
            .enumerate()
            .flat_map(|(i, _)| self.current(i))
            .collect::<Vec<_>>()
            .join("\n")
    }

    /// Edits `before` into `after`, pairing unchanged nodes by longest common subsequence.
    fn apply(&mut self, before: &[Located], after: &[StepNode], separator: &[String]) -> bool {
        let before_nodes: Vec<StepNode> = before.iter().map(|l| l.node.clone()).collect();
        let mut pairs = common_pairs(&before_nodes, after);
        // The trailing hunk, as the Kotlin `+ (before.size to after.size)` sentinel.
        pairs.push((before.len(), after.len()));
        let mut b = 0usize;
        let mut a = 0usize;
        for (match_b, match_a) in pairs {
            if !self.hunk(before, b, match_b, &after[a..match_a], separator) {
                return false;
            }
            b = match_b + 1;
            a = match_a + 1;
        }
        true
    }

    /// Changed nodes pair up in order; leftover old nodes are dropped and leftover new nodes inserted.
    fn hunk(
        &mut self,
        before: &[Located],
        from: usize,
        to: usize,
        news: &[StepNode],
        separator: &[String],
    ) -> bool {
        let olds: Vec<&Located> = before[from..to].iter().collect();
        for (old, new) in olds.iter().zip(news) {
            if !self.rewrite(old, new) {
                return false;
            }
        }
        for old in olds.iter().skip(news.len()) {
            self.remove(old, separator);
        }
        let inserted: Vec<&StepNode> = news.iter().skip(olds.len()).collect();
        if inserted.is_empty() {
            return true;
        }
        let anchor_after =
            olds.last()
                .copied()
                .or_else(|| if from > 0 { before.get(from - 1) } else { None });
        let neighbour_line = anchor_after
            .and_then(|anchor| anchor.lines.last())
            .or_else(|| before.get(to).and_then(|node| node.lines.first()));
        let neighbour = neighbour_line.and_then(|it| amount_of(&self.lines[*it]));
        let mut added: Vec<Vec<String>> = Vec::new();
        for node in &inserted {
            match encode_new(node, self.pace_unit, neighbour.as_ref()) {
                Some(lines) => added.push(lines),
                None => return false,
            }
        }
        if let Some(anchor) = anchor_after {
            let last = *anchor.lines.last().expect("a located node has lines");
            let mut new_lines = self.current(last);
            for lines in &added {
                for sep in separator {
                    new_lines.push(sep.clone());
                }
                new_lines.extend(lines.iter().cloned());
            }
            self.replaced.insert(last, new_lines);
        } else {
            let first = match before.get(to).and_then(|node| node.lines.first()).copied() {
                Some(first) => first,
                None => return false,
            };
            let mut new_lines = Vec::new();
            for lines in &added {
                new_lines.extend(lines.iter().cloned());
                for sep in separator {
                    new_lines.push(sep.clone());
                }
            }
            new_lines.extend(self.current(first));
            self.replaced.insert(first, new_lines);
        }
        true
    }

    fn rewrite(&mut self, old: &Located, new: &StepNode) -> bool {
        match (&old.node, new) {
            (StepNode::Leaf(node), StepNode::Leaf(new_leaf)) => {
                let i = old.lines[0];
                match rewrite_leaf(node, &self.lines[i], new_leaf, self.pace_unit) {
                    Some(line) => {
                        self.replaced.insert(i, vec![line]);
                        true
                    }
                    None => false,
                }
            }
            (StepNode::Repeat(node), StepNode::Repeat(new_block)) => {
                let header = *old.lines.first().expect("a located node has lines");
                if node.reps != new_block.reps {
                    // The Kotlin `!!`: a repeat line the header regex did not match is a bug, not user input.
                    let caps = repeat_line()
                        .captures(&self.lines[header])
                        .ok()
                        .flatten()
                        .expect("a repeat header carries its count");
                    let digits = caps.get(1).expect("the count is a group").as_str();
                    let whole = caps.get(0).expect("the whole match");
                    // Kotlin's `match.value.indexOf(digits)`: the offset within the match, not the line.
                    let start = whole.start()
                        + whole
                            .as_str()
                            .find(digits)
                            .expect("the digits are in the match");
                    let line = &self.lines[header];
                    self.replaced.insert(
                        header,
                        vec![format!(
                            "{}{}{}",
                            &line[..start],
                            new_block.reps,
                            &line[start + digits.len()..]
                        )],
                    );
                }
                // Kotlin passes `new.steps` (a `List<LeafStep>`) where a `List<StepNode>` is expected;
                // Kotlin lists are covariant, Rust wraps each leaf.
                let steps: Vec<StepNode> = new_block
                    .steps
                    .iter()
                    .map(|s| StepNode::Leaf(s.clone()))
                    .collect();
                self.apply(&old.children, &steps, &[])
            }
            _ => {
                let first = *old.lines.first().expect("a located node has lines");
                match encode_new(new, self.pace_unit, None) {
                    Some(lines) => {
                        self.replaced.insert(first, lines);
                    }
                    None => return false,
                }
                for &it in old.lines.iter().skip(1) {
                    self.replaced.insert(it, Vec::new());
                }
                true
            }
        }
    }

    /// Drops `old`'s lines and, between top-level nodes, one adjacent blank separator.
    fn remove(&mut self, old: &Located, separator: &[String]) {
        for &it in &old.lines {
            self.replaced.insert(it, Vec::new());
        }
        if separator.is_empty() {
            return;
        }
        // Kotlin's `old.lines.first() - 1` can be -1, which is never in `lines.indices`; `checked_sub`
        // keeps it out of the candidates the same way.
        let mut candidates = old
            .lines
            .last()
            .map(|last| last + 1)
            .into_iter()
            .chain(old.lines.first().and_then(|first| first.checked_sub(1)));
        if let Some(blank) = candidates.find(|it| {
            *it < self.lines.len()
                && !self.replaced.contains_key(it)
                && self.lines[*it].trim().is_empty()
        }) {
            self.replaced.insert(blank, Vec::new());
        }
    }
}

/// Index pairs of a longest common subsequence of `a` and `b`, in order.
fn common_pairs(a: &[StepNode], b: &[StepNode]) -> Vec<(usize, usize)> {
    let mut len = vec![vec![0usize; b.len() + 1]; a.len() + 1];
    for i in (0..a.len()).rev() {
        for j in (0..b.len()).rev() {
            len[i][j] = if a[i] == b[j] {
                len[i + 1][j + 1] + 1
            } else {
                len[i + 1][j].max(len[i][j + 1])
            };
        }
    }
    let mut pairs = Vec::new();
    let (mut i, mut j) = (0usize, 0usize);
    while i < a.len() && j < b.len() {
        if a[i] == b[j] {
            pairs.push((i, j));
            i += 1;
            j += 1;
        } else if len[i + 1][j] >= len[i][j + 1] {
            i += 1;
        } else {
            j += 1;
        }
    }
    pairs
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::METERS_PER_MILE;
    use crate::workout_encoder as encoder;
    use crate::workout_model::step_labels;
    use crate::workout_model::{PaceBand, RepeatBlock, StepIntensity};

    fn easy() -> PaceBand {
        PaceBand::new(560.0, 580.0)
    }
    fn long() -> PaceBand {
        PaceBand::new(540.0, 570.0)
    }
    fn sprint() -> PaceBand {
        PaceBand::new(360.0, 390.0)
    }
    fn walk() -> PaceBand {
        PaceBand::new(720.0, 840.0)
    }

    // Read back as intervals.icu returns it: every paced step has a distance AND a duration, and no unit.
    fn read_back(
        label: Option<&str>,
        seconds: i32,
        pace: PaceBand,
        intensity: StepIntensity,
    ) -> LeafStep {
        LeafStep::new(
            label,
            Some(seconds),
            Some(seconds as f64 / pace.mid_sec_per_mi() * METERS_PER_MILE),
            None,
            Some(pace),
            intensity,
        )
    }

    fn miles(label: Option<&str>, mi: f64, pace: PaceBand, intensity: StepIntensity) -> LeafStep {
        LeafStep {
            distance_m: Some(mi * METERS_PER_MILE),
            ..read_back(label, (mi * pace.mid_sec_per_mi()) as i32, pace, intensity)
        }
    }

    fn hill_description() -> String {
        "Easy miles with hill sprints\n\n- 3mi 9:20-9:40/mi Easy\n\n6x\n- hill sprints 10s 6:00/mi-6:30/mi Pace intensity=interval\n- walk back 90s 12:00/mi-14:00/mi Pace intensity=rest\n\n- 1mi 9:20-9:40/mi Easy"
            .to_string()
    }

    fn hill_doc() -> Vec<StepNode> {
        vec![
            StepNode::Leaf(miles(None, 3.0, easy(), StepIntensity::Active)),
            StepNode::Repeat(RepeatBlock {
                reps: 6,
                steps: vec![
                    read_back(
                        Some(step_labels::HILL_SPRINTS),
                        10,
                        sprint(),
                        StepIntensity::Interval,
                    ),
                    read_back(
                        Some(step_labels::WALK_BACK),
                        90,
                        walk(),
                        StepIntensity::Rest,
                    ),
                ],
            }),
            StepNode::Leaf(miles(None, 1.0, easy(), StepIntensity::Active)),
        ]
    }

    fn long_description() -> String {
        "- warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup\n- long 10mi 9:00/mi-9:30/mi Pace intensity=active\n- cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown"
            .to_string()
    }

    fn long_doc() -> Vec<StepNode> {
        vec![
            StepNode::Leaf(miles(
                Some(step_labels::WARM_UP),
                1.0,
                easy(),
                StepIntensity::Warmup,
            )),
            StepNode::Leaf(miles(
                Some(step_labels::LONG),
                10.0,
                long(),
                StepIntensity::Active,
            )),
            StepNode::Leaf(miles(
                Some(step_labels::COOL_DOWN),
                1.0,
                easy(),
                StepIntensity::Cooldown,
            )),
        ]
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `the read-back fixture is the trap - encoding it turns
    /// miles into seconds`.
    #[test]
    fn the_read_back_fixture_is_the_trap_encoding_it_turns_miles_into_seconds() {
        let encoded = encoder::encode(&hill_doc(), DistanceUnit::MI).expect("the doc encodes");
        assert!(!encoded.contains("3mi"));
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `removing hill sprints keeps every other line
    /// byte-identical and distance steps as distance`.
    #[test]
    fn removing_hill_sprints_keeps_every_other_line_byte_identical_and_distance_steps_as_distance()
    {
        let doc = hill_doc();
        let leaves: Vec<StepNode> = doc
            .iter()
            .filter(|node| matches!(node, StepNode::Leaf(_)))
            .cloned()
            .collect();
        let edited = edit(&hill_description(), &doc, &leaves).expect("the edit applies");
        assert_eq!(
            "Easy miles with hill sprints\n\n- 3mi 9:20-9:40/mi Easy\n\n- 1mi 9:20-9:40/mi Easy",
            edited
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `trimming the long run re-encodes only that line, in miles`.
    #[test]
    fn trimming_the_long_run_re_encodes_only_that_line_in_miles() {
        let doc = long_doc();
        let StepNode::Leaf(trimmed) = &doc[1] else {
            panic!("the long run is a leaf")
        };
        let after = vec![
            doc[0].clone(),
            StepNode::Leaf(LeafStep {
                distance_m: Some(8.0 * METERS_PER_MILE),
                duration_sec: Some(8 * 555),
                ..trimmed.clone()
            }),
            doc[2].clone(),
        ];
        let edited = edit(&long_description(), &doc, &after).expect("the edit applies");
        assert_eq!(
            "- warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup\n- long 8mi 9:00/mi-9:30/mi Pace intensity=active\n- cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown",
            edited
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a distance-only replacement of a timed step is written as
    /// time at its pace, or refused without a pace`.
    #[test]
    fn a_distance_only_replacement_of_a_timed_step_is_written_as_time_at_its_pace_or_refused_without_a_pace(
    ) {
        let description = "- easy 40m 9:20/mi-9:40/mi Pace intensity=active";
        let read = read_back(Some(step_labels::EASY), 2400, easy(), StepIntensity::Active);
        let three_miles = LeafStep::new(
            Some(step_labels::EASY),
            None,
            Some(3.0 * METERS_PER_MILE),
            Some(DistanceUnit::MI),
            Some(easy()),
            StepIntensity::Active,
        );
        let seconds = (3.0 * easy().mid_sec_per_mi()) as i32;

        let edited = edit(
            description,
            &[StepNode::Leaf(read.clone())],
            &[StepNode::Leaf(three_miles.clone())],
        )
        .expect("the edit applies");
        let timed = LeafStep {
            duration_sec: Some(seconds),
            distance_m: None,
            distance_unit: None,
            ..three_miles.clone()
        };
        assert_eq!(
            format!(
                "- easy {} 9:20/mi-9:40/mi Pace intensity=active",
                encoder::amount(&timed).expect("the time encodes")
            ),
            edited
        );
        assert!(edit(
            description,
            &[StepNode::Leaf(read)],
            &[StepNode::Leaf(LeafStep {
                pace: None,
                ..three_miles
            })]
        )
        .is_none());
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a bulleted note without an amount is kept as a note, not
    /// taken for a step`.
    #[test]
    fn a_bulleted_note_without_an_amount_is_kept_as_a_note_not_taken_for_a_step() {
        let with_note = format!("- Bring water\n{}", long_description());
        let doc = long_doc();
        let StepNode::Leaf(trimmed) = &doc[1] else {
            panic!("the long run is a leaf")
        };
        let after = vec![
            doc[0].clone(),
            StepNode::Leaf(LeafStep {
                distance_m: Some(8.0 * METERS_PER_MILE),
                duration_sec: Some(8 * 555),
                ..trimmed.clone()
            }),
            doc[2].clone(),
        ];
        let edited = edit(&with_note, &doc, &after).expect("the edit applies");
        assert_eq!(
            "- Bring water\n- warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup\n- long 8mi 9:00/mi-9:30/mi Pace intensity=active\n- cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown",
            edited
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a step inserted beside a timed step is written as time,
    /// as the injury cut splits a timed long run`.
    #[test]
    fn a_step_inserted_beside_a_timed_step_is_written_as_time_as_the_injury_cut_splits_a_timed_long_run(
    ) {
        let description = "- long 90m 9:00/mi-9:30/mi Pace intensity=active";
        // intervals.icu reads it back with a distance too, whose unit the app infers.
        let mut read = read_back(Some(step_labels::LONG), 5400, long(), StepIntensity::Active);
        read.distance_unit = Some(DistanceUnit::MI);
        let half = read.distance_m.expect("the read-back carries a distance") / 2.0;
        let rest = LeafStep {
            duration_sec: Some(2700),
            distance_m: Some(half),
            ..read.clone()
        };
        let marker = LeafStep {
            label: Some("injury cut march first".to_string()),
            ..rest.clone()
        };
        let edited = edit(
            description,
            &[StepNode::Leaf(read)],
            &[StepNode::Leaf(rest), StepNode::Leaf(marker)],
        )
        .expect("the edit applies");
        assert_eq!(
            "- long 45m 9:00/mi-9:30/mi Pace intensity=active\n\n- injury cut march first 45m 9:00/mi-9:30/mi Pace intensity=active",
            edited
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s T11 `an unpaced step that is not a stride is never written,
    /// inserted or in a repeat's place, and the edit is refused`.
    #[test]
    fn t11_an_unpaced_step_that_is_not_a_stride_is_never_written_inserted_or_in_a_repeats_place_and_the_edit_is_refused(
    ) {
        let description = "- long 90m 9:00/mi-9:30/mi Pace intensity=active";
        let mut read = read_back(Some(step_labels::LONG), 5400, long(), StepIntensity::Active);
        read.distance_unit = Some(DistanceUnit::MI);
        let unpaced = LeafStep::new(
            Some(step_labels::EASY),
            Some(600),
            None,
            None,
            None,
            StepIntensity::Active,
        );
        // Inserted after the run, and in the place of a repeat block: both refused, neither thrown by
        // the encoder.
        assert!(edit(
            description,
            &[StepNode::Leaf(read.clone())],
            &[
                StepNode::Leaf(read.clone()),
                StepNode::Leaf(unpaced.clone())
            ]
        )
        .is_none());
        let doc = hill_doc();
        assert!(edit(
            &hill_description(),
            &doc,
            &[doc[0].clone(), StepNode::Leaf(unpaced), doc[2].clone()]
        )
        .is_none());
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a re-paced step keeps its original amount text and a repeat
    /// count change keeps its step lines`.
    #[test]
    fn a_re_paced_step_keeps_its_original_amount_text_and_a_repeat_count_change_keeps_its_step_lines(
    ) {
        let doc = hill_doc();
        let StepNode::Repeat(block) = &doc[1] else {
            panic!("the sprints are a repeat block")
        };
        let StepNode::Leaf(last) = &doc[2] else {
            panic!("the cool-down is a leaf")
        };
        let after = vec![
            doc[0].clone(),
            StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: block.steps.clone(),
            }),
            StepNode::Leaf(LeafStep {
                pace: Some(long()),
                ..last.clone()
            }),
        ];
        let edited = edit(&hill_description(), &doc, &after).expect("the edit applies");
        assert_eq!(
            hill_description().replace("6x", "4x").replace(
                "- 1mi 9:20-9:40/mi Easy",
                "- 1mi 9:00/mi-9:30/mi Pace intensity=active"
            ),
            edited
        );
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a single-step edit of an external description keeps blank
    /// lines, notes and trailing whitespace byte-identical`.
    #[test]
    fn a_single_step_edit_of_an_external_description_keeps_blank_lines_notes_and_trailing_whitespace_byte_identical(
    ) {
        let lines = [
            "Long Run 10.0 mi  ",
            "",
            "Notes:\tkeep it conversational ",
            "- Bring water",
            "",
            "",
            "- warm up 1mi 9:20/mi-9:40/mi Pace intensity=warmup",
            "- long 10mi 9:00/mi-9:30/mi Pace intensity=active",
            "- cool down 1mi 9:20/mi-9:40/mi Pace intensity=cooldown",
            "",
        ];
        let doc = long_doc();
        let StepNode::Leaf(trimmed) = &doc[1] else {
            panic!("the long run is a leaf")
        };
        let after = vec![
            doc[0].clone(),
            StepNode::Leaf(LeafStep {
                distance_m: Some(8.0 * METERS_PER_MILE),
                duration_sec: Some(8 * 555),
                ..trimmed.clone()
            }),
            doc[2].clone(),
        ];
        let edited = edit(&lines.join("\n"), &doc, &after).expect("the edit applies");
        let expected: Vec<String> = lines
            .iter()
            .map(|it| {
                if it.starts_with("- long ") {
                    "- long 8mi 9:00/mi-9:30/mi Pace intensity=active".to_string()
                } else {
                    it.to_string()
                }
            })
            .collect();
        assert_eq!(expected.join("\n"), edited);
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
                    Some((metres / METERS_PER_MILE * pace.mid_sec_per_mi()) as i32),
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

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a walk written as a distance is rewritten as that distance
    /// and its new target, the other lines untouched`. The final read-back comparison needs the
    /// intervals.icu doc reader (`IcuText`), which is not ported yet, and moves with it.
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

            let edited = edit_in_unit(&description, &doc, &after, unit).expect("the edit applies");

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
        }
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a walk written as a distance is written as that distance
    /// alone`.
    #[test]
    fn a_walk_written_as_a_distance_is_written_as_that_distance_alone() {
        for unit in [DistanceUnit::MI, DistanceUnit::KM] {
            let (description, doc) = walks_in(unit);

            let written = as_written(&description, &doc).expect("the lines line up");

            let walk_step = written[2].as_ref().expect("the walk is a single step");
            assert_eq!(Some(unit), walk_step.distance_unit);
            let StepNode::Leaf(doc_walk) = &doc[2] else {
                panic!("the walk is a leaf")
            };
            assert_eq!(doc_walk.distance_m, walk_step.distance_m);
            assert_eq!(None, walk_step.duration_sec);
            // Normalised for display, the walk lines are written as the encoder writes them, still in
            // their unit.
            let shown = normalised(&description, &doc).expect("the lines line up");
            assert!(shown
                .split('\n')
                .filter(|line| line.contains("walk"))
                .all(|line| line
                    .split(' ')
                    .any(|it| it.ends_with(unit.label())
                        && it.starts_with(|c: char| c.is_ascii_digit()))));
        }
    }

    /// Mirrors `WorkoutTextEditorTest.kt`'s `a description whose step lines do not match the doc is
    /// refused`.
    #[test]
    fn a_description_whose_step_lines_do_not_match_the_doc_is_refused() {
        assert!(edit(
            "- 3mi 9:20-9:40/mi Easy",
            &hill_doc(),
            &hill_doc().into_iter().take(1).collect::<Vec<_>>()
        )
        .is_none());
    }

    /// Mirrors `WorkoutWritingCommonTest.kt`'s `editsOnlyTheChangedLineInTheOriginalUnits`.
    #[test]
    fn edits_only_the_changed_line_in_the_original_units() {
        let pace = PaceBand::new(540.0, 570.0);
        let long = LeafStep::new(
            Some(step_labels::LONG),
            Some(5550),
            Some(10.0 * METERS_PER_MILE),
            None,
            Some(pace),
            StepIntensity::Active,
        );
        let description = "- Bring water\n- long 10mi 9:00/mi-9:30/mi Pace intensity=active";
        let trimmed = LeafStep {
            duration_sec: Some(4440),
            distance_m: Some(8.0 * METERS_PER_MILE),
            ..long.clone()
        };
        assert_eq!(
            "- Bring water\n- long 8mi 9:00/mi-9:30/mi Pace intensity=active",
            edit(
                description,
                &[StepNode::Leaf(long.clone())],
                &[StepNode::Leaf(trimmed)]
            )
            .expect("the edit applies")
        );
        assert!(edit(
            description,
            &[],
            &[StepNode::Leaf(LeafStep {
                duration_sec: Some(4440),
                distance_m: Some(8.0 * METERS_PER_MILE),
                ..long
            })]
        )
        .is_none());
    }

    /// Mirrors `WorkoutWritingCommonTest.kt`'s `changingRepeatCountPreservesTheRestOfTheHeader`.
    #[test]
    fn changing_repeat_count_preserves_the_rest_of_the_header() {
        let pace = PaceBand::new(540.0, 570.0);
        let long = LeafStep::new(
            Some(step_labels::LONG),
            Some(5550),
            Some(10.0 * METERS_PER_MILE),
            None,
            Some(pace),
            StepIntensity::Active,
        );
        let description = "Repeat 12x  \n- long 10mi 9:00/mi-9:30/mi Pace intensity=active";
        let block = RepeatBlock {
            reps: 12,
            steps: vec![long.clone()],
        };
        assert_eq!(
            description.replace("12x", "4x"),
            edit(
                description,
                &[StepNode::Repeat(block.clone())],
                &[StepNode::Repeat(RepeatBlock {
                    reps: 4,
                    steps: block.steps,
                })]
            )
            .expect("the edit applies")
        );
    }
}
