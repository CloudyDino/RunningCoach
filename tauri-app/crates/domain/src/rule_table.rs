//! Rule verdicts and plan findings — RuleTable.kt.

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

use crate::rule::Rule;
use crate::suggestion::Suggestion;

/// One plan-shape rule's verdict on a plan: `finding` is its first suggestion, None when the plan
/// passes it; `name` is the check's name on that plan ([`Rule::check_name`]).
#[derive(Debug, Clone, PartialEq)]
pub struct RuleCheck {
    pub rule: Rule,
    pub finding: Option<Suggestion>,
    pub name: String,
}

/// One finding of a plan-shape `rule` (`RulesEngine.planFindings`): the Monday of the week it is in,
/// None for a finding on the plan as a whole (rule 5's peak and taper).
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct PlanFinding {
    pub rule: Rule,
    pub week_monday: Option<NaiveDate>,
}

impl PlanFinding {
    pub fn new(rule: Rule, week_monday: Option<NaiveDate>) -> Self {
        Self { rule, week_monday }
    }
}

/// What a [`PlanFinding`]'s suggestions say beyond its rule and week: the `workouts` they are about,
/// workout id to date, and the `problems` they name (`RuleDraft.problem`), in the order found; None
/// where the rule's [`Rule::violation`] says it; and their `reasons`, the figures behind them,
/// distinct, in the order found (QA-22).
#[derive(Debug, Clone, PartialEq)]
pub struct FindingDetail {
    pub workouts: BTreeMap<i64, NaiveDate>,
    pub problems: BTreeSet<String>,
    pub reasons: Vec<String>,
}
