//! Durable write targets: a reservation string per object a write covers, and the overlap of two.
//!
//! Mirrors Kotlin's `WriteReservations.kt` (`object WriteReservations`). Its `require`s become
//! `assert!`s, as in [`crate::replace_token`]: they guard construction invariants, and no mirrored
//! test exercises a violation. Its read-path throws — a `Json.decodeFromString` on corrupt text, a
//! `toLong` on a non-numeric part, a `LocalDate.parse` on a bad date — become a None read (the
//! reservation simply does not parse, so it conflicts with nothing), because a pure mapping should
//! not panic on corrupt input and no mirrored test exercises one; see DECISIONS batch 39.

use chrono::NaiveDate;

const EVENT: &str = "availability-event";
const LINKED_EVENT: &str = "linked-event";
const INTENT: &str = "availability-intent";
const FOLDER: &str = "library-folder";
const WORKOUT: &str = "library-workout";
const PLAN: &str = "plan";
const THRESHOLD: &str = "sport-settings";
const SPAN: &str = "availability-target";
/// Kotlin's `private val WHOLE_FOLDER = setOf(FOLDER, PLAN)`.
const WHOLE_FOLDER: [&str; 2] = [FOLDER, PLAN];

/// The reservation for one athlete's calendar event `event_id`.
pub fn calendar_event(athlete_id: &str, event_id: i64) -> String {
    encode(EVENT, &[athlete_id.to_string(), positive(event_id)])
}

/// The reservation for one athlete's calendar event `event_id`, which carries the plan link
/// `owner_id`/`folder_id`/`workout_id` so a write to any of them conflicts.
pub fn linked_calendar_event(
    athlete_id: &str,
    event_id: i64,
    owner_id: &str,
    folder_id: i64,
    workout_id: i64,
) -> String {
    encode(
        LINKED_EVENT,
        &[
            athlete_id.to_string(),
            positive(event_id),
            owner_id.to_string(),
            positive(folder_id),
            positive(workout_id),
        ],
    )
}

/// The reservation for one athlete's write of intent `intent_id`.
pub fn event_intent(athlete_id: &str, intent_id: &str) -> String {
    encode(INTENT, &[athlete_id.to_string(), intent_id.to_string()])
}

/// The reservation for the library folder `folder_id` under `owner_id`.
pub fn library_folder(owner_id: &str, folder_id: i64) -> String {
    encode(FOLDER, &[owner_id.to_string(), positive(folder_id)])
}

/// The reservation for the library workout `workout_id` in folder `folder_id` under `owner_id`.
pub fn library_workout(owner_id: &str, folder_id: i64, workout_id: i64) -> String {
    encode(
        WORKOUT,
        &[
            owner_id.to_string(),
            positive(folder_id),
            positive(workout_id),
        ],
    )
}

/// A whole-plan operation covers the folder, all its workouts and linked events.
pub fn plan(owner_id: &str, folder_id: i64) -> String {
    encode(PLAN, &[owner_id.to_string(), positive(folder_id)])
}

/// The reservation for the athlete's Run sport-settings record `settings_id`.
pub fn threshold(athlete_id: &str, settings_id: i64) -> String {
    encode(THRESHOLD, &[athlete_id.to_string(), positive(settings_id)])
}

/// The reservation for the athlete's availability span `first`..=`last`.
pub fn availability_span(athlete_id: &str, first: NaiveDate, last: NaiveDate) -> String {
    assert!(
        first <= last,
        "an availability span starts on or before it ends"
    );
    encode(
        SPAN,
        &[athlete_id.to_string(), first.to_string(), last.to_string()],
    )
}

/// Symmetric overlap of any two reservations, availability and threshold ones included.
pub fn conflicts(first: &str, second: &str) -> bool {
    assert!(
        !first.trim().is_empty() && !second.trim().is_empty(),
        "two reservations to compare are not blank"
    );
    let a = parse(first);
    let b = parse(second);
    if first == "*" || second == "*" || first == second {
        return true;
    }
    let (Some(a), Some(b)) = (a, b) else {
        return false;
    };
    if let (Some(a_event), Some(b_event)) = (a.event(), b.event()) {
        if a_event == b_event {
            return true;
        }
    }
    if a.kind == SPAN && b.kind == SPAN && a.parts[0] == b.parts[0] {
        // parse validated both spans' dates, so re-reading them cannot fail.
        let a_first = NaiveDate::parse_from_str(&a.parts[1], "%Y-%m-%d")
            .expect("parse validated the span dates");
        let a_last = NaiveDate::parse_from_str(&a.parts[2], "%Y-%m-%d")
            .expect("parse validated the span dates");
        let b_first = NaiveDate::parse_from_str(&b.parts[1], "%Y-%m-%d")
            .expect("parse validated the span dates");
        let b_last = NaiveDate::parse_from_str(&b.parts[2], "%Y-%m-%d")
            .expect("parse validated the span dates");
        return a_first <= b_last && b_first <= a_last;
    }
    let (Some(a_folder), Some(b_folder)) = (a.folder(), b.folder()) else {
        return false;
    };
    if a_folder != b_folder {
        return false;
    }
    if WHOLE_FOLDER.iter().any(|kind| a.kind == *kind)
        || WHOLE_FOLDER.iter().any(|kind| b.kind == *kind)
    {
        return true;
    }
    a.workout().is_some() && a.workout() == b.workout()
}

/// One parsed reservation: its kind and its parts, exactly as the Kotlin private `Resource`.
struct Resource {
    kind: String,
    parts: Vec<String>,
}

impl Resource {
    /// The `(athlete, event)` pair for an event-shaped reservation, else None.
    fn event(&self) -> Option<(&str, &str)> {
        if self.kind == EVENT || self.kind == LINKED_EVENT {
            Some((self.parts[0].as_str(), self.parts[1].as_str()))
        } else {
            None
        }
    }

    /// The `(owner, folder)` pair this reservation is scoped to, else None.
    fn folder(&self) -> Option<(&str, &str)> {
        match self.kind.as_str() {
            FOLDER | PLAN | WORKOUT => Some((self.parts[0].as_str(), self.parts[1].as_str())),
            LINKED_EVENT => Some((self.parts[2].as_str(), self.parts[3].as_str())),
            _ => None,
        }
    }

    /// The workout this reservation names, else None.
    fn workout(&self) -> Option<&str> {
        match self.kind.as_str() {
            WORKOUT => Some(self.parts[2].as_str()),
            LINKED_EVENT => Some(self.parts[4].as_str()),
            _ => None,
        }
    }
}

/// `value` as a [`Resource`], or None when it is not one this build reads: no separator, an
/// unknown kind, or — unlike the Kotlin, which throws — corrupt JSON, a non-numeric id or a bad
/// date inside an otherwise well-formed reservation.
fn parse(value: &str) -> Option<Resource> {
    let separator = value.find(':')?;
    let kind = &value[..separator];
    let count = match kind {
        EVENT | INTENT | FOLDER | PLAN | THRESHOLD => 2,
        SPAN | WORKOUT => 3,
        LINKED_EVENT => 5,
        _ => return None,
    };
    let raw = &value[separator + 1..];
    let parts: Vec<String> = serde_json::from_str(raw).ok()?;
    assert!(
        parts.len() == count
            && parts.iter().all(|part| !part.trim().is_empty())
            && encode(kind, &parts) == value,
        "a reservation reads back to the value it was parsed from"
    );
    match kind {
        EVENT | THRESHOLD => {
            positive_id(&parts[1])?;
        }
        FOLDER | PLAN => {
            positive_id(&parts[1])?;
        }
        WORKOUT => {
            positive_id(&parts[1])?;
            positive_id(&parts[2])?;
        }
        LINKED_EVENT => {
            positive_id(&parts[1])?;
            positive_id(&parts[3])?;
            positive_id(&parts[4])?;
        }
        SPAN => {
            let first = NaiveDate::parse_from_str(&parts[1], "%Y-%m-%d").ok()?;
            let last = NaiveDate::parse_from_str(&parts[2], "%Y-%m-%d").ok()?;
            assert!(
                first <= last && first.to_string() == parts[1] && last.to_string() == parts[2],
                "a span's dates are canonical and ordered"
            );
        }
        // Kotlin's `when` has no INTENT branch and no `else`: an availability-intent
        // reservation's parts are not numeric ids, so it is returned unvalidated.
        INTENT => {}
        _ => unreachable!("the count match above admitted only the kinds handled here"),
    }
    Some(Resource {
        kind: kind.to_string(),
        parts,
    })
}

/// `kind:` plus `parts` as a JSON list of strings, as the Kotlin `encode` writes it.
fn encode(kind: &str, parts: &[String]) -> String {
    assert!(
        parts.iter().all(|part| !part.trim().is_empty()),
        "every reservation part is not blank"
    );
    format!(
        "{kind}:{}",
        serde_json::to_string(parts).expect("a list of strings always serialises")
    )
}

/// `id` as a reservation part; a non-positive id is a construction bug, so it asserts.
fn positive(id: i64) -> String {
    assert!(id > 0, "a reservation id is positive");
    id.to_string()
}

/// `requirePositive`: a positive, canonical id part. A part that is not a number at all reads as
/// None (the Kotlin `toLong` throws); the positivity and canonical-form checks are invariants and
/// assert.
fn positive_id(value: &str) -> Option<i64> {
    let id: i64 = value.parse().ok()?;
    assert!(
        id > 0 && id.to_string() == value,
        "a reservation id is positive and canonical"
    );
    Some(id)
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

        let assert_overlap = |first: &str, second: &str| {
            assert!(conflicts(first, second), "{first} vs {second}");
            assert!(conflicts(second, first), "{second} vs {first}");
        };
        let assert_separate = |first: &str, second: &str| {
            assert!(!conflicts(first, second), "{first} vs {second}");
            assert!(!conflicts(second, first), "{second} vs {first}");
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
        let assert_overlap = |first: &str, second: &str| {
            assert!(conflicts(first, second), "{first} vs {second}");
            assert!(conflicts(second, first), "{second} vs {first}");
        };
        let assert_separate = |first: &str, second: &str| {
            assert!(!conflicts(first, second), "{first} vs {second}");
            assert!(!conflicts(second, first), "{second} vs {first}");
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
        assert_overlap("*", &threshold_reservation);
        assert_separate("preferences:plan:7", "preferences:plan:8");
    }
}
