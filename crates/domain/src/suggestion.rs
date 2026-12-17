//! One coaching suggestion — Suggestion.kt.

use chrono::NaiveDate;

use crate::hard_days::WorkoutKind;
use crate::rule::ProposedChange;
use crate::suggestion_action::SuggestionAction;
use crate::suggestion_diff::{diff_lines, DiffLine, PlanDiffLine, WorkoutSnapshot};
use crate::threshold_basis::ThresholdBasis;
use crate::week_edit::WeekEdit;
use crate::workout_model::VolumeUnit;

/// One coaching suggestion. A targeted suggestion names `target_workout_id` and shows
/// `before`/`after`; an untargeted one states `current_value`/`proposed_value`. `action` is what
/// accepting it does, None when there is nothing to accept, and only a `writable` suggestion can be
/// accepted (a workout edit that cannot be written is advisory). Suggestions sharing a `group_id`
/// come from one rule action spanning several workouts. `threshold` is what a threshold card rests on,
/// shown on the card. `target_kind` is the target's classified kind, else the kind of the workout an
/// advisory is about, None without either. With a proposed workout, `after_volume` is its running
/// outside repeat blocks, the figure its derived title leads with, in `volume_unit`, the analysed plan
/// method's, measured as the plan's own rules measure it, walks counted when `walks_counted` (COR-1);
/// `change` is the edit it makes. All three are None without one. `problem` is the specific limit the
/// suggestion breaks, when its rule has one. `plan_diff` lists each workout a plan revision changes and
/// `notes` what else the card says, such as its goal line (SPEC AC 62, 214). `advisory_reason` says why
/// an advisory card cannot be accepted when the rule's usual notice does not (an Away card on a plan
/// RunningCoach does not revise, SPEC AC 61, 75). `calendar_workout` marks a suggestion about the
/// athlete's calendar workouts that are not part of a plan, whose target is a calendar event (DOMAIN
/// "Calendar workouts"). `title` is the card's own title, when it has one, and `week_edits` the
/// workouts a [`SuggestionAction::TrimWeek`] card changes.
#[derive(Debug, Clone, PartialEq)]
pub struct Suggestion {
    pub rule_id: String,
    pub reason: String,
    pub citation: String,
    pub target_workout_id: Option<i64>,
    pub target_date: Option<NaiveDate>,
    pub group_id: Option<String>,
    pub writable: bool,
    pub before: Option<WorkoutSnapshot>,
    pub after: Option<WorkoutSnapshot>,
    pub current_value: Option<String>,
    pub proposed_value: Option<String>,
    pub fingerprint: String,
    pub action: Option<SuggestionAction>,
    pub threshold: Option<ThresholdBasis>,
    pub target_kind: Option<WorkoutKind>,
    pub after_volume: Option<f64>,
    pub volume_unit: Option<VolumeUnit>,
    pub change: Option<ProposedChange>,
    pub plan_diff: Vec<PlanDiffLine>,
    pub notes: Vec<String>,
    pub advisory_reason: Option<String>,
    pub walks_counted: bool,
    pub problem: Option<String>,
    pub calendar_workout: bool,
    pub title: Option<String>,
    pub week_edits: Vec<WeekEdit>,
    /// The workout and day the finding is about: its target's, or for an advisory with none its
    /// subject's, which `target_workout_id` and `target_date` leave out. A move or deletion of a
    /// calendar workout compares findings by them (`LooseEdits.newFindings`).
    pub subject_workout_id: Option<i64>,
    pub subject_date: Option<NaiveDate>,
    /// What a check that quotes this finding says of it, when its `reason` also describes its
    /// changes: rule 1's week card.
    pub finding_text: Option<String>,
}

impl Suggestion {
    /// A new suggestion; the twelve required fields are positional, the rest default. Set them with
    /// struct update, as the Kotlin named arguments do.
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        rule_id: &str,
        reason: &str,
        citation: &str,
        target_workout_id: Option<i64>,
        target_date: Option<NaiveDate>,
        group_id: Option<&str>,
        writable: bool,
        before: Option<WorkoutSnapshot>,
        after: Option<WorkoutSnapshot>,
        current_value: Option<&str>,
        proposed_value: Option<&str>,
        fingerprint: &str,
    ) -> Suggestion {
        Suggestion {
            rule_id: rule_id.to_string(),
            reason: reason.to_string(),
            citation: citation.to_string(),
            target_workout_id,
            target_date,
            group_id: group_id.map(str::to_string),
            writable,
            before,
            after,
            current_value: current_value.map(str::to_string),
            proposed_value: proposed_value.map(str::to_string),
            fingerprint: fingerprint.to_string(),
            action: None,
            threshold: None,
            target_kind: None,
            after_volume: None,
            volume_unit: None,
            change: None,
            plan_diff: Vec::new(),
            notes: Vec::new(),
            advisory_reason: None,
            walks_counted: false,
            problem: None,
            calendar_workout: false,
            title: None,
            week_edits: Vec::new(),
            subject_workout_id: None,
            subject_date: None,
            finding_text: None,
        }
    }

    /// Line diff of title plus workout text as shown ([`WorkoutSnapshot::shown`]), before against
    /// after; empty without both (AC 64).
    pub fn diff(&self) -> Vec<DiffLine> {
        let Some(from) = &self.before else {
            return Vec::new();
        };
        let Some(to) = &self.after else {
            return Vec::new();
        };
        diff_lines(&from.shown, &to.shown)
    }
}
