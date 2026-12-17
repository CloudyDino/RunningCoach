//! Partial port of `RecentRunPattern.kt`.
//!
//! The desktop infers the athlete's weekly running pattern from completed, unrestricted weeks.
//! `recentRunPattern` itself waits on `CalendarSpan` and `VolumeHistory` (not yet ported); this
//! module carries the pieces [`crate::plan_request_validator`] already needs, plus the
//! [`RunPattern`] record the inference returns.

use std::collections::BTreeSet;

use crate::plan_generator::DayNum;

/// How the athlete has been running: weekly frequency, usual run days and usual long-run day.
#[derive(Debug, Clone, PartialEq)]
pub struct RunPattern {
    pub runs_per_week: i32,
    pub run_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
}

/// The runs per week a plan may have (SPEC "Generator input limits and constraints").
///
/// Kotlin's `internal val PLAN_RUNS_PER_WEEK = 3..7`.
pub fn plan_runs_per_week() -> std::ops::RangeInclusive<i32> {
    3..=7
}

/// The weeks the pattern scan covers, as Kotlin's `internal const val RUN_PATTERN_WEEKS = 8L`.
pub const RUN_PATTERN_WEEKS: i64 = 8;