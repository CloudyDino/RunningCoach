//! Durable write targets: typed [`Resource`]s — the data types slice 11 K4 put in
//! `runningcoach-data` — and the overlap of any two.
//!
//! Mirrors Kotlin's `WriteReservations.kt` (`object WriteReservations`). Kotlin encoded each
//! reservation as a `kind:JSON-parts` string and re-parsed it on every read; K4 (C13) replaces that
//! with the typed [`Resource`] enum, and this module keeps the **one** conflict implementation over
//! it, with the matrix unchanged (Kotlin's `WHOLE_FOLDER`, span overlap, fail closed). The
//! constructors' `require`s stay `assert!`s, as in [`crate::replace_token`]: they guard values the
//! app builds itself.
//!
//! The persisted form is the serde representation of [`Resource`]. A stored reservation that cannot
//! be read — an unknown variant, malformed JSON, or the old Kotlin string format — is a
//! [`ReservationError`], and the fail-closed reading ([`conflicts_or_fail_closed`]) treats it as
//! conflicting with everything, so a corrupt stored write blocks overlapping work rather than
//! letting it through.

use chrono::NaiveDate;
use runningcoach_data::reservation::Resource;

/// The reservation for one athlete's calendar event `event_id`.
pub fn calendar_event(athlete_id: &str, event_id: i64) -> Resource {
    Resource::Event {
        athlete: part(athlete_id),
        event: positive(event_id),
    }
}

/// The reservation for one athlete's calendar event `event_id`, which carries the plan link
/// `owner_id`/`folder_id`/`workout_id` so a write to any of them conflicts.
pub fn linked_calendar_event(
    athlete_id: &str,
    event_id: i64,
    owner_id: &str,
    folder_id: i64,
    workout_id: i64,
) -> Resource {
    Resource::LinkedEvent {
        athlete: part(athlete_id),
        event: positive(event_id),
        owner: part(owner_id),
        folder: positive(folder_id),
        workout: positive(workout_id),
    }
}

/// The reservation for one athlete's write of intent `intent_id`.
pub fn event_intent(athlete_id: &str, intent_id: &str) -> Resource {
    Resource::EventIntent {
        athlete: part(athlete_id),
        intent: part(intent_id),
    }
}

/// The reservation for the library folder `folder_id` under `owner_id`.
pub fn library_folder(owner_id: &str, folder_id: i64) -> Resource {
    Resource::Folder {
        owner: part(owner_id),
        folder: positive(folder_id),
    }
}

/// The reservation for the library workout `workout_id` in folder `folder_id` under `owner_id`.
pub fn library_workout(owner_id: &str, folder_id: i64, workout_id: i64) -> Resource {
    Resource::Workout {
        owner: part(owner_id),
        folder: positive(folder_id),
        workout: positive(workout_id),
    }
}

/// A whole-plan operation covers the folder, all its workouts and linked events.
pub fn plan(owner_id: &str, folder_id: i64) -> Resource {
    Resource::Plan {
        owner: part(owner_id),
        folder: positive(folder_id),
    }
}

/// The reservation for the athlete's Run sport-settings record `settings_id`.
pub fn threshold(athlete_id: &str, settings_id: i64) -> Resource {
    Resource::Threshold {
        athlete: part(athlete_id),
        settings: positive(settings_id),
    }
}

/// The reservation for the athlete's availability span `first`..=`last`.
pub fn availability_span(athlete_id: &str, first: NaiveDate, last: NaiveDate) -> Resource {
    assert!(
        first <= last,
        "an availability span starts on or before it ends"
    );
    Resource::AvailabilitySpan {
        athlete: part(athlete_id),
        first,
        last,
    }
}

/// A stored reservation this build cannot read safely, where Kotlin's `parse` threw.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReservationError {
    /// The reservation as stored.
    pub reservation: String,
    /// What is wrong with it.
    pub reason: String,
}

impl std::fmt::Display for ReservationError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "unreadable write reservation {:?}: {}",
            self.reservation, self.reason
        )
    }
}

impl std::error::Error for ReservationError {}

/// Symmetric overlap of any two reservations, availability and threshold ones included. Total: a
/// typed [`Resource`] is always well formed, so this never errors — the fail-closed reading of a
/// *stored* reservation is [`conflicts_or_fail_closed`].
pub fn conflicts(first: &Resource, second: &Resource) -> bool {
    if matches!(first, Resource::Exclusive)
        || matches!(second, Resource::Exclusive)
        || first == second
    {
        return true;
    }
    if let (Some(a_event), Some(b_event)) = (event_key(first), event_key(second)) {
        if a_event == b_event {
            return true;
        }
    }
    if let (
        Resource::AvailabilitySpan {
            athlete: a_athlete,
            first: a_first,
            last: a_last,
        },
        Resource::AvailabilitySpan {
            athlete: b_athlete,
            first: b_first,
            last: b_last,
        },
    ) = (first, second)
    {
        if a_athlete == b_athlete {
            return a_first <= b_last && b_first <= a_last;
        }
    }
    let (Some(a_folder), Some(b_folder)) = (folder_key(first), folder_key(second)) else {
        return false;
    };
    if a_folder != b_folder {
        return false;
    }
    if matches!(first, Resource::Folder { .. } | Resource::Plan { .. })
        || matches!(second, Resource::Folder { .. } | Resource::Plan { .. })
    {
        return true;
    }
    workout_key(first).is_some() && workout_key(first) == workout_key(second)
}

/// [`conflicts`], failing closed: a reservation that cannot be read conflicts with everything, so a
/// corrupt stored write blocks overlapping work rather than letting it through.
pub fn conflicts_or_fail_closed(first: &str, second: &str) -> bool {
    match (decode(first), decode(second)) {
        (Ok(a), Ok(b)) => conflicts(&a, &b),
        _ => true,
    }
}

/// Kotlin's `conflicts(it, it)` validation of a stored reservation: its persisted form decodes.
pub fn validate(reservation: &str) -> Result<(), ReservationError> {
    decode(reservation).map(|_| ())
}

/// The persisted form of a reservation: the serde representation of [`Resource`].
pub fn encode(reservation: &Resource) -> String {
    serde_json::to_string(reservation).expect("a resource always serialises")
}

/// The persisted form read back. An unknown variant, malformed JSON or the old Kotlin string format
/// is a [`ReservationError`], never a quiet "no conflict".
pub fn decode(text: &str) -> Result<Resource, ReservationError> {
    serde_json::from_str(text).map_err(|source| ReservationError {
        reservation: text.to_string(),
        reason: source.to_string(),
    })
}

/// The `(athlete, event)` pair for an event-shaped resource, else `None` (Kotlin's `Resource.event`).
fn event_key(resource: &Resource) -> Option<(&str, i64)> {
    match resource {
        Resource::Event { athlete, event } | Resource::LinkedEvent { athlete, event, .. } => {
            Some((athlete, *event))
        }
        _ => None,
    }
}

/// The `(owner, folder)` pair this resource is scoped to, else `None` (Kotlin's `Resource.folder`).
fn folder_key(resource: &Resource) -> Option<(&str, i64)> {
    match resource {
        Resource::Folder { owner, folder }
        | Resource::Plan { owner, folder }
        | Resource::Workout { owner, folder, .. } => Some((owner, *folder)),
        Resource::LinkedEvent { owner, folder, .. } => Some((owner, *folder)),
        _ => None,
    }
}

/// The workout this resource names, else `None` (Kotlin's `Resource.workout`).
fn workout_key(resource: &Resource) -> Option<i64> {
    match resource {
        Resource::Workout { workout, .. } => Some(*workout),
        Resource::LinkedEvent { workout, .. } => Some(*workout),
        _ => None,
    }
}

/// `id` as a reservation id; a non-positive id is a construction bug, so it asserts.
fn positive(id: i64) -> i64 {
    assert!(id > 0, "a reservation id is positive");
    id
}

/// `value` as a reservation part; a blank part is a construction bug, so it asserts (Kotlin's
/// `encode` required every part to be not blank).
fn part(value: &str) -> String {
    assert!(
        !value.trim().is_empty(),
        "every reservation part is not blank"
    );
    value.to_string()
}

#[cfg(test)]
mod tests {
    use chrono::NaiveDate;

    use super::*;

    // Mirrors WriteReservationsTest.`folderPlanWorkoutAndLinkedEventOverlapOnlyWithinTheirSharedScope`.
    // Kotlin's `assertOverlap`/`assertSeparate` become local closures over `conflicts`.
    #[test]
    fn folder_plan_workout_and_linked_event_overlap_only_within_their_shared_scope() {
        let folder = library_folder("owner", 7);
        let plan = plan("owner", 7);
        let workout = library_workout("owner", 7, 42);
        let other_workout = library_workout("owner", 7, 43);
        let event = linked_calendar_event("runner", 99, "owner", 7, 42);
        let other_event = linked_calendar_event("runner", 100, "owner", 7, 43);
        let other_folder = library_folder("owner", 8);
        let other_owner = library_folder("other", 7);

        let assert_overlap = |first: &Resource, second: &Resource| {
            assert!(conflicts(first, second), "{first:?} vs {second:?}");
            assert!(conflicts(second, first), "{second:?} vs {first:?}");
        };
        let assert_separate = |first: &Resource, second: &Resource| {
            assert!(!conflicts(first, second), "{first:?} vs {second:?}");
            assert!(!conflicts(second, first), "{second:?} vs {first:?}");
        };

        for (first, second) in [
            (&folder, &workout),
            (&plan, &workout),
            (&folder, &event),
            (&plan, &event),
            (&workout, &event),
        ] {
            assert_overlap(first, second);
        }
        for (first, second) in [
            (&workout, &other_workout),
            (&workout, &other_event),
            (&event, &other_event),
            (&plan, &other_folder),
            (&plan, &other_owner),
        ] {
            assert_separate(first, second);
        }
        assert_overlap(&calendar_event("runner", 99), &event);
        assert_separate(&calendar_event("other", 99), &event);
    }

    // Mirrors WriteReservationsTest.`availabilityRangesAndOtherTargetsHaveScopedOverlap`.
    #[test]
    fn availability_ranges_and_other_targets_have_scoped_overlap() {
        let first = NaiveDate::from_ymd_opt(2027, 1, 1).expect("a valid date");
        let last = NaiveDate::from_ymd_opt(2027, 1, 3).expect("a valid date");
        let span = availability_span("runner", first, last);
        let assert_overlap = |first: &Resource, second: &Resource| {
            assert!(conflicts(first, second), "{first:?} vs {second:?}");
            assert!(conflicts(second, first), "{second:?} vs {first:?}");
        };
        let assert_separate = |first: &Resource, second: &Resource| {
            assert!(!conflicts(first, second), "{first:?} vs {second:?}");
            assert!(!conflicts(second, first), "{second:?} vs {first:?}");
        };
        assert_overlap(
            &span,
            &availability_span(
                "runner",
                last,
                NaiveDate::from_ymd_opt(2027, 1, 5).expect("a valid date"),
            ),
        );
        assert_separate(
            &span,
            &availability_span(
                "runner",
                NaiveDate::from_ymd_opt(2027, 1, 4).expect("a valid date"),
                NaiveDate::from_ymd_opt(2027, 1, 5).expect("a valid date"),
            ),
        );
        assert_separate(&span, &availability_span("other", first, last));
        let intent = event_intent("runner", "create");
        assert_overlap(&intent, &event_intent("runner", "create"));
        assert_separate(&intent, &event_intent("runner", "other"));
        assert_separate(&intent, &event_intent("other", "create"));
        // The local is named `threshold_reservation`: a local `threshold` would shadow the
        // `threshold` function the Kotlin `WriteReservations.threshold` mirrors.
        let threshold_reservation = threshold("runner", 12);
        assert_overlap(&threshold_reservation, &threshold("runner", 12));
        assert_separate(&threshold_reservation, &threshold("runner", 13));
        assert_separate(&threshold_reservation, &threshold("other", 12));
        assert_overlap(&Resource::Exclusive, &threshold_reservation);
        assert_separate(
            &Resource::PlanPrefs {
                plan: "7".to_string(),
            },
            &Resource::PlanPrefs {
                plan: "8".to_string(),
            },
        );
    }

    // K4's new test: typed reservations across local and remote kinds. A local preference partition
    // conflicts only by exact identity and never with a remote object, which has no shared
    // event/folder/workout key with it.
    #[test]
    fn local_partitions_overlap_only_by_exact_identity() {
        let athlete = Resource::AthletePrefs {
            athlete: "i900002".to_string(),
        };
        let other_athlete = Resource::AthletePrefs {
            athlete: "other".to_string(),
        };
        let plan_partition = Resource::PlanPrefs {
            plan: "7".to_string(),
        };
        let other_plan_partition = Resource::PlanPrefs {
            plan: "8".to_string(),
        };
        let display = Resource::DisplayPrefs;
        let folder = library_folder("owner", 7);

        let assert_overlap = |first: &Resource, second: &Resource| {
            assert!(conflicts(first, second), "{first:?} vs {second:?}");
            assert!(conflicts(second, first), "{second:?} vs {first:?}");
        };
        let assert_separate = |first: &Resource, second: &Resource| {
            assert!(!conflicts(first, second), "{first:?} vs {second:?}");
            assert!(!conflicts(second, first), "{second:?} vs {first:?}");
        };

        // The same local partition: identity conflict.
        assert_overlap(
            &athlete,
            &Resource::AthletePrefs {
                athlete: "i900002".to_string(),
            },
        );
        assert_overlap(&display, &Resource::DisplayPrefs);
        // A different local partition: separate.
        assert_separate(&athlete, &other_athlete);
        assert_separate(&plan_partition, &other_plan_partition);
        // Local vs remote: separate (no shared event/folder/workout key).
        assert_separate(&athlete, &folder);
        assert_separate(&plan_partition, &folder);
        assert_separate(&display, &folder);
    }

    /// An unknown persisted variant is corrupt: it fails to decode, and the fail-closed reading
    /// treats it as conflicting with everything, never as "no conflict" or a panic — where Kotlin's
    /// `parse` threw on a malformed reservation of a known kind.
    #[test]
    fn an_unknown_persisted_variant_fails_closed() {
        let workout = library_workout("owner", 7, 42);
        let encoded = encode(&workout);
        // A well-formed reservation round-trips through its persisted form.
        assert_eq!(workout, decode(&encoded).expect("decodes"));
        assert_eq!(Ok(()), validate(&encoded));
        // An unknown variant, malformed JSON or the old Kotlin string format are all corrupt.
        for corrupt in [
            r#"{"FutureReservation":{"athlete":"x"}}"#,
            r#"["availability-event","x"]"#,
            r#""availability-event:["x","1"]""#,
            "library-workout:not json",
            "",
        ] {
            assert!(decode(corrupt).is_err(), "{corrupt:?} decodes");
            assert!(validate(corrupt).is_err(), "{corrupt:?} validates");
            assert!(conflicts_or_fail_closed(corrupt, &encoded));
            assert!(conflicts_or_fail_closed(&encoded, corrupt));
        }
    }
}
