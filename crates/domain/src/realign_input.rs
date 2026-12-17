//! How a Base or Maintenance plan is realigned — RealignInput.kt.

use std::collections::BTreeSet;

use crate::plan_generator::DayNum;
use crate::plan_type::PlanType;
use crate::revisable::Revisable;

/// How a Base or Maintenance plan is realigned (SPEC AC 141): its workouts moved later, or rebuilt
/// from today.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum RealignOption {
    ShiftLater,
    Rebuild,
}

/// What an applied plan's record says it was built from, beyond what the analysis reads (SPEC AC 134,
/// 143): its race distance (None without a race), run days, long-run day, peak ceiling and down-week
/// interval (None: Off), and the athlete's past-year peak week it was built under (`build_peak_week`,
/// 0.0 for none; None in a record from before it was stored, too-hard COR-1).
#[derive(Debug, Clone, PartialEq)]
pub struct RealignInput {
    pub race_distance_m: Option<f64>,
    /// A weekday as `DayNum` (`Mon = 0 .. Sun = 6`), as the generator's run days are; chrono's
    /// `Weekday` is not `Ord`, so the set holds the number.
    pub run_days: BTreeSet<DayNum>,
    pub long_run_day: DayNum,
    pub peak_ceiling: Option<f64>,
    pub down_week_every: Option<i32>,
    pub build_peak_week: Option<f64>,
}

/// Whether this kind of plan may offer realignment for the current athlete.
pub fn realignable(plan_type: PlanType, revisable: Revisable) -> bool {
    revisable == Revisable::Yes && plan_type != PlanType::PostRace
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors `RealignInputTest.kt`.
    #[test]
    fn only_applied_plans_built_for_this_athlete_can_be_realigned_and_never_post_race() {
        assert!(realignable(PlanType::Race, Revisable::Yes));
        assert!(realignable(PlanType::Base, Revisable::Yes));
        assert!(!realignable(PlanType::PostRace, Revisable::Yes));
        for reason in Revisable::ALL
            .iter()
            .filter(|&&r| r != Revisable::Yes)
        {
            assert!(!realignable(PlanType::Race, *reason));
        }
    }
}