//! Ordered, synchronous session invalidations.

use std::sync::{Arc, Mutex, MutexGuard, Weak};

use runningcoach_data::maybe_send::{MaybeSend, MaybeSync, SharedFn};

/// A change made on one screen that other screens may need to observe.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AppEvent {
    CalendarEdited,
    SpansChanged,
    TimeOffChanged,
    PlanWritten,
    PlanApplied {
        athlete_id: String,
        folder_id: Option<i64>,
    },
    RealignChanged,
    SuggestionWritten,
    RecoverySettled,
}

type EventListener = SharedFn<AppEvent, ()>;

#[derive(Default)]
struct EventListeners {
    next_id: u64,
    listeners: Vec<(u64, Arc<EventListener>)>,
}

/// One event bus shared by the screens of a connected session.
#[derive(Clone, Default)]
pub struct AppEvents {
    state: Arc<Mutex<EventListeners>>,
}

impl AppEvents {
    pub fn new() -> Self {
        Self::default()
    }

    /// Calls `listener` for each later event, on the emitting thread and in subscription order.
    ///
    /// Dropping or explicitly unsubscribing the returned handle removes the listener.
    pub fn subscribe<L>(&self, listener: L) -> Unsubscribe
    where
        L: Fn(AppEvent) + MaybeSend + MaybeSync + 'static,
    {
        let mut state = lock(&self.state);
        let id = state.next_id;
        state.next_id = state.next_id.wrapping_add(1);
        state.listeners.push((id, Arc::new(listener)));
        Unsubscribe {
            state: Arc::downgrade(&self.state),
            id,
        }
    }

    /// Delivers to a snapshot of the listeners in order, without holding the subscription lock
    /// across user code.
    pub fn emit(&self, event: AppEvent) {
        let listeners = lock(&self.state)
            .listeners
            .iter()
            .map(|(_, listener)| Arc::clone(listener))
            .collect::<Vec<_>>();
        for listener in listeners {
            listener(event.clone());
        }
    }
}

/// Subscription removal. It is idempotent and automatically runs on drop.
#[must_use = "dropping or calling unsubscribe removes the AppEvents listener"]
pub struct Unsubscribe {
    state: Weak<Mutex<EventListeners>>,
    id: u64,
}

impl Unsubscribe {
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

impl Drop for Unsubscribe {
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

    #[test]
    fn events_are_synchronous_ordered_and_unsubscribe_is_scoped() {
        let events = AppEvents::new();
        let observed = Arc::new(Mutex::new(Vec::new()));
        let first_observed = Arc::clone(&observed);
        let first = events.subscribe(move |event| {
            first_observed.lock().unwrap().push(("first", event));
        });
        let second_observed = Arc::clone(&observed);
        let second = events.subscribe(move |event| {
            second_observed.lock().unwrap().push(("second", event));
        });

        events.emit(AppEvent::CalendarEdited);
        first.unsubscribe();
        events.emit(AppEvent::SpansChanged);

        assert_eq!(
            vec![
                ("first", AppEvent::CalendarEdited),
                ("second", AppEvent::CalendarEdited),
                ("second", AppEvent::SpansChanged),
            ],
            *observed.lock().unwrap()
        );
        drop(second);
        events.emit(AppEvent::PlanWritten);
        assert_eq!(3, observed.lock().unwrap().len());
    }

    #[test]
    fn listeners_can_unsubscribe_during_an_emit_without_mutating_its_snapshot() {
        let events = AppEvents::new();
        let calls = Arc::new(Mutex::new(Vec::new()));
        let removable = Arc::new(Mutex::new(None));
        let removable_for_listener = Arc::clone(&removable);
        let calls_for_first = Arc::clone(&calls);
        let first = events.subscribe(move |_| {
            calls_for_first.lock().unwrap().push("first");
            let subscription = removable_for_listener.lock().unwrap().take();
            drop(subscription);
        });
        let calls_for_second = Arc::clone(&calls);
        *removable.lock().unwrap() = Some(events.subscribe(move |_| {
            calls_for_second.lock().unwrap().push("second");
        }));

        events.emit(AppEvent::CalendarEdited);
        assert_eq!(vec!["first", "second"], *calls.lock().unwrap());
        events.emit(AppEvent::SpansChanged);
        assert_eq!(vec!["first", "second", "first"], *calls.lock().unwrap());
        drop(first);
    }
}
