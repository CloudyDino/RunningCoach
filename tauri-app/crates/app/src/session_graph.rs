//! The one graph shared by all screens of a connection.
//!
//! Later vertical slices register their concrete services in the typed slots. F3 intentionally
//! provides no `AnalysisService`, writer, recovery, or plan implementation and registers none.

use std::sync::Arc;

use crate::app_events::AppEvents;
use crate::app_session::AppSession;
use crate::write_coordinator::WriteAccess;

#[cfg(not(target_arch = "wasm32"))]
type SharedEvents = Arc<AppEvents>;
#[cfg(target_arch = "wasm32")]
type SharedEvents = std::rc::Rc<AppEvents>;

/// A typed registration point. `None` means that a later slice has not registered this service,
/// not that an unavailable fake implementation is active.
#[derive(Debug, Clone)]
pub struct ServiceSlot<T> {
    service: Option<Arc<T>>,
}

impl<T> ServiceSlot<T> {
    pub fn unavailable() -> Self {
        Self { service: None }
    }

    pub fn registered(service: Arc<T>) -> Self {
        Self {
            service: Some(service),
        }
    }

    pub fn get(&self) -> Option<&T> {
        self.service.as_deref()
    }

    pub fn get_shared(&self) -> Option<Arc<T>> {
        self.service.clone()
    }

    pub fn is_registered(&self) -> bool {
        self.service.is_some()
    }
}

impl<T> Default for ServiceSlot<T> {
    fn default() -> Self {
        Self::unavailable()
    }
}

/// Documented service slots for screen-owned slices.
///
/// Their default parameters are intentionally not services: each consumer replaces the relevant
/// slot with its concrete type. The graph therefore remains useful at F3 with no fake or later
/// slice implementation.
pub struct SessionGraphSlots<
    Analysis = (),
    Moves = (),
    Deletes = (),
    LooseEdits = (),
    PlanWriter = (),
    Revisions = (),
    Accept = (),
    Threshold = (),
    PlanDetails = (),
    Availability = (),
    Calendar = (),
> {
    pub analysis: ServiceSlot<Analysis>,
    pub moves: ServiceSlot<Moves>,
    pub deletes: ServiceSlot<Deletes>,
    pub loose_edits: ServiceSlot<LooseEdits>,
    pub plan_writer: ServiceSlot<PlanWriter>,
    pub revisions: ServiceSlot<Revisions>,
    pub accept: ServiceSlot<Accept>,
    pub threshold: ServiceSlot<Threshold>,
    pub plan_details: ServiceSlot<PlanDetails>,
    pub availability: ServiceSlot<Availability>,
    pub calendar: ServiceSlot<Calendar>,
}

impl<
        Analysis,
        Moves,
        Deletes,
        LooseEdits,
        PlanWriter,
        Revisions,
        Accept,
        Threshold,
        PlanDetails,
        Availability,
        Calendar,
    > Default
    for SessionGraphSlots<
        Analysis,
        Moves,
        Deletes,
        LooseEdits,
        PlanWriter,
        Revisions,
        Accept,
        Threshold,
        PlanDetails,
        Availability,
        Calendar,
    >
{
    fn default() -> Self {
        Self {
            analysis: ServiceSlot::unavailable(),
            moves: ServiceSlot::unavailable(),
            deletes: ServiceSlot::unavailable(),
            loose_edits: ServiceSlot::unavailable(),
            plan_writer: ServiceSlot::unavailable(),
            revisions: ServiceSlot::unavailable(),
            accept: ServiceSlot::unavailable(),
            threshold: ServiceSlot::unavailable(),
            plan_details: ServiceSlot::unavailable(),
            availability: ServiceSlot::unavailable(),
            calendar: ServiceSlot::unavailable(),
        }
    }
}

/// One connection's shared graph, events, and write-access seam.
pub struct SessionGraph<Slots = SessionGraphSlots> {
    pub session: Arc<AppSession>,
    pub events: SharedEvents,
    pub writes: Arc<dyn WriteAccess>,
    pub slots: Slots,
}

impl SessionGraph<SessionGraphSlots> {
    pub fn new(session: Arc<AppSession>) -> Self {
        let writes = session.write_access();
        #[cfg(not(target_arch = "wasm32"))]
        let events = Arc::new(AppEvents::new());
        #[cfg(target_arch = "wasm32")]
        let events = std::rc::Rc::new(AppEvents::new());
        Self {
            session,
            events,
            writes,
            slots: SessionGraphSlots::default(),
        }
    }
}

impl<Slots> SessionGraph<Slots> {
    /// Rebuilds the graph with a typed aggregate supplied by the slices that own the services.
    pub fn with_typed_slots<NextSlots>(self, slots: NextSlots) -> SessionGraph<NextSlots> {
        SessionGraph {
            session: self.session,
            events: self.events,
            writes: self.writes,
            slots,
        }
    }

    pub async fn close_and_drain(&self) -> bool {
        self.session.close_and_drain().await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_slot_has_no_fake_service_until_a_concrete_type_is_registered() {
        let slots: SessionGraphSlots = SessionGraphSlots::default();
        assert!(!slots.analysis.is_registered());
        assert!(!slots.plan_writer.is_registered());
        assert!(!slots.availability.is_registered());
        assert!(!slots.calendar.is_registered());

        let registered = ServiceSlot::registered(Arc::new("typed".to_string()));
        assert_eq!(Some("typed"), registered.get().map(String::as_str));
    }
}
