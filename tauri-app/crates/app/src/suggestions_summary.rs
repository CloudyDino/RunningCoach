//! Shared Suggestions summary publication.
//!
//! This state machine deliberately owns no executor: a caller begins a read, drops into an
//! await, and submits the result with the returned token.  Consequently a mutex is never held
//! while I/O is running, and the same publisher works with native and Wasm runtimes.

use std::collections::{BTreeMap, BTreeSet};
use std::sync::{Arc, Mutex, MutexGuard};

use runningcoach_data::maybe_send::SharedFn;
use runningcoach_domain::rule::Rule;
use runningcoach_domain::suggestion::Suggestion;
use runningcoach_domain::suggestion_action::SuggestionAction;
use serde::Serialize;

pub const SUMMARY_ROWS: usize = 3;

/// The immutable account and selection identity of one summary operation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SuggestionsSummaryScope {
    pub connection_generation: u64,
    pub athlete_id: String,
    pub selection_epoch: i64,
}

impl SuggestionsSummaryScope {
    pub fn new(
        connection_generation: u64,
        athlete_id: impl Into<String>,
        selection_epoch: i64,
    ) -> Self {
        Self {
            connection_generation,
            athlete_id: athlete_id.into(),
            selection_epoch,
        }
    }
}

/// A completed analysis in the shape the shared summary needs.
#[derive(Debug, Clone, PartialEq)]
pub struct CompletedSuggestions {
    pub suggestions: Vec<Suggestion>,
    pub folder_id: Option<i64>,
    pub calendar_upcoming: Option<usize>,
    pub calendar_unreadable: usize,
}

impl CompletedSuggestions {
    pub fn new(suggestions: Vec<Suggestion>) -> Self {
        Self {
            suggestions,
            folder_id: None,
            calendar_upcoming: None,
            calendar_unreadable: 0,
        }
    }
}

/// One displayed Dashboard/card row.  The title and detail are kept independent of the badge.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SuggestionsSummaryRow {
    pub title: String,
    pub detail: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SuggestionsSummaryCard {
    pub rows: Vec<SuggestionsSummaryRow>,
    pub actionable_count: usize,
    pub error: Option<String>,
    pub loading: bool,
    #[serde(skip)]
    pub completed: Option<CompletedSuggestions>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct SuggestionsSummaryState {
    pub athlete_id: Option<String>,
    pub card: SuggestionsSummaryCard,
}

/// Snapshot consumed by the roster and Dashboard subscribers.
#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SuggestionsSummarySnapshot {
    pub revision: u64,
    pub state: SuggestionsSummaryState,
    /// Only athletes whose first analysis has successfully completed are present.  An absent
    /// athlete and an explicitly successful zero both read as zero through `writable_count`.
    pub pending_writable: BTreeMap<String, usize>,
}

impl SuggestionsSummarySnapshot {
    pub fn writable_count(&self, athlete_id: &str) -> usize {
        self.pending_writable.get(athlete_id).copied().unwrap_or(0)
    }

    pub fn has_completed_analysis(&self, athlete_id: &str) -> bool {
        self.pending_writable.contains_key(athlete_id)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SuggestionsLoadToken {
    scope: SuggestionsSummaryScopeToken,
    generation: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct SuggestionsSummaryScopeToken {
    connection_generation: u64,
    selection_epoch: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SuggestionsPageToken {
    scope: SuggestionsSummaryScopeToken,
    generation: u64,
}

impl SuggestionsLoadToken {
    pub fn generation(&self) -> u64 {
        self.generation
    }
}

impl SuggestionsPageToken {
    pub fn generation(&self) -> u64 {
        self.generation
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SuggestionsPublishError {
    StaleConnection,
    StaleAthlete,
    StaleSelectionEpoch,
    StaleLoadGeneration,
    StalePageGeneration,
}

pub type SuggestionsSummaryListener = Arc<SharedFn<(), ()>>;

#[derive(Default)]
struct PublisherState {
    connection_generation: Option<u64>,
    selected: Option<SuggestionsSummaryScope>,
    load_generation: u64,
    page_generation: u64,
    latest_page_by_epoch: BTreeMap<(u64, String, i64), u64>,
    state: SuggestionsSummaryState,
    pending_writable: BTreeMap<String, usize>,
    completed_by_athlete: BTreeMap<String, CompletedSuggestions>,
    revision: u64,
}

/// One connection's shared summary publisher.
///
/// Callers receive opaque load/page tokens.  Every completion checks the token before publishing,
/// so A → B → A and out-of-order completions cannot overwrite a newer selection or generation.
pub struct SuggestionsSummaryPublisher {
    data: Mutex<PublisherState>,
    listeners: Mutex<Vec<SuggestionsSummaryListener>>,
}

impl Default for SuggestionsSummaryPublisher {
    fn default() -> Self {
        Self::new()
    }
}

impl SuggestionsSummaryPublisher {
    pub fn new() -> Self {
        Self {
            data: Mutex::new(PublisherState::default()),
            listeners: Mutex::new(Vec::new()),
        }
    }

    pub fn snapshot(&self) -> SuggestionsSummarySnapshot {
        snapshot(lock(&self.data))
    }

    /// Subscribes and immediately supplies a replay of the current snapshot.
    pub fn subscribe<F>(&self, listener: F)
    where
        F: Fn()
            + runningcoach_data::maybe_send::MaybeSend
            + runningcoach_data::maybe_send::MaybeSync
            + 'static,
    {
        let listener: SuggestionsSummaryListener = Arc::new(move |()| listener());
        lock(&self.listeners).push(Arc::clone(&listener));
        listener(());
    }

    /// Starts a GET-only load for exactly `scope`.  The caller must not publish the returned
    /// token if the future is cancelled; doing so is harmless because a later operation makes it
    /// stale.
    pub fn begin_load(&self, scope: SuggestionsSummaryScope) -> SuggestionsLoadToken {
        let token = {
            let mut data = lock(&self.data);
            self.activate_scope(&mut data, &scope);
            data.load_generation = data.load_generation.wrapping_add(1);
            data.page_generation = data.page_generation.wrapping_add(1);
            data.state = loading_state(&data, scope.athlete_id.clone());
            data.revision = data.revision.wrapping_add(1);
            SuggestionsLoadToken {
                scope: scope_token(&scope),
                generation: data.load_generation,
            }
        };
        self.notify();
        token
    }

    pub fn complete_load(
        &self,
        scope: SuggestionsSummaryScope,
        token: SuggestionsLoadToken,
        result: Result<CompletedSuggestions, String>,
    ) -> Result<SuggestionsSummarySnapshot, SuggestionsPublishError> {
        let mut data = lock(&self.data);
        validate_scope(&data, &scope, token.scope)?;
        if data.load_generation != token.generation {
            return Err(SuggestionsPublishError::StaleLoadGeneration);
        }
        publish_result(&mut data, scope, result);
        let out = snapshot_with_lock(&data);
        drop(data);
        self.notify();
        Ok(out)
    }

    /// Starts a Suggestions-page analysis.  Like `begin_load`, this immediately retains a last
    /// completed card while showing loading and supersedes any older GET result.
    pub fn begin_page(&self, scope: SuggestionsSummaryScope) -> SuggestionsPageToken {
        let token = {
            let mut data = lock(&self.data);
            self.activate_scope(&mut data, &scope);
            data.load_generation = data.load_generation.wrapping_add(1);
            data.page_generation = data.page_generation.wrapping_add(1);
            data.state = loading_state(&data, scope.athlete_id.clone());
            data.revision = data.revision.wrapping_add(1);
            SuggestionsPageToken {
                scope: scope_token(&scope),
                generation: data.page_generation,
            }
        };
        self.notify();
        token
    }

    pub fn complete_page(
        &self,
        scope: SuggestionsSummaryScope,
        token: SuggestionsPageToken,
        result: Result<CompletedSuggestions, String>,
    ) -> Result<SuggestionsSummarySnapshot, SuggestionsPublishError> {
        let mut data = lock(&self.data);
        validate_scope(&data, &scope, token.scope)?;
        if data.page_generation != token.generation {
            return Err(SuggestionsPublishError::StalePageGeneration);
        }
        accept_page_generation(&mut data, &scope, token.generation)?;
        publish_result(&mut data, scope, result);
        let out = snapshot_with_lock(&data);
        drop(data);
        self.notify();
        Ok(out)
    }

    /// Accepts a newer completed page analysis that is already sequenced by the page owner.
    /// This is useful when 06 does not own the page's load lifecycle but can provide its
    /// monotonically increasing generation.
    pub fn submit_page(
        &self,
        scope: SuggestionsSummaryScope,
        page_generation: u64,
        result: Result<CompletedSuggestions, String>,
    ) -> Result<SuggestionsSummarySnapshot, SuggestionsPublishError> {
        let mut data = lock(&self.data);
        activate_page_scope(&mut data, &scope)?;
        validate_selected_scope(&data, &scope)?;
        accept_page_generation(&mut data, &scope, page_generation)?;
        data.load_generation = data.load_generation.wrapping_add(1);
        data.page_generation = data.page_generation.max(page_generation);
        publish_result(&mut data, scope, result);
        let out = snapshot_with_lock(&data);
        drop(data);
        self.notify();
        Ok(out)
    }

    /// Marks a page's error while retaining a completed analysis and its last actionable count.
    pub fn follow_page(
        &self,
        scope: SuggestionsSummaryScope,
        page_generation: u64,
        completed: Option<CompletedSuggestions>,
        error: Option<String>,
    ) -> Result<SuggestionsSummarySnapshot, SuggestionsPublishError> {
        match completed {
            Some(completed) if error.is_none() => {
                self.submit_page(scope, page_generation, Ok(completed))
            }
            Some(completed) => self.publish_page_with_error(
                scope,
                page_generation,
                completed,
                error.expect("checked above"),
            ),
            None => self.submit_page(
                scope,
                page_generation,
                Err(error.unwrap_or_else(|| {
                    "The Suggestions page failed without a completed analysis.".to_string()
                })),
            ),
        }
    }

    /// A Suggestions-page result with an error is displayed, but does not alter the last
    /// successful writable count.
    pub fn publish_page_with_error(
        &self,
        scope: SuggestionsSummaryScope,
        page_generation: u64,
        completed: CompletedSuggestions,
        error: String,
    ) -> Result<SuggestionsSummarySnapshot, SuggestionsPublishError> {
        let mut data = lock(&self.data);
        activate_page_scope(&mut data, &scope)?;
        validate_selected_scope(&data, &scope)?;
        accept_page_generation(&mut data, &scope, page_generation)?;
        data.load_generation = data.load_generation.wrapping_add(1);
        data.page_generation = data.page_generation.max(page_generation);
        data.completed_by_athlete
            .insert(scope.athlete_id.clone(), completed.clone());
        data.state = state_from_completed(scope.athlete_id, completed);
        data.state.card.error = Some(error);
        data.revision = data.revision.wrapping_add(1);
        let out = snapshot_with_lock(&data);
        drop(data);
        self.notify();
        Ok(out)
    }

    /// Forgets completed counts for athletes no longer in the connected roster.  A selected
    /// athlete retained by the caller remains visible.
    pub fn keep_athletes(&self, athlete_ids: &[String]) {
        let keep: BTreeSet<&str> = athlete_ids.iter().map(String::as_str).collect();
        let mut data = lock(&self.data);
        data.pending_writable
            .retain(|athlete, _| keep.contains(athlete.as_str()));
        data.completed_by_athlete
            .retain(|athlete, _| keep.contains(athlete.as_str()));
        data.latest_page_by_epoch
            .retain(|(_, athlete, _), _| keep.contains(athlete.as_str()));
        if data
            .state
            .athlete_id
            .as_deref()
            .is_some_and(|athlete| !keep.contains(athlete))
        {
            data.state = SuggestionsSummaryState::default();
            data.selected = None;
            data.load_generation = data.load_generation.wrapping_add(1);
        }
        data.revision = data.revision.wrapping_add(1);
        drop(data);
        self.notify();
    }

    fn activate_scope(&self, data: &mut PublisherState, scope: &SuggestionsSummaryScope) {
        if data.connection_generation != Some(scope.connection_generation) {
            data.connection_generation = Some(scope.connection_generation);
            data.pending_writable.clear();
            data.completed_by_athlete.clear();
            data.latest_page_by_epoch.clear();
            data.load_generation = 0;
            data.page_generation = 0;
        }
        data.selected = Some(scope.clone());
    }

    fn notify(&self) {
        let listeners = lock(&self.listeners).clone();
        for listener in listeners {
            listener(());
        }
    }
}

/// Builds at most three triage rows, with one optional trailing information row.
pub fn suggestion_summary(suggestions: &[Suggestion], limit: usize) -> Vec<SuggestionsSummaryRow> {
    let mut kinds: BTreeMap<String, Vec<&Suggestion>> = BTreeMap::new();
    let mut kind_order = Vec::new();
    let mut information = 0;
    for suggestion in suggestions {
        if !suggestion.writable {
            information += 1;
            continue;
        }
        let kind = kind_of(suggestion);
        if !kinds.contains_key(&kind) {
            kind_order.push(kind.clone());
        }
        kinds.entry(kind).or_default().push(suggestion);
    }

    let priority = |kind: &str| match kind {
        "Realign" => 0,
        "Away" => 1,
        "Volume" => 2,
        _ => 3,
    };
    kind_order.sort_by_key(|kind| priority(kind));

    let mut rows: Vec<_> = kind_order
        .into_iter()
        .filter_map(|kind| kinds.get(&kind).map(|group| summary_row(&kind, group)))
        .collect();
    if information > 0 {
        rows.push(SuggestionsSummaryRow {
            title: "For information".to_string(),
            detail: format!(
                "{} RunningCoach won't write",
                count_of(information, "suggestion")
            ),
        });
    }
    rows.truncate(limit.min(SUMMARY_ROWS));
    rows
}

pub fn actionable_count(suggestions: &[Suggestion]) -> usize {
    suggestions
        .iter()
        .filter(|suggestion| suggestion.writable)
        .count()
}

fn summary_row(kind: &str, group: &[&Suggestion]) -> SuggestionsSummaryRow {
    let first = group[0];
    let title = match kind {
        "Realign" => "Realign the plan".to_string(),
        "Away" => count_of(group.len(), "away period"),
        _ if group.len() == 1 => first.title.clone().unwrap_or_else(|| short_reason(first)),
        "Calendar workouts" => count_of(group.len(), "calendar workout change"),
        _ => count_of(group.len(), &format!("{} change", kind.to_lowercase())),
    };
    let detail = if kind == "Realign" {
        first.title.clone().unwrap_or_else(|| short_reason(first))
    } else if group.len() == 1 {
        suggestion_meta(first)
    } else {
        short_reason(first)
    };
    SuggestionsSummaryRow { title, detail }
}

fn kind_of(suggestion: &Suggestion) -> String {
    if suggestion.calendar_workout {
        return "Calendar workouts".to_string();
    }
    match suggestion.action.as_ref() {
        Some(SuggestionAction::Realign { .. }) => "Realign".to_string(),
        Some(SuggestionAction::ReviseForAway { .. }) => "Away".to_string(),
        _ => Rule::of(&suggestion.rule_id)
            .map(|rule| rule.category().to_string())
            .unwrap_or_else(|| suggestion.rule_id.clone()),
    }
}

fn short_reason(suggestion: &Suggestion) -> String {
    let head = suggestion
        .reason
        .split_once(". ")
        .map_or(suggestion.reason.as_str(), |(head, _)| head);
    head.strip_suffix('.').unwrap_or(head).to_string()
}

fn suggestion_meta(suggestion: &Suggestion) -> String {
    if let Some(date) = suggestion.target_date {
        return date.to_string();
    }
    suggestion
        .current_value
        .clone()
        .unwrap_or_else(|| short_reason(suggestion))
}

fn count_of(count: usize, singular: &str) -> String {
    if count == 1 {
        format!("1 {singular}")
    } else {
        format!("{count} {singular}s")
    }
}

fn loading_state(data: &PublisherState, athlete_id: String) -> SuggestionsSummaryState {
    let completed = data.completed_by_athlete.get(&athlete_id).cloned();
    SuggestionsSummaryState {
        athlete_id: Some(athlete_id.clone()),
        card: SuggestionsSummaryCard {
            actionable_count: data.pending_writable.get(&athlete_id).copied().unwrap_or(0),
            rows: completed
                .as_ref()
                .map(|completed| suggestion_summary(&completed.suggestions, SUMMARY_ROWS))
                .unwrap_or_default(),
            error: None,
            loading: true,
            completed,
        },
    }
}

fn publish_result(
    data: &mut PublisherState,
    scope: SuggestionsSummaryScope,
    result: Result<CompletedSuggestions, String>,
) {
    match result {
        Ok(completed) => {
            let count = actionable_count(&completed.suggestions);
            data.pending_writable
                .insert(scope.athlete_id.clone(), count);
            data.completed_by_athlete
                .insert(scope.athlete_id.clone(), completed.clone());
            data.state = state_from_completed(scope.athlete_id, completed);
        }
        Err(error) => {
            let completed = data.completed_by_athlete.get(&scope.athlete_id).cloned();
            data.state = SuggestionsSummaryState {
                athlete_id: Some(scope.athlete_id.clone()),
                card: SuggestionsSummaryCard {
                    actionable_count: data
                        .pending_writable
                        .get(&scope.athlete_id)
                        .copied()
                        .unwrap_or(0),
                    rows: completed
                        .as_ref()
                        .map(|completed| suggestion_summary(&completed.suggestions, SUMMARY_ROWS))
                        .unwrap_or_default(),
                    error: Some(error),
                    loading: false,
                    completed,
                },
            };
        }
    }
    data.revision = data.revision.wrapping_add(1);
}

fn state_from_completed(
    athlete_id: String,
    completed: CompletedSuggestions,
) -> SuggestionsSummaryState {
    SuggestionsSummaryState {
        athlete_id: Some(athlete_id),
        card: SuggestionsSummaryCard {
            actionable_count: actionable_count(&completed.suggestions),
            rows: suggestion_summary(&completed.suggestions, SUMMARY_ROWS),
            error: None,
            loading: false,
            completed: Some(completed),
        },
    }
}

fn validate_scope(
    data: &PublisherState,
    scope: &SuggestionsSummaryScope,
    token: SuggestionsSummaryScopeToken,
) -> Result<(), SuggestionsPublishError> {
    if scope.connection_generation != token.connection_generation
        || data.connection_generation != Some(scope.connection_generation)
    {
        return Err(SuggestionsPublishError::StaleConnection);
    }
    if scope.selection_epoch != token.selection_epoch
        || data
            .selected
            .as_ref()
            .map(|selected| selected.selection_epoch)
            != Some(scope.selection_epoch)
    {
        return Err(SuggestionsPublishError::StaleSelectionEpoch);
    }
    if data
        .selected
        .as_ref()
        .map(|selected| selected.athlete_id.as_str())
        != Some(scope.athlete_id.as_str())
    {
        return Err(SuggestionsPublishError::StaleAthlete);
    }
    Ok(())
}

fn validate_selected_scope(
    data: &PublisherState,
    scope: &SuggestionsSummaryScope,
) -> Result<(), SuggestionsPublishError> {
    if data.connection_generation != Some(scope.connection_generation) {
        return Err(SuggestionsPublishError::StaleConnection);
    }
    let Some(selected) = &data.selected else {
        return Err(SuggestionsPublishError::StaleAthlete);
    };
    if selected.athlete_id != scope.athlete_id {
        return Err(SuggestionsPublishError::StaleAthlete);
    }
    if selected.selection_epoch != scope.selection_epoch {
        return Err(SuggestionsPublishError::StaleSelectionEpoch);
    }
    Ok(())
}

fn activate_page_scope(
    data: &mut PublisherState,
    scope: &SuggestionsSummaryScope,
) -> Result<(), SuggestionsPublishError> {
    if let Some(connection) = data.connection_generation {
        if scope.connection_generation < connection {
            return Err(SuggestionsPublishError::StaleConnection);
        }
        if scope.connection_generation > connection {
            *data = PublisherState {
                connection_generation: Some(scope.connection_generation),
                selected: Some(scope.clone()),
                ..PublisherState::default()
            };
            return Ok(());
        }
    } else {
        data.connection_generation = Some(scope.connection_generation);
        data.selected = Some(scope.clone());
        return Ok(());
    }

    match &data.selected {
        None => data.selected = Some(scope.clone()),
        Some(selected) if scope.selection_epoch < selected.selection_epoch => {
            return Err(SuggestionsPublishError::StaleSelectionEpoch)
        }
        Some(selected)
            if scope.selection_epoch == selected.selection_epoch
                && scope.athlete_id != selected.athlete_id =>
        {
            return Err(SuggestionsPublishError::StaleAthlete)
        }
        Some(selected) if scope.selection_epoch > selected.selection_epoch => {
            data.selected = Some(scope.clone());
        }
        Some(_) => {}
    }
    Ok(())
}

fn accept_page_generation(
    data: &mut PublisherState,
    scope: &SuggestionsSummaryScope,
    generation: u64,
) -> Result<(), SuggestionsPublishError> {
    let key = (
        scope.connection_generation,
        scope.athlete_id.clone(),
        scope.selection_epoch,
    );
    if data
        .latest_page_by_epoch
        .get(&key)
        .is_some_and(|last| generation <= *last)
    {
        return Err(SuggestionsPublishError::StalePageGeneration);
    }
    data.latest_page_by_epoch.insert(key, generation);
    Ok(())
}

fn scope_token(scope: &SuggestionsSummaryScope) -> SuggestionsSummaryScopeToken {
    SuggestionsSummaryScopeToken {
        connection_generation: scope.connection_generation,
        selection_epoch: scope.selection_epoch,
    }
}

fn snapshot(data: MutexGuard<'_, PublisherState>) -> SuggestionsSummarySnapshot {
    snapshot_with_lock(&data)
}

fn snapshot_with_lock(data: &PublisherState) -> SuggestionsSummarySnapshot {
    SuggestionsSummarySnapshot {
        revision: data.revision,
        state: data.state.clone(),
        pending_writable: data.pending_writable.clone(),
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}
