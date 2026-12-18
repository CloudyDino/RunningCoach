//! Whether a long run or session sits the day before or after another — HardDaysSpacing.kt.

use std::ptr;

use crate::classified_workout::ClassifiedWorkout;
use crate::date_stretch::days_between_long;
use crate::hard_days::is_hard;

/// Whether `other`, not `placed` itself, is a long run or session the day before or after `placed`.
///
/// Kotlin's `!==` is reference identity; `std::ptr::eq` is the same test on Rust references, which —
/// unlike comparing workout ids — also tells apart two distinct workouts that happen to share an id.
pub fn hard_days_next_to(placed: &ClassifiedWorkout, other: &ClassifiedWorkout) -> bool {
    !ptr::eq(placed, other)
        && is_hard(other.kind)
        && days_between_long(placed.date, other.date).abs() == 1
}
