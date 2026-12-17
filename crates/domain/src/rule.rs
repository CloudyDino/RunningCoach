//! What a rule proposes and every rule a suggestion can come from — Rule.kt.

use crate::plan_intent::PlanIntent;
use crate::plan_type::PlanType;
use crate::rule_ids::RuleIds;
use crate::time_format::count_of;
use crate::training_method::MethodId;

/// What a rule proposes for its target workout; a suggestion's title names it with a verb
/// (SPEC AC 117).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum ProposedChange {
    /// Shorten an easy run as one of a week's cut runs, to a volume.
    Trim,
    /// Shorten a run, to a volume.
    Shorten,
    /// Make a run easier, to a volume.
    Ease,
    /// Make a quality session lighter, to the session the after workout names.
    EaseSession,
    /// Run a session at T pace instead.
    RunAtT,
    /// Run a session as easy running instead.
    RunEasy,
    /// Drop a run's hill sprints.
    DropHills,
    /// Run a workout at the athlete's current paces.
    Repace,
}

/// The notice on an advisory workout edit: where its change can be made instead (SU-6).
pub const WORKOUT_ADVISORY_NOTICE: &str =
    "Advisory only: RunningCoach will not write this change; make it in intervals.icu to apply it.";

/// Rule 5's check name around its peak: before the taper, or how many weeks out (Rule::check_name).
const PEAK_START: &str = "Volume peaks";
const PEAK_END: &str = ", then falls every week";

/// Every rule a suggestion can come from, in display order (AC 29), with what each one means to the
/// screens. A new rule, or a method or plan type a rule holds for, is one entry here.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Rule {
    InjuryConfirm,
    R8,
    R0,
    Away,
    Limited,
    Realign,
    R1,
    R9,
    R2,
    R3,
    R4,
    R5,
    R6,
    R7,
    HardDays,
    Pace,
    Threshold,
}

impl Rule {
    /// Every rule in declaration order (Kotlin's `entries`).
    pub const ALL: &'static [Rule] = &[
        Rule::InjuryConfirm,
        Rule::R8,
        Rule::R0,
        Rule::Away,
        Rule::Limited,
        Rule::Realign,
        Rule::R1,
        Rule::R9,
        Rule::R2,
        Rule::R3,
        Rule::R4,
        Rule::R5,
        Rule::R6,
        Rule::R7,
        Rule::HardDays,
        Rule::Pace,
        Rule::Threshold,
    ];

    /// The rule's id. The `§6 rule N` strings match `RuleIds::rule(N)`.
    pub fn id(&self) -> &'static str {
        match self {
            Rule::InjuryConfirm => RuleIds::INJURY_CONFIRM,
            Rule::R8 => "§6 rule 8",
            Rule::R0 => "§6 rule 0",
            Rule::Away => RuleIds::AWAY,
            Rule::Limited => RuleIds::LIMITED,
            Rule::Realign => RuleIds::REALIGN,
            Rule::R1 => "§6 rule 1",
            Rule::R9 => "§6 rule 9",
            Rule::R2 => "§6 rule 2",
            Rule::R3 => "§6 rule 3",
            Rule::R4 => "§6 rule 4",
            Rule::R5 => "§6 rule 5",
            Rule::R6 => "§6 rule 6",
            Rule::R7 => "§6 rule 7",
            Rule::HardDays => RuleIds::HARD_DAYS,
            Rule::Pace => RuleIds::PACE,
            Rule::Threshold => RuleIds::THRESHOLD,
        }
    }

    /// The rule's category tag (SPEC AC 120).
    pub fn category(&self) -> &'static str {
        match self {
            Rule::InjuryConfirm | Rule::R8 | Rule::R7 => "Injury",
            Rule::R0 => "Layoff",
            Rule::Away => "Away",
            Rule::Limited => "Limited",
            Rule::Realign => "Realign",
            Rule::R1 | Rule::R9 | Rule::R5 => "Volume",
            Rule::R2 => "Long run",
            Rule::R3 | Rule::R4 | Rule::R6 | Rule::HardDays => "Quality",
            Rule::Pace => "Pace",
            Rule::Threshold => "Threshold",
        }
    }

    /// The change its targeted suggestions propose unless the rule names another on the draft.
    pub fn change(&self) -> Option<ProposedChange> {
        match self {
            Rule::InjuryConfirm | Rule::Away | Rule::Realign | Rule::R5 | Rule::Threshold => None,
            Rule::R8 | Rule::R9 | Rule::R2 => Some(ProposedChange::Shorten),
            Rule::R0 | Rule::Limited => Some(ProposedChange::Ease),
            Rule::R1 => Some(ProposedChange::Trim),
            Rule::R3 => Some(ProposedChange::EaseSession),
            Rule::R4 => Some(ProposedChange::RunAtT),
            Rule::R6 | Rule::HardDays => Some(ProposedChange::RunEasy),
            Rule::R7 => Some(ProposedChange::DropHills),
            Rule::Pace => Some(ProposedChange::Repace),
        }
    }

    /// The plan-preview check it answers for when it judges a plan's own shape (SPEC AC 115).
    pub fn check_name(&self) -> Option<&'static str> {
        match self {
            Rule::R1 => Some("Weekly volume within the ceiling and the safe build rate"),
            Rule::R9 => Some("No run spikes over 1.3× the past 30 days' longest"),
            Rule::R2 => Some("Long run within its share of each week"),
            Rule::R3 => Some("Quality sessions within their zone caps"),
            Rule::R4 => Some("No interval work in the three weeks before race week"),
            Rule::R5 => Some("Volume peaks before the taper, then falls every week"),
            Rule::R6 => Some("No more quality sessions than the week allows"),
            _ => None,
        }
    }

    /// The methods it holds for; a rule that does not would pass them by having nothing to judge.
    pub fn methods(&self) -> &'static [MethodId] {
        match self {
            Rule::R4 | Rule::R5 => &[MethodId::Daniels],
            _ => &[MethodId::Daniels, MethodId::Singles],
        }
    }

    /// The plan types whose checks show it.
    pub fn plan_types(&self) -> &'static [PlanType] {
        match self {
            Rule::R4 | Rule::R5 => &[PlanType::Race],
            _ => &[
                PlanType::Race,
                PlanType::Base,
                PlanType::Maintenance,
                PlanType::PostRace,
            ],
        }
    }

    /// The notice on its advisory cards.
    pub fn advisory_notice(&self) -> &'static str {
        match self {
            Rule::Threshold => {
                "Advisory only: change the fitness anchor on the Plan page to apply it."
            }
            _ => WORKOUT_ADVISORY_NOTICE,
        }
    }

    /// The label a card's meta line names it by; most are its id.
    pub fn label(&self) -> &'static str {
        match self {
            Rule::Away => "Away period",
            Rule::Limited => "Limited day",
            Rule::Realign => "Realign",
            Rule::HardDays => "Back-to-back hard days",
            Rule::Pace => "Pace for current fitness",
            Rule::Threshold => "Threshold setting",
            _ => self.id(),
        }
    }

    /// The problem a warning names when a plan fails that check; the check name says what passes.
    pub fn violation(&self) -> Option<&'static str> {
        match self {
            Rule::R1 => Some("Weekly volume above its limits"),
            Rule::R9 => Some("Run over 1.3× the past 30 days' longest"),
            Rule::R2 => Some("Long run over its share of the week"),
            Rule::R3 => Some("Quality sessions over their zone caps"),
            Rule::R4 => Some("Interval work in the three weeks before race week"),
            Rule::R5 => Some("Volume does not peak before the taper, then fall"),
            Rule::R6 => Some("More quality sessions than the week allows"),
            _ => None,
        }
    }

    /// Whether this rule holds for plans of `method`.
    pub fn applies_to(&self, method: MethodId) -> bool {
        self.methods().contains(&method)
    }

    /// The name of this rule's check on a plan of `intent`: rule 5's says how many weeks before race
    /// week the plan's taper puts its peak.
    pub fn check_name_for(&self, intent: &PlanIntent) -> Option<String> {
        match self {
            Rule::R5 => Some(format!(
                "{PEAK_START} {} out{PEAK_END}",
                count_of(intent.peak_weeks_before_race() as i64, "week")
            )),
            _ => self.check_name().map(str::to_string),
        }
    }

    /// The problem a plan of `intent` failing this rule's check has, as `check_name_for` names the
    /// check.
    pub fn violation_for(&self, intent: &PlanIntent) -> Option<String> {
        match self {
            Rule::R5 => Some(format!(
                "Volume does not peak {} out, then fall",
                count_of(intent.peak_weeks_before_race() as i64, "week")
            )),
            _ => self.violation().map(str::to_string),
        }
    }

    /// Whether a plan of `method` and `type` is checked by this rule: it has a check name and holds
    /// for both.
    pub fn checks(&self, method: MethodId, plan_type: PlanType) -> bool {
        self.check_name().is_some()
            && self.applies_to(method)
            && self.plan_types().contains(&plan_type)
    }

    /// The rule with `id`.
    pub fn of(id: &str) -> Option<Rule> {
        Self::ALL.iter().copied().find(|rule| rule.id() == id)
    }

    /// Whether a stored violation `label` is rule 5's check, under any taper's name.
    pub fn names_peak_check(label: &str) -> bool {
        label.starts_with(PEAK_START) && label.ends_with(PEAK_END)
    }

    /// The problem a stored violation `label` names (user feedback 2026-12-05): a rule's check name
    /// as that rule's violation, rule 5's for its own taper as violation of that intent words it, so
    /// a receipt reads as the move preview's tag did (QA-22); any other label, a move's own check,
    /// already names one and is kept.
    pub fn problem_of(label: &str) -> String {
        // Rule 5's label names its taper ("… 1 week out …"), and its problem keeps it, as the
        // preview's tag did (QA-22).
        if Self::names_peak_check(label) {
            let middle = label
                .strip_prefix(PEAK_START)
                .and_then(|s| s.strip_suffix(PEAK_END))
                .unwrap_or(label);
            return format!("Volume does not peak{middle}, then fall");
        }
        Self::ALL
            .iter()
            .find(|rule| rule.check_name() == Some(label))
            .and_then(|rule| rule.violation())
            .unwrap_or(label)
            .to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors `RuleTest.kt`.
    #[test]
    fn peak_checks_retain_the_plan_taper_in_names_and_problems() {
        let intent = PlanIntent {
            taper_weeks: Some(2),
            ..PlanIntent::NONE
        };
        let label = "Volume peaks 3 weeks out, then falls every week";
        assert_eq!(
            Some(label.to_string()),
            Rule::R5.check_name_for(&intent)
        );
        assert!(Rule::names_peak_check(label));
        assert_eq!(
            "Volume does not peak 3 weeks out, then fall",
            Rule::problem_of(label)
        );
        assert!(!Rule::names_peak_check("Volume peaks unusually"));
    }

    #[test]
    fn method_and_plan_type_restrict_rule_checks() {
        assert!(Rule::R4.checks(MethodId::Daniels, PlanType::Race));
        assert!(!Rule::R4.checks(MethodId::Singles, PlanType::Race));
        assert!(!Rule::R4.checks(MethodId::Daniels, PlanType::Base));
        assert_eq!(Some(Rule::R4), Rule::of(Rule::R4.id()));
    }
}