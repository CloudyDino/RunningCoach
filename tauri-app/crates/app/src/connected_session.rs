//! The public connection/session boundary and connection-scoped stale-commit primitives.

use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard};
use std::task::{Poll, Waker};

use runningcoach_data::dtos::AthleteDto;
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::intervals_client::IntervalsClient;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};

use crate::selected_athlete_session::{SelectedAthleteSession, SelectionCommitToken};

/// The status of a non-secret owner-profile field read.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ReadStatus<T> {
    /// A value was explicitly supplied by the endpoint.
    Value(T),
    /// A successful read omitted the field or supplied null. This is not a false value.
    Missing,
    /// The read failed. Consumers may retain last-known state only for the same connection.
    Error(SessionReadError),
}

/// The connected account owner's profile, never a selected or coached athlete's profile.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct OwnerProfile {
    pub form_as_percent: ReadStatus<bool>,
}

/// Stable, redacted failure categories for app-layer reads.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionReadErrorKind {
    Unavailable,
    Unauthorized,
    Forbidden,
    RateLimited,
    Http,
    Cancelled,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionReadError {
    pub kind: SessionReadErrorKind,
    pub status: Option<i32>,
    pub message: &'static str,
}

impl SessionReadError {
    pub fn unavailable(error: &IntervalsApiException) -> Self {
        let kind = match error.status {
            Some(401) => SessionReadErrorKind::Unauthorized,
            Some(403) => SessionReadErrorKind::Forbidden,
            Some(429) => SessionReadErrorKind::RateLimited,
            Some(_) => SessionReadErrorKind::Http,
            None => SessionReadErrorKind::Unavailable,
        };
        Self {
            kind,
            status: error.status,
            message: "Owner profile is unavailable.",
        }
    }

    pub fn cancelled() -> Self {
        Self {
            kind: SessionReadErrorKind::Cancelled,
            status: None,
            message: "The connection was closed.",
        }
    }
}

impl std::fmt::Display for SessionReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.message)
    }
}

impl std::error::Error for SessionReadError {}

/// Narrow owner-profile reader used both by the concrete client and by target-specific adapters.
pub trait OwnerProfileRead: MaybeSend + MaybeSync {
    fn athlete<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, IntervalsApiException>>;
}

impl OwnerProfileRead for IntervalsClient {
    fn athlete<'a>(
        &'a self,
        athlete_id: &'a str,
    ) -> BoxFuture<'a, Result<AthleteDto, IntervalsApiException>> {
        Box::pin(self.get_athlete(athlete_id))
    }
}

impl OwnerProfile {
    /// Loads exactly the connected owner's profile. The selected athlete is intentionally not
    /// accepted by this API.
    pub async fn load(reader: &dyn OwnerProfileRead, owner_id: &str) -> Self {
        match reader.athlete(owner_id).await {
            Ok(profile) => Self {
                form_as_percent: profile
                    .form_as_percent
                    .map_or(ReadStatus::Missing, ReadStatus::Value),
            },
            Err(error) => Self {
                form_as_percent: ReadStatus::Error(SessionReadError::unavailable(&error)),
            },
        }
    }
}

/// A signed-in account. The session owns its client and ordered roster.
pub trait ConnectedSession: SelectedAthleteSession + MaybeSend + MaybeSync {
    fn owner_id(&self) -> &str;
    fn athlete_ids(&self) -> Vec<String>;
    fn set_coached(
        &self,
        coached_ids: &[String],
    ) -> Result<(), super::selected_athlete_session::SelectionError>;
    fn select(
        &self,
        athlete_id: &str,
    ) -> Result<(), super::selected_athlete_session::SelectionError>;
    fn owner_profile(&self) -> BoxFuture<'_, OwnerProfile>;
    fn connection_generation(&self) -> u64;
    fn commit_token(&self) -> SessionCommitToken;
    fn is_commit_current(&self, token: &SessionCommitToken) -> bool;

    /// Atomically refuses new writes and cancels connection-scoped work. Returns false when an
    /// active write prevents the close.
    fn close(&self) -> bool;
}

/// Captures both connection identity and selection identity before an asynchronous read.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionCommitToken {
    generation: u64,
    selection: SelectionCommitToken,
}

impl SessionCommitToken {
    pub fn generation(&self) -> u64 {
        self.generation
    }

    pub fn selection(&self) -> &SelectionCommitToken {
        &self.selection
    }

    pub(crate) fn new(generation: u64, selection: SelectionCommitToken) -> Self {
        Self {
            generation,
            selection,
        }
    }
}

#[derive(Default)]
struct LifecycleState {
    generation: u64,
    closed: bool,
    active_work: u64,
    waiters: Vec<Waker>,
}

/// Cancellation and drain coordination owned by one connection.
#[derive(Clone, Default)]
pub struct ConnectionLifecycle {
    state: Arc<Mutex<LifecycleState>>,
}

impl ConnectionLifecycle {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn generation(&self) -> u64 {
        lock(&self.state).generation
    }

    pub fn is_open(&self) -> bool {
        !lock(&self.state).closed
    }

    pub fn begin_work(&self) -> Option<SessionWork> {
        let mut state = lock(&self.state);
        if state.closed {
            return None;
        }
        state.active_work += 1;
        Some(SessionWork {
            lifecycle: Arc::clone(&self.state),
            generation: state.generation,
        })
    }

    /// Cancels once. Further calls do not advance the generation.
    pub fn cancel(&self) -> bool {
        let mut state = lock(&self.state);
        if state.closed {
            return false;
        }
        state.closed = true;
        state.generation = state.generation.wrapping_add(1);
        wake_all(&mut state.waiters);
        true
    }

    pub fn is_current(&self, token: &SessionCommitToken) -> bool {
        let state = lock(&self.state);
        !state.closed && state.generation == token.generation
    }

    /// Waits for every acquired session-work guard to be dropped.
    pub fn drain(&self) -> Drain {
        Drain {
            state: Arc::clone(&self.state),
        }
    }

    /// A future later slices can race against I/O to cooperatively cancel in-flight work.
    pub fn cancelled(&self) -> Cancelled {
        Cancelled {
            state: Arc::clone(&self.state),
        }
    }
}

#[must_use = "keep this guard until the connection-scoped operation is finished"]
pub struct SessionWork {
    lifecycle: Arc<Mutex<LifecycleState>>,
    generation: u64,
}

impl SessionWork {
    pub fn generation(&self) -> u64 {
        self.generation
    }

    pub fn is_current(&self) -> bool {
        let state = lock(&self.lifecycle);
        !state.closed && state.generation == self.generation
    }

    pub fn cancelled(&self) -> Cancelled {
        Cancelled {
            state: Arc::clone(&self.lifecycle),
        }
    }
}

impl Drop for SessionWork {
    fn drop(&mut self) {
        let mut state = lock(&self.lifecycle);
        debug_assert!(state.active_work > 0, "every session-work guard is counted");
        state.active_work -= 1;
        wake_all(&mut state.waiters);
    }
}

pub struct Drain {
    state: Arc<Mutex<LifecycleState>>,
}

impl Future for Drain {
    type Output = ();

    fn poll(
        self: std::pin::Pin<&mut Self>,
        context: &mut std::task::Context<'_>,
    ) -> Poll<Self::Output> {
        let mut state = lock(&self.state);
        if state.active_work == 0 {
            Poll::Ready(())
        } else {
            register_waker(&mut state.waiters, context.waker());
            Poll::Pending
        }
    }
}

pub struct Cancelled {
    state: Arc<Mutex<LifecycleState>>,
}

impl Future for Cancelled {
    type Output = ();

    fn poll(
        self: std::pin::Pin<&mut Self>,
        context: &mut std::task::Context<'_>,
    ) -> Poll<Self::Output> {
        let mut state = lock(&self.state);
        if state.closed {
            Poll::Ready(())
        } else {
            register_waker(&mut state.waiters, context.waker());
            Poll::Pending
        }
    }
}

fn register_waker(waiters: &mut Vec<Waker>, waker: &Waker) {
    if !waiters.iter().any(|known| known.will_wake(waker)) {
        waiters.push(waker.clone());
    }
}

fn wake_all(waiters: &mut Vec<Waker>) {
    for waiter in std::mem::take(waiters) {
        waiter.wake();
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeMap;

    use crate::athlete_selection::AthleteSelection;

    struct FakeProfiles {
        profiles: BTreeMap<String, AthleteDto>,
        reads: Mutex<Vec<String>>,
    }

    impl OwnerProfileRead for FakeProfiles {
        fn athlete<'a>(
            &'a self,
            athlete_id: &'a str,
        ) -> BoxFuture<'a, Result<AthleteDto, IntervalsApiException>> {
            self.reads.lock().unwrap().push(athlete_id.to_string());
            let result = self.profiles.get(athlete_id).cloned().ok_or_else(|| {
                IntervalsApiException::without_cause(
                    "GET",
                    "profile",
                    Some(404),
                    "not found".to_string(),
                )
            });
            Box::pin(std::future::ready(result))
        }
    }

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = std::task::Context::from_waker(std::task::Waker::noop());
        loop {
            match future.as_mut().poll(&mut context) {
                Poll::Ready(value) => return value,
                Poll::Pending => std::thread::yield_now(),
            }
        }
    }

    fn profile(id: &str, form_as_percent: Option<bool>) -> AthleteDto {
        AthleteDto {
            id: id.to_string(),
            name: None,
            sport_settings: Vec::new(),
            measurement_preference: None,
            form_as_percent,
            training_availability: None,
            timezone: None,
        }
    }

    #[test]
    fn owner_profile_reads_the_owner_when_the_coached_athlete_has_the_opposite_flag() {
        let selection =
            AthleteSelection::new("owner", vec!["owner".to_string(), "coached".to_string()]);
        selection.select("coached").unwrap();
        let reader = FakeProfiles {
            profiles: BTreeMap::from([
                ("owner".to_string(), profile("owner", Some(true))),
                ("coached".to_string(), profile("coached", Some(false))),
            ]),
            reads: Mutex::new(Vec::new()),
        };

        let owner = block_on(OwnerProfile::load(&reader, "owner"));

        assert_eq!(ReadStatus::Value(true), owner.form_as_percent);
        assert_eq!(vec!["owner".to_string()], *reader.reads.lock().unwrap());
    }

    #[test]
    fn absent_profile_field_is_successfully_missing_not_false() {
        let reader = FakeProfiles {
            profiles: BTreeMap::from([("owner".to_string(), profile("owner", None))]),
            reads: Mutex::new(Vec::new()),
        };

        assert_eq!(
            ReadStatus::Missing,
            block_on(OwnerProfile::load(&reader, "owner")).form_as_percent
        );
    }

    #[test]
    fn a_failed_profile_read_is_an_error_state_not_missing_or_false() {
        let reader = FakeProfiles {
            profiles: BTreeMap::new(),
            reads: Mutex::new(Vec::new()),
        };

        let profile = block_on(OwnerProfile::load(&reader, "owner"));

        assert!(matches!(
            profile.form_as_percent,
            ReadStatus::Error(SessionReadError {
                kind: SessionReadErrorKind::Http,
                status: Some(404),
                ..
            })
        ));
    }

    #[test]
    fn close_invalidates_connection_tokens_and_drain_waits_for_owned_work() {
        let lifecycle = ConnectionLifecycle::new();
        let token = SessionCommitToken::new(
            lifecycle.generation(),
            SelectionCommitToken {
                athlete_id: "owner".to_string(),
                epoch: 0,
            },
        );
        let work = lifecycle.begin_work().expect("the connection is open");

        assert!(lifecycle.is_current(&token));
        assert!(lifecycle.cancel());
        assert!(!lifecycle.is_current(&token));
        assert_eq!(1, lifecycle.generation());

        let mut drain = Box::pin(lifecycle.drain());
        let mut context = std::task::Context::from_waker(std::task::Waker::noop());
        assert_eq!(Poll::Pending, Future::poll(drain.as_mut(), &mut context));
        drop(work);
        assert_eq!(Poll::Ready(()), Future::poll(drain.as_mut(), &mut context));
    }
}
