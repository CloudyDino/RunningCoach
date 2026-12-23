//! Durable write targets, typed: the resource kinds Kotlin's `WriteReservations` object and the
//! `PreferenceResources` object name, as one enum with a serde representation.
//!
//! Kotlin spreads these over two files — `WriteReservations.kt` (the remote kinds, encoded as
//! `kind:JSON-parts` strings) and `PreferencesAccess.kt`'s `PreferenceResources` (the local
//! partitions, encoded as `preferences:*` strings) — and the browser journal persisted the strings
//! and re-parsed them on every read. Slice 11 K4 (C13) replaces that with one typed data model:
//! the conflict matrix stays the single implementation in `runningcoach-app`
//! (`write_reservations::conflicts`), and this module owns only the types and their persisted
//! form. There is deliberately no dependency from this crate to `runningcoach-app`.
//!
//! The persisted form is the serde representation below. An **unknown variant** — a reservation
//! this build does not know — fails to decode rather than being dropped or read as "no conflict",
//! so the caller fails closed (see `runningcoach-app`'s `conflicts_or_fail_closed`).

use std::collections::BTreeSet;

use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

/// One durable write target: a local preference partition, a remote object a write covers, or the
/// exclusive wildcard.
///
/// The variants mirror the Kotlin kinds one-for-one. The local partitions (`AthletePrefs`,
/// `PlanPrefs`, `DisplayPrefs`) are what `PreferenceResources` names; the rest are the remote
/// kinds `WriteReservations` builds. `Exclusive` is Kotlin's `"*"`, which conflicts with every
/// other resource.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub enum Resource {
    /// The named athlete's preference partitions (`PreferenceResources.athlete`).
    AthletePrefs { athlete: String },
    /// The named plan's preference partitions (`PreferenceResources.plan`).
    PlanPrefs { plan: String },
    /// The app's display preferences (`PreferenceResources.DISPLAY`).
    DisplayPrefs,
    /// One athlete's calendar event (Kotlin's `availability-event`).
    Event { athlete: String, event: i64 },
    /// A calendar event that carries a plan link, so a write to the link conflicts too (Kotlin's
    /// `linked-event`).
    LinkedEvent {
        athlete: String,
        event: i64,
        owner: String,
        folder: i64,
        workout: i64,
    },
    /// One athlete's write of intent (Kotlin's `availability-intent`).
    EventIntent { athlete: String, intent: String },
    /// The library folder (Kotlin's `library-folder`).
    Folder { owner: String, folder: i64 },
    /// The library workout (Kotlin's `library-workout`).
    Workout {
        owner: String,
        folder: i64,
        workout: i64,
    },
    /// A whole-plan operation, covering the folder, all its workouts and linked events (Kotlin's
    /// `plan`).
    Plan { owner: String, folder: i64 },
    /// The athlete's sport-settings record (Kotlin's `sport-settings`).
    Threshold { athlete: String, settings: i64 },
    /// The athlete's availability span `first..=last` (Kotlin's `availability-target`).
    AvailabilitySpan {
        athlete: String,
        first: NaiveDate,
        last: NaiveDate,
    },
    /// The exclusive wildcard (Kotlin's `"*"`): it conflicts with every other resource.
    Exclusive,
}

/// The set of resources a scoped read or write covers. Kotlin's `loadScoped` / `updateScoped`
/// take a `Set<String>`; this is the typed replacement, and its serde form (a plain list) is what
/// a persisted intent's `resources` holds.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize)]
#[serde(transparent)]
pub struct ResourceSet(BTreeSet<Resource>);

impl<'de> Deserialize<'de> for ResourceSet {
    fn deserialize<D>(deserializer: D) -> Result<Self, D::Error>
    where
        D: serde::Deserializer<'de>,
    {
        let resources = Vec::<Resource>::deserialize(deserializer)?;
        let encoded_len = resources.len();
        let set = resources.into_iter().collect::<BTreeSet<_>>();
        if set.len() != encoded_len {
            return Err(serde::de::Error::custom(
                "a resource set contains duplicate resources",
            ));
        }
        Ok(Self(set))
    }
}

impl ResourceSet {
    /// The set of `resources`, deduplicated and ordered.
    pub fn new(resources: impl IntoIterator<Item = Resource>) -> Self {
        Self(resources.into_iter().collect())
    }

    /// Whether `resource` is in the set.
    pub fn contains(&self, resource: &Resource) -> bool {
        self.0.contains(resource)
    }

    /// The resources, in order.
    pub fn iter(&self) -> impl Iterator<Item = &Resource> {
        self.0.iter()
    }

    /// How many distinct resources the set holds.
    pub fn len(&self) -> usize {
        self.0.len()
    }

    /// Whether the set is empty.
    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A reservation round-trips through its persisted form byte-for-byte.
    #[test]
    fn a_reservation_round_trips_through_its_persisted_form() {
        for resource in [
            Resource::AthletePrefs {
                athlete: "i900002".to_string(),
            },
            Resource::PlanPrefs {
                plan: "720".to_string(),
            },
            Resource::DisplayPrefs,
            Resource::Event {
                athlete: "runner".to_string(),
                event: 99,
            },
            Resource::LinkedEvent {
                athlete: "runner".to_string(),
                event: 99,
                owner: "owner".to_string(),
                folder: 7,
                workout: 42,
            },
            Resource::EventIntent {
                athlete: "runner".to_string(),
                intent: "create".to_string(),
            },
            Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            },
            Resource::Workout {
                owner: "owner".to_string(),
                folder: 7,
                workout: 42,
            },
            Resource::Plan {
                owner: "owner".to_string(),
                folder: 7,
            },
            Resource::Threshold {
                athlete: "runner".to_string(),
                settings: 12,
            },
            Resource::AvailabilitySpan {
                athlete: "runner".to_string(),
                first: NaiveDate::from_ymd_opt(2027, 1, 1).expect("a valid date"),
                last: NaiveDate::from_ymd_opt(2027, 1, 3).expect("a valid date"),
            },
            Resource::Exclusive,
        ] {
            let text = serde_json::to_string(&resource).expect("encodes");
            let decoded: Resource = serde_json::from_str(&text).expect("decodes");
            assert_eq!(resource, decoded);
        }
    }

    /// An unknown persisted variant is corrupt, not silently dropped or read as "no conflict".
    #[test]
    fn an_unknown_persisted_variant_fails_to_decode() {
        assert!(
            serde_json::from_str::<Resource>(r#"{"FutureReservation":{"athlete":"x"}}"#).is_err()
        );
        assert!(serde_json::from_str::<Resource>(r#"["availability-event","x"]"#).is_err());
        // The old Kotlin string format is not this build's persisted form either.
        assert!(serde_json::from_str::<Resource>(r#""availability-event:["x","1"]""#).is_err());
    }

    /// A set round-trips as a plain list and remembers membership and order.
    #[test]
    fn a_resource_set_round_trips_as_a_list() {
        let set = ResourceSet::new([
            Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            },
            Resource::Plan {
                owner: "owner".to_string(),
                folder: 7,
            },
            Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            },
        ]);
        // The two identical folders collapse to one; the set holds a folder and a plan.
        assert_eq!(2, set.len());
        assert!(!set.is_empty());
        let text = serde_json::to_string(&set).expect("encodes");
        let decoded: ResourceSet = serde_json::from_str(&text).expect("decodes");
        assert_eq!(set, decoded);
        assert!(set.contains(&Resource::Plan {
            owner: "owner".to_string(),
            folder: 7,
        }));
        assert!(!set.contains(&Resource::DisplayPrefs));
    }

    #[test]
    fn a_resource_set_rejects_duplicate_persisted_resources() {
        assert!(serde_json::from_str::<ResourceSet>(r#"["DisplayPrefs","DisplayPrefs"]"#).is_err());
    }
}
