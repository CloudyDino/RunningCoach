//! What accepting a suggestion does — SuggestionAction.kt.

use crate::anchor::AnchorCandidate;
use crate::date_stretch::DateStretch;
use crate::goal_before_layoff::GoalUpdate;
use crate::later_race_note::LaterRaceNote;
use crate::realign_proposal::RealignProposal;
use crate::revision_op::RevisionOp;

/// What accepting a suggestion does; a suggestion without one is advisory. Only a
/// [`SuggestionAction::WorkoutEdit`] depends on the edit encoding and the plan's labels to be
/// writable. Kotlin holds the action as an object; the size difference between variants is accepted
/// rather than boxing.
#[derive(Debug, Clone, PartialEq)]
#[allow(clippy::large_enum_variant)]
pub enum SuggestionAction {
    /// Writes the suggestion's after text to its target workout in intervals.icu.
    WorkoutEdit,
    /// Stores `update` in the analysed plan's record only; no request to intervals.icu (SPEC AC 85).
    StoreGoal { update: GoalUpdate },
    /// After the user confirms, writes the threshold pace `t_pace_sec_per_mi` to the athlete's Run
    /// sport-settings record `settings_id`. It rests on `anchor`, the default anchor at the analysis,
    /// and on the setting `setting_sec_per_mi` then read (None when unset); the write is refused when
    /// either no longer holds (SPEC AC 88, 89, 91).
    WriteThreshold {
        settings_id: i64,
        t_pace_sec_per_mi: f64,
        anchor: AnchorCandidate,
        setting_sec_per_mi: Option<f64>,
        anchor_folder_id: Option<i64>,
    },
    /// Revises the analysed plan around the away `stretch` it was not built around: its workouts from
    /// today, or from tomorrow once today's run is done, with `ops` applied, and `goal`, when set, as
    /// the moved goal (SPEC AC 61–68, 214). On a Race plan whose stretch's return window runs into its
    /// peak or taper, the card carries the `later_race` note, and `realign_offered` when the plan can
    /// be realigned instead (an applied plan built here, AC 77, 133).
    ReviseForAway {
        stretch: DateStretch,
        ops: Vec<RevisionOp>,
        goal: Option<GoalUpdate>,
        later_race: Option<LaterRaceNote>,
        realign_offered: bool,
    },
    /// Writes `proposal`'s realigned plan in place of the analysed one (SPEC AC 133, 146), once it is
    /// acceptable.
    Realign { proposal: RealignProposal },
    /// Writes a loose calendar workout's event in place, without changing a plan.
    CalendarEdit,
    /// A week card writes its individual workout edits together.
    TrimWeek,
}
