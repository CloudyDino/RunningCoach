//! Connected athlete selection and its transition epoch — `AthleteSelection.kt`.

use std::collections::{HashSet, VecDeque};
use std::sync::{Arc, Condvar, Mutex, PoisonError, Weak};

const CHANGE_BUFFER_CAPACITY: usize = 17;

/// One selected-athlete transition, including the epoch that distinguishes A → B → A.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AthleteSelectionChange {
    pub athlete_id: String,
    pub epoch: i64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AthleteSelectionError(String);

impl std::fmt::Display for AthleteSelectionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for AthleteSelectionError {}

#[derive(Default)]
struct SubscriberState {
    changes: VecDeque<AthleteSelectionChange>,
}

struct SelectionState {
    athlete_ids: Vec<String>,
    selected_athlete_id: String,
    epoch: i64,
    latest: AthleteSelectionChange,
    history: VecDeque<AthleteSelectionChange>,
    subscribers: Vec<Weak<SubscriberStateCell>>,
}

struct SubscriberStateCell {
    state: Mutex<SubscriberState>,
    available: Condvar,
}

impl SubscriberStateCell {
    fn push(&self, change: AthleteSelectionChange) {
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        if state.changes.len() == CHANGE_BUFFER_CAPACITY {
            state.changes.pop_front();
        }
        state.changes.push_back(change);
        self.available.notify_all();
    }
}

/// A replay-one transition publisher. Each subscriber has Kotlin's sixteen-event extra buffer;
/// when it is full, old transitions are dropped while the latest epoch is retained.
#[derive(Clone)]
pub struct AthleteSelectionChanges {
    selection: Arc<Mutex<SelectionState>>,
}

impl AthleteSelectionChanges {
    /// Subscribes with the current selection as the replayed event.
    pub fn subscribe(&self) -> AthleteSelectionSubscription {
        let mut selection = self
            .selection
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        let mut subscriber = SubscriberState::default();
        subscriber.changes.push_back(selection.latest.clone());
        let cell = Arc::new(SubscriberStateCell {
            state: Mutex::new(subscriber),
            available: Condvar::new(),
        });
        selection.subscribers.push(Arc::downgrade(&cell));
        AthleteSelectionSubscription { cell }
    }

    /// The most recent selection, including its epoch.
    pub fn latest(&self) -> AthleteSelectionChange {
        self.selection
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .latest
            .clone()
    }

    /// Recent transitions in delivery order, bounded like the flow's buffer.
    pub fn history(&self) -> Vec<AthleteSelectionChange> {
        self.selection
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .history
            .iter()
            .cloned()
            .collect()
    }
}

/// One subscriber's bounded view of selection transitions.
pub struct AthleteSelectionSubscription {
    cell: Arc<SubscriberStateCell>,
}

impl AthleteSelectionSubscription {
    /// Returns the next transition without waiting.
    pub fn try_next(&mut self) -> Option<AthleteSelectionChange> {
        self.cell
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .changes
            .pop_front()
    }

    /// Waits for and returns the next transition.
    pub fn blocking_next(&mut self) -> AthleteSelectionChange {
        let mut state = self
            .cell
            .state
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        loop {
            if let Some(change) = state.changes.pop_front() {
                return change;
            }
            state = self
                .cell
                .available
                .wait(state)
                .unwrap_or_else(PoisonError::into_inner);
        }
    }
}

/// Connected athlete selection and the epoch protecting async reads and writes from A → B → A.
pub struct AthleteSelection {
    owner_id: String,
    state: Arc<Mutex<SelectionState>>,
    changes: AthleteSelectionChanges,
}

impl AthleteSelection {
    /// Creates a selection after validating the owner-first, duplicate-free initial roster.
    pub fn try_new(
        owner_id: &str,
        athlete_ids: Vec<String>,
    ) -> Result<Self, AthleteSelectionError> {
        require_valid_ids(owner_id, &athlete_ids)?;
        let latest = AthleteSelectionChange {
            athlete_id: owner_id.to_string(),
            epoch: 0,
        };
        let mut history = VecDeque::with_capacity(CHANGE_BUFFER_CAPACITY);
        history.push_back(latest.clone());
        let state = Arc::new(Mutex::new(SelectionState {
            athlete_ids,
            selected_athlete_id: owner_id.to_string(),
            epoch: 0,
            latest,
            history,
            subscribers: Vec::new(),
        }));
        let changes = AthleteSelectionChanges {
            selection: Arc::clone(&state),
        };
        Ok(Self {
            owner_id: owner_id.to_string(),
            state,
            changes,
        })
    }

    /// Kotlin constructor semantics: invalid rosters fail immediately.
    pub fn new(owner_id: &str, athlete_ids: Vec<String>) -> Self {
        Self::try_new(owner_id, athlete_ids).unwrap_or_else(|error| panic!("{error}"))
    }

    /// The owner followed by coached athletes, in stored order, with duplicates removed.
    pub fn athlete_ids_from<I, S>(owner_id: &str, coached_ids: I) -> Vec<String>
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let mut seen = HashSet::new();
        let mut ids = Vec::new();
        if seen.insert(owner_id.to_string()) {
            ids.push(owner_id.to_string());
        }
        for id in coached_ids {
            let id = id.as_ref();
            if seen.insert(id.to_string()) {
                ids.push(id.to_string());
            }
        }
        ids
    }

    /// The current owner-first roster.
    pub fn athletes(&self) -> Vec<String> {
        self.state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .athlete_ids
            .clone()
    }

    pub fn athlete_ids(&self) -> Vec<String> {
        self.athletes()
    }

    pub fn selected_athlete_id(&self) -> String {
        self.state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .selected_athlete_id
            .clone()
    }

    pub fn selection_epoch(&self) -> i64 {
        self.state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .epoch
    }

    pub fn selection_changes(&self) -> AthleteSelectionChanges {
        self.changes.clone()
    }

    /// Replaces the coached roster, selecting the owner if the old selection was removed.
    pub fn set_coached<I, S>(&self, coached_ids: I)
    where
        I: IntoIterator<Item = S>,
        S: AsRef<str>,
    {
        let ids = Self::athlete_ids_from(&self.owner_id, coached_ids);
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        state.athlete_ids = ids;
        if !state
            .athlete_ids
            .iter()
            .any(|id| id == &state.selected_athlete_id)
        {
            select_id(&mut state, self.owner_id.clone());
        }
    }

    /// Selects one athlete in the current roster; selecting the current athlete is a no-op.
    pub fn select(&self, athlete_id: &str) -> Result<(), AthleteSelectionError> {
        let mut state = self.state.lock().unwrap_or_else(PoisonError::into_inner);
        if !state.athlete_ids.iter().any(|id| id == athlete_id) {
            return Err(AthleteSelectionError(format!(
                "Unknown athlete id: {athlete_id}"
            )));
        }
        select_id(&mut state, athlete_id.to_string());
        Ok(())
    }

    /// Recent transitions in delivery order.
    pub fn transition_history(&self) -> Vec<AthleteSelectionChange> {
        self.changes.history()
    }
}

fn select_id(state: &mut SelectionState, athlete_id: String) {
    if state.selected_athlete_id == athlete_id {
        return;
    }
    state.epoch = state.epoch.wrapping_add(1);
    state.selected_athlete_id = athlete_id.clone();
    let change = AthleteSelectionChange {
        athlete_id,
        epoch: state.epoch,
    };
    state.latest = change.clone();
    if state.history.len() == CHANGE_BUFFER_CAPACITY {
        state.history.pop_front();
    }
    state.history.push_back(change.clone());
    state
        .subscribers
        .retain(|subscriber| subscriber.strong_count() != 0);
    for subscriber in &state.subscribers {
        if let Some(subscriber) = subscriber.upgrade() {
            subscriber.push(change.clone());
        }
    }
}

fn require_valid_ids(owner_id: &str, athlete_ids: &[String]) -> Result<(), AthleteSelectionError> {
    let unique = athlete_ids.iter().collect::<HashSet<_>>().len();
    if athlete_ids.first().map(String::as_str) != Some(owner_id) || unique != athlete_ids.len() {
        return Err(AthleteSelectionError(format!(
            "athleteIds must start with the owner and repeat no id: {athlete_ids:?}"
        )));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ids(values: &[&str]) -> Vec<String> {
        values.iter().map(|value| (*value).to_string()).collect()
    }

    /// Mirrors `AthleteSelectionTest.selectionEpochDetectsAwayAndBackAndRemovalOfTheSelectedAthlete`.
    #[test]
    fn selection_epoch_detects_away_and_back_and_removal_of_the_selected_athlete() {
        let selection = AthleteSelection::new("owner", ids(&["owner", "runner", "other"]));
        assert_eq!(selection.selection_epoch(), 0);
        selection.select("runner").expect("a known athlete");
        selection.select("owner").expect("a known athlete");
        assert_eq!(selection.selection_epoch(), 2);
        selection.select("owner").expect("a known athlete");
        assert_eq!(selection.selection_epoch(), 2);
        selection.select("runner").expect("a known athlete");
        selection.set_coached(["other", "other", "owner"]);
        assert_eq!(selection.athletes(), ids(&["owner", "other"]));
        assert_eq!(selection.selected_athlete_id(), "owner");
        assert_eq!(selection.selection_epoch(), 4);
        assert!(selection.select("runner").is_err());
    }

    /// Mirrors `AthleteSelectionTest.selectionChangesRetainAQuickAwayAndBackTransition`.
    #[test]
    fn selection_changes_retain_a_quick_away_and_back_transition() {
        let selection = AthleteSelection::new("owner", ids(&["owner", "runner"]));
        let mut subscription = selection.selection_changes().subscribe();
        assert_eq!(subscription.try_next().expect("replay").epoch, 0);

        selection.select("runner").expect("a known athlete");
        selection.select("owner").expect("a known athlete");

        assert_eq!(
            [subscription.try_next(), subscription.try_next()],
            [
                Some(AthleteSelectionChange {
                    athlete_id: "runner".to_string(),
                    epoch: 1,
                }),
                Some(AthleteSelectionChange {
                    athlete_id: "owner".to_string(),
                    epoch: 2,
                }),
            ]
        );
    }

    /// Mirrors `AthleteSelectionTest.sustainedSelectionChangesKeepTheNewestEpochForASlowCollector`.
    #[test]
    fn sustained_selection_changes_keep_the_newest_epoch_for_a_slow_collector() {
        let selection = AthleteSelection::new("owner", ids(&["owner", "runner"]));
        let mut subscription = selection.selection_changes().subscribe();
        subscription.try_next();

        selection.select("runner").expect("a known athlete");
        assert_eq!(subscription.try_next().expect("first transition").epoch, 1);
        for index in 1..24 {
            let athlete_id = if index % 2 == 0 { "runner" } else { "owner" };
            selection.select(athlete_id).expect("a known athlete");
        }

        let mut last = None;
        while let Some(change) = subscription.try_next() {
            last = Some(change);
        }
        let last = last.expect("the retained transitions");
        assert_eq!(last.epoch, 24);
        assert_eq!(last.athlete_id, "owner");
    }

    /// Mirrors `AthleteSelectionTest.invalidInitialAthleteListsAreRejected`.
    #[test]
    fn invalid_initial_athlete_lists_are_rejected() {
        assert!(AthleteSelection::try_new("owner", ids(&["runner"])).is_err());
        assert!(AthleteSelection::try_new("owner", ids(&["owner", "owner"])).is_err());
    }
}
