//! Down-week volume maths — DownWeekMath.kt.
//!
//! Every `every` full weeks an easy week at `DOWN_WEEK_SHARE` of the full week before it, its long run at most
//! `DOWN_WEEK_SHARE` of that week's long run and no hard session (Pfitzinger, Faster Road Racing ch. 2; Advanced
//! Marathoning ch. 3; Daniels' Running Formula ch. 16).

use crate::plan_type::PlanType;
use crate::volume_math;

const MAX_WEEKS_WITHOUT: i32 = 8;
const WEEKS_BEFORE_PEAK: i32 = 2;
const WEEKS_BEFORE_BASE_END: i32 = 1;
const MIN_RUNS: i32 = 2;

/// A down week's volume, and its long run's, as a share of the full week before it (SPEC AC 91, 94).
pub const DOWN_WEEK_SHARE: f64 = 0.8;

/// The full weeks that may become down weeks, before availability and size constraints.
pub fn down_week_candidates(
    every: Option<i32>,
    weeks: i32,
    build_weeks: i32,
    r#type: PlanType,
) -> Vec<i32> {
    let interval = match every {
        Some(interval) => interval,
        None => return Vec::new(),
    };
    if weeks <= MAX_WEEKS_WITHOUT {
        return Vec::new();
    }
    let last = build_weeks
        - if r#type == PlanType::Base {
            WEEKS_BEFORE_BASE_END
        } else {
            WEEKS_BEFORE_PEAK
        };
    // Kotlin's `(interval + 1..last step interval + 1)`.
    let step = interval + 1;
    let mut out = Vec::new();
    let mut value = step;
    while value <= last {
        out.push(value);
        value += step;
    }
    out
}

/// The target week volume and the maximum whole units its long run may take.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct DownWeekSize {
    pub target: f64,
    pub long_cap_units: i32,
}

/// Null if a down week cannot hold a long run and an easy run at their minimum sizes.
pub fn down_week_size(
    previous_volume: f64,
    previous_long: Option<f64>,
    unit: f64,
    minimum_units: i32,
) -> Option<DownWeekSize> {
    let previous_long = previous_long?;
    let long_cap = volume_math::whole_units(DOWN_WEEK_SHARE * previous_long, unit);
    let target = DOWN_WEEK_SHARE * previous_volume;
    if long_cap < minimum_units || volume_math::whole_units(target, unit) < MIN_RUNS * minimum_units
    {
        return None;
    }
    Some(DownWeekSize {
        target,
        long_cap_units: long_cap,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn candidate_weeks_respect_plan_type_and_short_plans() {
        assert_eq!(
            down_week_candidates(Some(3), 17, 17, PlanType::Base),
            vec![4, 8, 12, 16]
        );
        assert_eq!(
            down_week_candidates(Some(3), 17, 17, PlanType::Race),
            vec![4, 8, 12]
        );
        assert_eq!(
            down_week_candidates(Some(3), 8, 8, PlanType::Base),
            Vec::<i32>::new()
        );
        assert_eq!(
            down_week_candidates(None, 17, 17, PlanType::Base),
            Vec::<i32>::new()
        );
    }

    #[test]
    fn size_needs_a_long_and_easy_run_above_the_minimum() {
        assert_eq!(
            down_week_size(26.0, Some(13.0), 1.0, 10),
            Some(DownWeekSize {
                target: 20.8,
                long_cap_units: 10
            })
        );
        assert_eq!(down_week_size(24.0, Some(13.0), 1.0, 10), None);
        assert_eq!(down_week_size(26.0, Some(12.0), 1.0, 10), None);
        assert_eq!(down_week_size(26.0, None, 1.0, 10), None);
    }
}
