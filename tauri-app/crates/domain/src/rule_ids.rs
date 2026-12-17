//! Rule ids a suggestion carries — RuleIds.kt.

/// Rule ids a suggestion carries: `R/AGENTS.md` §6 rules 0–9, the injury-confirm advisory, the threshold
/// advisory, the Away and Limited cards on time away and limited days (SPEC AC 61, 80) and the Realign
/// card (AC 133).
pub struct RuleIds;

impl RuleIds {
    /// The id of §6 rule `n`.
    pub fn rule(n: i32) -> String {
        format!("§6 rule {n}")
    }

    pub const INJURY_CONFIRM: &'static str = "§6 rule 8 confirm";
    pub const THRESHOLD: &'static str = "threshold";
    pub const AWAY: &'static str = "away";
    pub const LIMITED: &'static str = "limited";
    pub const REALIGN: &'static str = "realign";
    pub const HARD_DAYS: &'static str = "hard days";
    pub const PACE: &'static str = "pace";
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rule_ids_format() {
        assert_eq!(RuleIds::rule(0), "§6 rule 0");
        assert_eq!(RuleIds::rule(8), "§6 rule 8");
        assert_eq!(RuleIds::INJURY_CONFIRM, "§6 rule 8 confirm");
        assert_eq!(RuleIds::THRESHOLD, "threshold");
        assert_eq!(RuleIds::HARD_DAYS, "hard days");
    }
}
