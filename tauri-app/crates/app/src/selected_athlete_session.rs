//! Selected-athlete session facade and stale-commit primitives.

use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::{MaybeSend, MaybeSync};

use crate::athlete_selection::{AthleteSelectionChanges, AthleteSelectionError};
use crate::write_coordinator::WriteAccess;

#[allow(unused_imports)]
pub use crate::athlete_selection::AthleteSelectionChange;

pub const OTHER_SELECTED_ATHLETE: &str = "This was opened for another athlete; open it again.";

/// An immutable view of the selected athlete and ordered roster.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AthleteSelectionSnapshot {
    pub athlete_ids: Vec<String>,
    pub selected_athlete_id: String,
    pub epoch: i64,
}

/// A write/read result may commit only if this exact selection is still current.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelectionCommitToken {
    pub athlete_id: String,
    pub epoch: i64,
}

pub type SelectionChanges = AthleteSelectionChanges;
pub type SelectionError = AthleteSelectionError;

/// The selected athlete, change stream, and write access captured by a screen.
pub trait SelectedAthleteSession: MaybeSend + MaybeSync {
    fn client(&self) -> &IntervalsClient;
    fn selected_athlete_id(&self) -> String;
    fn selection_epoch(&self) -> i64;
    fn selection_snapshot(&self) -> AthleteSelectionSnapshot;
    fn selection_changes(&self) -> AthleteSelectionChanges;
    fn selection_commit_token(&self) -> SelectionCommitToken;
    fn is_selection_current(&self, token: &SelectionCommitToken) -> bool;
    fn writes(&self) -> &dyn WriteAccess;
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::athlete_selection::AthleteSelection;

    #[test]
    fn a_selection_token_rejects_an_away_and_back_transition() {
        let selection =
            AthleteSelection::new("owner", vec!["owner".to_string(), "runner".to_string()]);
        let before = SelectionCommitToken {
            athlete_id: selection.selected_athlete_id(),
            epoch: selection.selection_epoch(),
        };

        selection.select("runner").unwrap();
        selection.select("owner").unwrap();
        let now = SelectionCommitToken {
            athlete_id: selection.selected_athlete_id(),
            epoch: selection.selection_epoch(),
        };

        assert_ne!(before, now);
        assert_eq!("owner", now.athlete_id);
        assert_eq!(2, now.epoch);
    }
}
