//! The before/after diff a suggestion or plan revision shows — SuggestionDiff.kt.

use std::ops::RangeInclusive;
use std::sync::LazyLock;

use crate::workout_model::StepNode;

/// One row of an Away card's plan diff (SPEC AC 62): the workout's date as `label`, its title `now`
/// and the title it becomes, `proposed`; None when it is removed.
#[derive(Debug, Clone, PartialEq)]
pub struct PlanDiffLine {
    pub label: String,
    pub now: String,
    pub proposed: Option<String>,
}

/// A workout as a suggestion shows it: its title, its steps (None when unparsed) and its workout
/// text. `shown` is the title and text as the diff compares them, rendered as the other pane is so the
/// two differ only where the workout does; display only, never written or compared.
#[derive(Debug, Clone, PartialEq)]
pub struct WorkoutSnapshot {
    pub name: String,
    pub steps: Option<Vec<StepNode>>,
    pub text: String,
    pub shown: String,
}

impl WorkoutSnapshot {
    /// A new snapshot; `shown` defaults to `"{name}\n{text}"`.
    pub fn new(name: &str, steps: Option<Vec<StepNode>>, text: &str) -> WorkoutSnapshot {
        WorkoutSnapshot {
            name: name.to_string(),
            steps,
            text: text.to_string(),
            shown: format!("{name}\n{text}"),
        }
    }
}

/// How a diff line changed.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Change {
    Same,
    Added,
    Removed,
}

/// Stands in for a step the encoder cannot write, in a previewed after text that has no original
/// line for it; a diff never shows it ([`diff_lines`]).
pub const INCOMPLETE_STEP: &str = "(step without amount or pace)";

/// The encoder's default intensity token, which says nothing a reader needs; a diff never shows it
/// ([`diff_lines`]).
static ACTIVE_INTENSITY: LazyLock<fancy_regex::Regex> =
    LazyLock::new(|| fancy_regex::Regex::new(r"\s*intensity=active\b").unwrap());

/// The incomplete-step marker, escaped, as a regex.
static INCOMPLETE_STEP_MARK: LazyLock<fancy_regex::Regex> = LazyLock::new(|| {
    fancy_regex::Regex::new(r"\s*\(step without amount or pace\)").unwrap()
});

/// The character ranges a changed line's two panes highlight, as `(old, new)`.
type SpanPair = (Vec<RangeInclusive<usize>>, Vec<RangeInclusive<usize>>);

/// One line of a before/after diff; a [`Change::Same`] line is unchanged in both panes. A changed
/// line's `spans` are the character ranges that differ from the line it replaces, or the whole line
/// when it replaces none.
#[derive(Debug, Clone, PartialEq)]
pub struct DiffLine {
    pub text: String,
    pub change: Change,
    pub spans: Vec<RangeInclusive<usize>>,
}

impl DiffLine {
    /// A new diff line with no spans.
    pub fn new(text: &str, change: Change) -> DiffLine {
        DiffLine {
            text: text.to_string(),
            change,
            spans: Vec::new(),
        }
    }
}

/// Line diff of `before` against `after` along their longest common subsequence; removals precede
/// additions at a change. Encoder noise ([`ACTIVE_INTENSITY`], [`INCOMPLETE_STEP`]) is stripped first
/// (SPEC AC 119). Within a change the k-th removed line pairs with the k-th added one, and each
/// highlights only what lies between their common prefix and suffix (SPEC AC 118).
pub fn diff_lines(before: &str, after: &str) -> Vec<DiffLine> {
    let a: Vec<String> = before.lines().map(without_noise).collect();
    let b: Vec<String> = after.lines().map(without_noise).collect();
    // common[i][j]: longest common subsequence of a[i..] and b[j..].
    let mut common = vec![vec![0usize; b.len() + 1]; a.len() + 1];
    for i in (0..a.len()).rev() {
        for j in (0..b.len()).rev() {
            common[i][j] = if a[i] == b[j] {
                common[i + 1][j + 1] + 1
            } else {
                common[i + 1][j].max(common[i][j + 1])
            };
        }
    }
    let mut diff: Vec<DiffLine> = Vec::new();
    let (mut i, mut j) = (0, 0);
    while i < a.len() || j < b.len() {
        if i < a.len() && j < b.len() && a[i] == b[j] {
            diff.push(DiffLine::new(&a[i], Change::Same));
            i += 1;
            j += 1;
        } else if j == b.len() || (i < a.len() && common[i + 1][j] >= common[i][j + 1]) {
            diff.push(DiffLine::new(&a[i], Change::Removed));
            i += 1;
        } else {
            diff.push(DiffLine::new(&b[j], Change::Added));
            j += 1;
        }
    }
    with_spans(diff)
}

/// `line` without the encoder's default intensity token and the incomplete-step marker.
fn without_noise(line: &str) -> String {
    let line = ACTIVE_INTENSITY.replace_all(line, "");
    INCOMPLETE_STEP_MARK.replace_all(&line, "").into_owned()
}

/// `diff` with each changed line's spans: paired lines by common prefix and suffix, unpaired ones
/// whole.
fn with_spans(diff: Vec<DiffLine>) -> Vec<DiffLine> {
    let mut out: Vec<DiffLine> = Vec::new();
    let mut k = 0;
    while k < diff.len() {
        if diff[k].change == Change::Same {
            out.push(diff[k].clone());
            k += 1;
            continue;
        }
        let removed: Vec<&DiffLine> = diff[k..]
            .iter()
            .take_while(|l| l.change == Change::Removed)
            .collect();
        let added: Vec<&DiffLine> = diff[k + removed.len()..]
            .iter()
            .take_while(|l| l.change == Change::Added)
            .collect();
        let pairs = removed.len().min(added.len());
        let spans: Vec<SpanPair> = removed
            .iter()
            .zip(added.iter())
            .map(|(r, a)| changed_spans(&r.text, &a.text))
            .collect();
        for (n, r) in removed.iter().enumerate() {
            let mut line = (*r).clone();
            line.spans = if n < pairs {
                spans[n].0.clone()
            } else {
                whole(&r.text)
            };
            out.push(line);
        }
        for (n, a) in added.iter().enumerate() {
            let mut line = (*a).clone();
            line.spans = if n < pairs {
                spans[n].1.clone()
            } else {
                whole(&a.text)
            };
            out.push(line);
        }
        k += removed.len() + added.len();
    }
    out
}

/// The range of `old` and of `new` between their common prefix and suffix; empty for a side with
/// nothing there.
fn changed_spans(
    old: &str,
    new: &str,
) -> SpanPair {
    let old_chars: Vec<char> = old.chars().collect();
    let new_chars: Vec<char> = new.chars().collect();
    let prefix = common_prefix_len(&old_chars, &new_chars);
    let suffix = common_suffix_len(
        &old_chars[prefix..],
        &new_chars[prefix..],
    );
    let old_end = old_chars.len() - suffix;
    let new_end = new_chars.len() - suffix;
    (non_empty(prefix, old_end), non_empty(prefix, new_end))
}

/// The length of the longest common prefix of `a` and `b`.
fn common_prefix_len(a: &[char], b: &[char]) -> usize {
    let n = a.len().min(b.len());
    let mut i = 0;
    while i < n && a[i] == b[i] {
        i += 1;
    }
    i
}

/// The length of the longest common suffix of `a` and `b`.
fn common_suffix_len(a: &[char], b: &[char]) -> usize {
    let n = a.len().min(b.len());
    let mut i = 0;
    while i < n && a[a.len() - 1 - i] == b[b.len() - 1 - i] {
        i += 1;
    }
    i
}

/// The whole of `text` as one range, or none when it is empty.
// A `Vec` of one `RangeInclusive` is intended, not the range's elements.
#[allow(clippy::single_range_in_vec_init)]
fn whole(text: &str) -> Vec<RangeInclusive<usize>> {
    non_empty(0, text.chars().count())
}

/// Kotlin's `nonEmpty(range)`: the inclusive range `start..=end-1`, or none when `start >= end`.
// A `Vec` of one `RangeInclusive` is intended, not the range's elements.
#[allow(clippy::single_range_in_vec_init)]
fn non_empty(start: usize, end_exclusive: usize) -> Vec<RangeInclusive<usize>> {
    if start >= end_exclusive {
        Vec::new()
    } else {
        vec![start..=(end_exclusive - 1)]
    }
}

#[cfg(test)]
// The expected spans are `Vec`s of one `RangeInclusive`, not the ranges' elements.
#[allow(clippy::single_range_in_vec_init)]
mod tests {
    use super::*;

    /// Mirrors `SuggestionDiffPortableTest.kt`.
    #[test]
    fn preview_highlights_the_changed_amount_but_hides_encoder_noise() {
        assert_eq!(
            vec![
                DiffLine {
                    text: "- easy 4mi".to_string(),
                    change: Change::Removed,
                    spans: vec![7..=7],
                },
                DiffLine {
                    text: "- easy 3mi".to_string(),
                    change: Change::Added,
                    spans: vec![7..=7],
                },
                DiffLine::new("- walk", Change::Same),
            ],
            diff_lines(
                "- easy 4mi intensity=active\n- walk (step without amount or pace)",
                "- easy 3mi\n- walk"
            )
        );
    }

    #[test]
    fn unpaired_lines_highlight_their_full_content() {
        assert_eq!(
            vec![
                DiffLine::new("x", Change::Same),
                DiffLine {
                    text: "6x".to_string(),
                    change: Change::Removed,
                    spans: vec![0..=1],
                },
                DiffLine {
                    text: "- strides".to_string(),
                    change: Change::Removed,
                    spans: vec![0..=8],
                },
            ],
            diff_lines("x\n6x\n- strides", "x")
        );
    }
}