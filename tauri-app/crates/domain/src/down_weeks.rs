//! Down weeks (SPEC D3, "Down-week frequency, size and placement"), ported from `DownWeeks.kt`: every
//! `PlanSpec.down_week_every` full weeks an easy week at `SHARE` of the full week before it, its long run at most
//! `SHARE` of that week's long run and no hard session (Pfitzinger, Faster Road Racing ch. 2; Advanced Marathoning
//! ch. 3; Daniels' Running Formula ch. 16).

use std::collections::{BTreeMap, BTreeSet};

use crate::down_week_math::{self, DownWeekSize, DOWN_WEEK_SHARE};
use crate::plan_spec::PlanSpec;

/// A down week's volume, and its long run's, as a share of the full week before it (SPEC AC 91, 94).
pub const SHARE: f64 = DOWN_WEEK_SHARE;

/// The full weeks m × (N + 1), m ≥ 1, through B − 2 that `spec` may make down weeks (SPEC AC 88, 89); through F − 1
/// in a Base plan, whose every full week builds and none peaks, so its cycle follows to the end (a 17-week Base plan
/// with N = 3 has weeks 4, 8, 12 and 16); none with down weeks Off, in a plan of 8 weeks or fewer (AC 90) or in a
/// Maintenance plan, which builds no week. The lead-in never counts toward N.
pub fn candidates(spec: &PlanSpec) -> Vec<i32> {
    down_week_math::down_week_candidates(
        spec.down_week_every,
        spec.weeks,
        spec.build_weeks(),
        spec.goal.r#type(),
    )
}

/// The down weeks of `spec`'s plan, each full week with its [`DownWeekSize`]: the [`candidates`] that neither hold
/// nor follow a `held` week index (AC 96), and whose week before, as `size_after` reads it, can hold one (AC 97).
pub fn placed(
    spec: &PlanSpec,
    held: &BTreeSet<i32>,
    size_after: &dyn Fn(i32) -> Option<DownWeekSize>,
) -> BTreeMap<i32, DownWeekSize> {
    eligible(spec, held)
        .iter()
        .filter_map(|&full_week| size_after(full_week - 1).map(|size| (full_week, size)))
        .collect()
}

/// The [`candidates`] that neither hold nor follow a `held` week index (AC 96): those [`placed`] sizes.
pub fn eligible(spec: &PlanSpec, held: &BTreeSet<i32>) -> Vec<i32> {
    candidates(spec)
        .into_iter()
        .filter(|&it| {
            !held.contains(&spec.week_index(it)) && !held.contains(&(spec.week_index(it) - 1))
        })
        .collect()
}

/// The down week after a full week of `previous_volume` whose long run is `previous_long`, in whole `unit`s:
/// `SHARE` of the week, its long run at most `SHARE` of `previous_long`. Null when that cannot hold a long run and
/// an easy run of `minimum_units` each, or the week has no long run (AC 97).
pub fn size(
    previous_volume: f64,
    previous_long: Option<f64>,
    unit: f64,
    minimum_units: i32,
) -> Option<DownWeekSize> {
    down_week_math::down_week_size(previous_volume, previous_long, unit, minimum_units)
}
