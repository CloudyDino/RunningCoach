//! Per-athlete serialization for one connected session.
//!
//! A busy attempt is deliberately non-waiting. The permit covers the complete write sequence,
//! including its verification/read-back, and is released on success, error, or future
//! cancellation.

use std::collections::BTreeSet;
use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard, Weak};

use runningcoach_data::maybe_send::{MaybeSend, MaybeSync, SharedFn};

type WriteListener = SharedFn<WriteState, ()>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WriteState {
    pub in_flight: BTreeSet<String>,
    pub finished_writes: u64,
}

/// A non-waiting write-access boundary suitable for trait objects.
pub trait WriteAccess: MaybeSend + MaybeSync {
    /// Athlete ids currently holding a write sequence.
    fn in_flight(&self) -> BTreeSet<String>;

    /// Sequences that finished after acquiring a permit.
    fn finished_writes(&self) -> u64;

    /// Acquires an owned permit, or returns `None` while closed or already busy for this athlete.
    fn try_acquire(&self, athlete_id: &str) -> Option<WritePermit>;

    /// Publishes the current state immediately, then every later transition.
    fn subscribe(&self, listener: Arc<WriteListener>) -> WriteSubscription;

    /// Refuses future permits atomically, unless a sequence is already active.
    fn close(&self) -> bool;

    /// Reopens the same session only when a close transition did not go ahead.
    fn reopen(&self);
}

#[derive(Default)]
struct CoordinatorState {
    active: BTreeSet<String>,
    finished_writes: u64,
    closed: bool,
    next_listener: u64,
    listeners: Vec<(u64, Arc<WriteListener>)>,
}

impl CoordinatorState {
    fn snapshot(&self) -> WriteState {
        WriteState {
            in_flight: self.active.clone(),
            finished_writes: self.finished_writes,
        }
    }
}

/// One write coordinator per session. Different athletes may hold permits concurrently.
#[derive(Clone, Default)]
pub struct WriteCoordinator {
    state: Arc<Mutex<CoordinatorState>>,
}

impl WriteCoordinator {
    pub fn new() -> Self {
        Self::default()
    }

    /// Runs `block` only after acquiring the athlete's permit.
    ///
    /// `busy` is returned without invoking `block` when the athlete is already busy or the
    /// coordinator is closed. It does not count as a finished write.
    pub async fn run_or_busy<T, F, Fut>(&self, athlete_id: &str, busy: T, block: F) -> T
    where
        F: FnOnce() -> Fut,
        Fut: Future<Output = T>,
    {
        let Some(_permit) = self.try_acquire(athlete_id) else {
            return busy;
        };
        block().await
    }
}

impl WriteAccess for WriteCoordinator {
    fn in_flight(&self) -> BTreeSet<String> {
        lock(&self.state).active.clone()
    }

    fn finished_writes(&self) -> u64 {
        lock(&self.state).finished_writes
    }

    fn try_acquire(&self, athlete_id: &str) -> Option<WritePermit> {
        let (snapshot, listeners) = {
            let mut state = lock(&self.state);
            if state.closed || state.active.contains(athlete_id) {
                return None;
            }
            state.active.insert(athlete_id.to_string());
            (
                state.snapshot(),
                state
                    .listeners
                    .iter()
                    .map(|(_, listener)| Arc::clone(listener))
                    .collect::<Vec<_>>(),
            )
        };
        for listener in listeners {
            listener(snapshot.clone());
        }
        Some(WritePermit {
            state: Arc::clone(&self.state),
            athlete_id: athlete_id.to_string(),
        })
    }

    fn subscribe(&self, listener: Arc<WriteListener>) -> WriteSubscription {
        let (snapshot, id, state) = {
            let mut state = lock(&self.state);
            let id = state.next_listener;
            state.next_listener = state.next_listener.wrapping_add(1);
            state.listeners.push((id, Arc::clone(&listener)));
            (state.snapshot(), id, Arc::downgrade(&self.state))
        };
        listener(snapshot);
        WriteSubscription { state, id }
    }

    fn close(&self) -> bool {
        let mut state = lock(&self.state);
        if !state.active.is_empty() {
            return false;
        }
        state.closed = true;
        true
    }

    fn reopen(&self) {
        lock(&self.state).closed = false;
    }
}

/// RAII ownership of one athlete's write slot.
///
/// The counter is advanced exactly once when this value is dropped, including when its future is
/// cancelled.
#[must_use = "the permit keeps the athlete's write slot reserved until dropped"]
pub struct WritePermit {
    state: Arc<Mutex<CoordinatorState>>,
    athlete_id: String,
}

impl WritePermit {
    pub fn athlete_id(&self) -> &str {
        &self.athlete_id
    }
}

impl Drop for WritePermit {
    fn drop(&mut self) {
        let listeners_and_snapshot = {
            let mut state = lock(&self.state);
            let removed = state.active.remove(&self.athlete_id);
            debug_assert!(removed, "a released permit must still own its athlete slot");
            if removed {
                state.finished_writes += 1;
            }
            (
                state.snapshot(),
                state
                    .listeners
                    .iter()
                    .map(|(_, listener)| Arc::clone(listener))
                    .collect::<Vec<_>>(),
            )
        };
        for listener in listeners_and_snapshot.1 {
            listener(listeners_and_snapshot.0.clone());
        }
    }
}

#[must_use = "the subscription remains active until it is dropped or unsubscribed"]
pub struct WriteSubscription {
    state: Weak<Mutex<CoordinatorState>>,
    id: u64,
}

impl WriteSubscription {
    pub fn unsubscribe(self) {
        self.remove();
    }

    fn remove(&self) {
        if let Some(state) = self.state.upgrade() {
            lock(&state)
                .listeners
                .retain(|(listener_id, _)| *listener_id != self.id);
        }
    }
}

impl Drop for WriteSubscription {
    fn drop(&mut self) {
        self.remove();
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
    use std::future::{pending, Future};
    use std::sync::mpsc;
    use std::task::{Context, Poll, Waker};
    use std::thread;
    use std::time::Duration;

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = Context::from_waker(Waker::noop());
        loop {
            match future.as_mut().poll(&mut context) {
                Poll::Ready(value) => return value,
                Poll::Pending => thread::yield_now(),
            }
        }
    }

    #[test]
    fn a_closed_coordinator_refuses_writes_until_reopened_and_counts_finished_sequences() {
        let writes = WriteCoordinator::new();

        assert_eq!(1, block_on(writes.run_or_busy("i1", -1, || async { 1 })));
        assert_eq!(1, writes.finished_writes());
        assert!(writes.close());
        assert_eq!(-1, block_on(writes.run_or_busy("i1", -1, || async { 2 })));
        assert_eq!(1, writes.finished_writes());

        writes.reopen();
        assert_eq!(3, block_on(writes.run_or_busy("i1", -1, || async { 3 })));
        assert_eq!(2, writes.finished_writes());
    }

    #[test]
    fn it_cannot_close_while_a_write_is_in_flight() {
        let writes = WriteCoordinator::new();
        let permit = writes.try_acquire("i1").expect("the write permit");

        assert!(!writes.close());
        assert_eq!(BTreeSet::from(["i1".to_string()]), writes.in_flight());
        drop(permit);
        assert_eq!(1, writes.finished_writes());
        assert!(writes.close());
    }

    #[test]
    fn simultaneous_threads_acquire_only_one_athlete_slot() {
        let writes = WriteCoordinator::new();
        let start = Arc::new(std::sync::Barrier::new(17));
        let release = Arc::new(std::sync::Barrier::new(2));
        let (results_tx, results_rx) = mpsc::channel();
        let mut threads = Vec::new();

        for _ in 0..16 {
            let writes = writes.clone();
            let start = Arc::clone(&start);
            let release = Arc::clone(&release);
            let results = results_tx.clone();
            threads.push(thread::spawn(move || {
                start.wait();
                let result = block_on(writes.run_or_busy("i1", false, || {
                    let release = Arc::clone(&release);
                    async move {
                        release.wait();
                        true
                    }
                }));
                results.send(result).expect("record result");
            }));
        }
        drop(results_tx);
        start.wait();

        let mut early = Vec::new();
        while early.len() < 15 {
            early.push(
                results_rx
                    .recv_timeout(Duration::from_secs(10))
                    .expect("all busy attempts return"),
            );
        }
        assert!(early.into_iter().all(|result| !result));
        assert_eq!(BTreeSet::from(["i1".to_string()]), writes.in_flight());
        assert!(!writes.close());
        release.wait();

        assert!(results_rx
            .recv_timeout(Duration::from_secs(10))
            .expect("the acquired attempt finishes"));
        for thread in threads {
            thread.join().expect("worker finishes");
        }
        assert_eq!(1, writes.finished_writes());
    }

    #[test]
    fn unrelated_athletes_may_write_at_the_same_time() {
        let writes = WriteCoordinator::new();
        let first = writes.try_acquire("i1").expect("first permit");
        let second = writes.try_acquire("i2").expect("second permit");

        assert_eq!(
            BTreeSet::from(["i1".to_string(), "i2".to_string()]),
            writes.in_flight()
        );
        drop(first);
        drop(second);
        assert_eq!(2, writes.finished_writes());
    }

    #[test]
    fn the_write_watch_replays_and_tracks_acquire_and_finish_without_busy_attempts() {
        let writes = WriteCoordinator::new();
        let seen = Arc::new(Mutex::new(Vec::new()));
        let observed = Arc::clone(&seen);
        let subscription = writes.subscribe(Arc::new(move |state| {
            observed.lock().unwrap().push(state);
        }));

        let permit = writes.try_acquire("i1").unwrap();
        assert!(writes.try_acquire("i1").is_none());
        drop(permit);

        assert_eq!(
            vec![
                WriteState {
                    in_flight: BTreeSet::new(),
                    finished_writes: 0,
                },
                WriteState {
                    in_flight: BTreeSet::from(["i1".to_string()]),
                    finished_writes: 0,
                },
                WriteState {
                    in_flight: BTreeSet::new(),
                    finished_writes: 1,
                },
            ],
            *seen.lock().unwrap()
        );
        subscription.unsubscribe();
    }

    #[test]
    fn cancelling_a_sequence_releases_the_slot_and_counts_it_as_finished() {
        let writes = WriteCoordinator::new();
        let mut future =
            Box::pin(writes.run_or_busy("i1", false, || async { pending::<bool>().await }));
        let mut context = Context::from_waker(Waker::noop());

        assert_eq!(Poll::Pending, future.as_mut().poll(&mut context));
        assert_eq!(BTreeSet::from(["i1".to_string()]), writes.in_flight());
        drop(future);

        assert!(writes.in_flight().is_empty());
        assert_eq!(1, writes.finished_writes());
        assert!(writes.close());
        assert!(!block_on(
            writes.run_or_busy("i1", false, || async { true })
        ));
    }
}
