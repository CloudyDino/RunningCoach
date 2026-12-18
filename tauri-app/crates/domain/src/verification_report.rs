//! A check's outcome and the verifier's check names — VerificationReport.kt.

/// A check's outcome; INFO reports a rule-check difference on an external plan that is not held to the app's
/// rules.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum CheckStatus {
    Pass,
    Fail,
    Skipped,
    Info,
}

/// One verification check's outcome; `detail` is never empty and says why when Fail, Skipped or Info.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct CheckResult {
    pub name: String,
    pub status: CheckStatus,
    pub detail: String,
}

impl CheckResult {
    /// `self` with `status` replaced, as Kotlin's `copy(status = …)`.
    pub fn with_status(&self, status: CheckStatus) -> CheckResult {
        CheckResult {
            name: self.name.clone(),
            status,
            detail: self.detail.clone(),
        }
    }

    /// `self` with `detail` replaced, as Kotlin's `copy(detail = …)`.
    pub fn with_detail(&self, detail: impl Into<String>) -> CheckResult {
        CheckResult {
            name: self.name.clone(),
            status: self.status,
            detail: detail.into(),
        }
    }

    /// `self` with both `status` and `detail` replaced.
    pub fn with_status_and_detail(
        &self,
        status: CheckStatus,
        detail: impl Into<String>,
    ) -> CheckResult {
        CheckResult {
            name: self.name.clone(),
            status,
            detail: detail.into(),
        }
    }
}

/// Every check in [`CheckNames`] order; `passed` when none Fail, INFO included (AC 13).
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct VerificationReport {
    pub checks: Vec<CheckResult>,
}

impl VerificationReport {
    pub fn new(checks: Vec<CheckResult>) -> VerificationReport {
        VerificationReport { checks }
    }

    pub fn passed(&self) -> bool {
        !self.checks.iter().any(|c| c.status == CheckStatus::Fail)
    }

    pub fn failing(&self) -> Vec<CheckResult> {
        self.checks
            .iter()
            .filter(|c| c.status == CheckStatus::Fail)
            .cloned()
            .collect()
    }
}

/// The verifier's check names, in report order (AC 13).
pub struct CheckNames;

impl CheckNames {
    pub const WORKOUT_COUNT: &'static str = "workout-count";
    pub const START_ALIGNMENT: &'static str = "start-alignment";
    pub const ID_ORDER: &'static str = "id-order";
    pub const TITLE: &'static str = "title";
    pub const DURATION: &'static str = "duration";
    pub const PACE_TARGET: &'static str = "pace-target";
    pub const LONG_RUN: &'static str = "long-run";
    pub const RUN_SPIKES: &'static str = "run-spikes";
    pub const RACE_DATE: &'static str = "race-date";
    pub const CALENDAR: &'static str = "calendar";

    // A move's read-back (move SPEC AC 98-100, 103).
    pub const MOVE_WORKOUT: &'static str = "move-workout";
    pub const MOVE_EVENT: &'static str = "move-event";
    pub const EVENT_LINK: &'static str = "event-link";
    pub const DUPLICATE_EVENT: &'static str = "duplicate-event";

    // One per deviation the plan record stores (move SPEC AC 118).
    pub const ACCEPTED_DEVIATION: &'static str = "accepted-deviation";

    // A workout deletion's read-back (availability SPEC AC 104).
    pub const EVENT_REMOVED: &'static str = "delete-event";
    pub const WORKOUT_REMOVED: &'static str = "delete-workout";
}
