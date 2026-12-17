//! What a plan builds toward — PlanType.kt.

/// What a plan builds toward (SPEC §3): a goal race, a base of volume, steady maintenance, or recovery after a
/// race. Each type answers what its plan's skeleton asks of it; every answer is an exhaustive match, so a new type
/// is decided at each one.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PlanType {
    Race,
    Base,
    Maintenance,
    PostRace,
}

impl PlanType {
    /// Whether the plan ends with the taper weeks and a race week (SPEC AC 53, 111, 118, 126).
    pub fn has_race(self) -> bool {
        matches!(self, PlanType::Race)
    }

    /// Build weeks B of a plan of `full_weeks` full weeks: F − 1 − `taper_weeks` for a race plan; every full week
    /// of a Base plan and of a Maintenance plan; none in a Post-race plan.
    pub fn build_weeks(self, full_weeks: i32, taper_weeks: i32) -> i32 {
        match self {
            PlanType::Race => (full_weeks - 1 - taper_weeks).max(0),
            PlanType::Base | PlanType::Maintenance => full_weeks,
            PlanType::PostRace => 0,
        }
    }

    /// Whether the plan's weekly levels rise along the progression rule; a Maintenance plan's hold at the current
    /// volume. A Post-race plan's are only recorded for its intent, its weeks set by V_race.
    pub fn rises(self) -> bool {
        !matches!(self, PlanType::Maintenance)
    }

    /// Whether the plan's weeks hold long runs; a Post-race plan's recovery runs are all easy runs.
    pub fn has_long_runs(self) -> bool {
        !matches!(self, PlanType::PostRace)
    }

    /// Whether the plan takes down weeks; Maintenance and Post-race plans have none.
    pub fn has_down_weeks(self) -> bool {
        matches!(self, PlanType::Race | PlanType::Base)
    }

    /// Whether the plan builds to its ceiling, so a ceiling above the safe-ramp peak gets the safe-build notice.
    pub fn builds_to_ceiling(self) -> bool {
        matches!(self, PlanType::Race | PlanType::Base)
    }

    /// The most quality sessions a week of the plan holds, given the method's `method_most`.
    pub fn sessions_per_week(self, method_most: i32) -> i32 {
        match self {
            PlanType::Race | PlanType::Maintenance => method_most,
            PlanType::Base => method_most.min(1),
            PlanType::PostRace => 0,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn build_weeks_matches_kotlin() {
        // Race: F - 1 - taper, never negative.
        assert_eq!(PlanType::Race.build_weeks(20, 2), 17);
        assert_eq!(PlanType::Race.build_weeks(3, 5), 0);
        assert_eq!(PlanType::Base.build_weeks(10, 0), 10);
        assert_eq!(PlanType::Maintenance.build_weeks(16, 0), 16);
        assert_eq!(PlanType::PostRace.build_weeks(10, 0), 0);
    }

    #[test]
    fn type_answers_match_kotlin() {
        assert!(PlanType::Race.has_race());
        assert!(!PlanType::Base.has_race());
        assert!(!PlanType::Maintenance.has_race());
        assert!(!PlanType::PostRace.has_race());

        assert!(PlanType::Race.rises());
        assert!(PlanType::Base.rises());
        assert!(!PlanType::Maintenance.rises());
        assert!(PlanType::PostRace.rises());

        assert!(PlanType::Race.has_long_runs());
        assert!(PlanType::Base.has_long_runs());
        assert!(PlanType::Maintenance.has_long_runs());
        assert!(!PlanType::PostRace.has_long_runs());

        assert!(PlanType::Race.has_down_weeks());
        assert!(PlanType::Base.has_down_weeks());
        assert!(!PlanType::Maintenance.has_down_weeks());
        assert!(!PlanType::PostRace.has_down_weeks());

        assert!(PlanType::Race.builds_to_ceiling());
        assert!(PlanType::Base.builds_to_ceiling());
        assert!(!PlanType::Maintenance.builds_to_ceiling());
        assert!(!PlanType::PostRace.builds_to_ceiling());

        assert_eq!(PlanType::Race.sessions_per_week(2), 2);
        assert_eq!(PlanType::Maintenance.sessions_per_week(3), 3);
        assert_eq!(PlanType::Base.sessions_per_week(2), 1);
        assert_eq!(PlanType::Base.sessions_per_week(0), 0);
        assert_eq!(PlanType::PostRace.sessions_per_week(3), 0);
    }
}
