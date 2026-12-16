//! Deterministic plan generation from a validated spec, ported from `PlanGenerator.kt`. Every week reads the same
//! method bands (AC 75, 155).
//!
//! A weekday is its `Weekday::num_days_from_monday()` (`Mon = 0 .. Sun = 6`), which equals Kotlin's
//! `DayOfWeek.ordinal`; chrono's `Weekday` is not `Ord`, so the generator's sets, sorts and comparisons run on the
//! number. The one place a real `Weekday` is needed — `TaperShape::for_race_on` — is passed `date.weekday()`.

use std::cmp::Ordering;
use std::collections::BTreeSet;

use crate::constants::DAYS_PER_WEEK;

/// A weekday as `Weekday::num_days_from_monday()`: `Mon = 0 .. Sun = 6`, equal to Kotlin's `DayOfWeek.ordinal`.
pub type DayNum = u32;
pub const MON: DayNum = 0;
pub const TUE: DayNum = 1;
pub const WED: DayNum = 2;
pub const THU: DayNum = 3;
pub const FRI: DayNum = 4;
pub const SAT: DayNum = 5;
pub const SUN: DayNum = 6;

/// The `count` `candidates` that, with `fixed`, spread most evenly round the week: the smallest gap is maximised,
/// then the next smallest, so a quality day lands away from the long run. Ties go to the earliest weekdays.
pub fn pick_spaced(candidates: &[DayNum], count: i32, fixed: &BTreeSet<DayNum>) -> Vec<DayNum> {
    let k = count.clamp(0, candidates.len() as i32) as usize;
    // Kotlin's `maxWith` keeps the first maximum; Rust's `max_by` keeps the last, so compare and keep the first.
    let mut best: Option<Vec<DayNum>> = None;
    let mut best_gaps: Option<Vec<i32>> = None;
    for combo in combinations(candidates, k) {
        let mut all = combo.clone();
        all.extend(fixed.iter().copied());
        let gaps = gaps(&all);
        let greater = match &best_gaps {
            None => true,
            Some(prev) => cmp_gaps(&gaps, prev) == Ordering::Greater,
        };
        if greater {
            best = Some(combo);
            best_gaps = Some(gaps);
        }
    }
    let mut result = best.unwrap_or_default();
    result.sort();
    result
}

/// Days between consecutive `days` round the week, smallest first.
fn gaps(days: &[DayNum]) -> Vec<i32> {
    // A lead-in with neither a long run nor a session may keep none of its easy days.
    if days.is_empty() {
        return Vec::new();
    }
    let mut sorted: Vec<i32> = days.iter().map(|&d| d as i32).collect();
    sorted.sort();
    let mut result: Vec<i32> = Vec::new();
    for pair in sorted.windows(2) {
        result.push(pair[1] - pair[0]);
    }
    let last = *sorted.last().unwrap();
    let first = sorted[0];
    result.push(DAYS_PER_WEEK as i32 - last + first);
    result.sort();
    result
}

/// Lexicographic order of two gap lists: the first differing gap decides, a prefix comparing equal.
fn cmp_gaps(a: &[i32], b: &[i32]) -> Ordering {
    for (x, y) in a.iter().zip(b.iter()) {
        let order = x.cmp(y);
        if order != Ordering::Equal {
            return order;
        }
    }
    Ordering::Equal
}

/// Every `k`-subset of `items`, in the order Kotlin's `combinations` generates them (so `pick_spaced`'s first-max
/// tie-break agrees).
fn combinations<T: Clone>(items: &[T], k: usize) -> Vec<Vec<T>> {
    if k == 0 {
        return vec![Vec::new()];
    }
    let mut result = Vec::new();
    for i in 0..items.len() {
        for mut combo in combinations(&items[i + 1..], k - 1) {
            let mut head = vec![items[i].clone()];
            head.append(&mut combo);
            result.push(head);
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Weekday;

    fn day(w: Weekday) -> DayNum {
        w.num_days_from_monday()
    }

    #[test]
    fn pick_spaced_clamps_corrupt_counts_to_available_days() {
        assert_eq!(
            vec![day(Weekday::Mon), day(Weekday::Wed)],
            pick_spaced(
                &[day(Weekday::Mon), day(Weekday::Wed)],
                4,
                &BTreeSet::from([day(Weekday::Sun)]),
            ),
        );
    }
}