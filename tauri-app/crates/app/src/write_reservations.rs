//! Durable write targets: a reservation string per object a write covers, and the overlap of two.
//!
//! Mirrors Kotlin's `WriteReservations.kt` (`object WriteReservations`). The constructors' `require`s
//! stay `assert!`s, as in [`crate::replace_token`]: they guard values the app builds itself. Every
//! read-path throw — a blank reservation, corrupt JSON, a wrong part count, a non-numeric or
//! non-canonical id, a bad or unordered date — is a [`ReservationError`] instead, never a panic and
//! never a quiet "no conflict": Kotlin's `conflicts` throws there, which fails closed (the browser
//! stores validate each reservation with `conflicts(it, it)`), so a caller treats an error as a
//! conflict ([`conflicts_or_fail_closed`]). Like the Kotlin, a value with no `:` or an unknown kind
//! is not a reservation this build reads and conflicts only with itself and `*`.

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

/// A stored reservation this build cannot read safely, where Kotlin's `conflicts` throws.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReservationError {
    /// The reservation as stored.
    pub reservation: String,
    /// What is wrong with it.
    pub reason: &'static str,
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

/// Symmetric overlap of any two reservations, availability and threshold ones included; an error,
/// as Kotlin throws, when either is blank or a malformed reservation of a known kind.
pub fn conflicts(first: &str, second: &str) -> Result<bool, ReservationError> {
    let a = parse(first)?;
    let b = parse(second)?;
    if first == "*" || second == "*" || first == second {
        return Ok(true);
    }
    let (Some(a), Some(b)) = (a, b) else {
        return Ok(false);
    };
    if let (Some(a_event), Some(b_event)) = (a.event(), b.event()) {
        if a_event == b_event {
            return Ok(true);
        }
    }
    if let (Some((a_first, a_last)), Some((b_first, b_last))) = (a.span, b.span) {
        if a.parts[0] == b.parts[0] {
            return Ok(a_first <= b_last && b_first <= a_last);
        }
    }
    let (Some(a_folder), Some(b_folder)) = (a.folder(), b.folder()) else {
        return Ok(false);
    };
    if a_folder != b_folder {
        return Ok(false);
    }
    if WHOLE_FOLDER.iter().any(|kind| a.kind == *kind)
        || WHOLE_FOLDER.iter().any(|kind| b.kind == *kind)
    {
        return Ok(true);
    }
    Ok(a.workout().is_some() && a.workout() == b.workout())
}

/// [`conflicts`], failing closed: a reservation that cannot be read conflicts with everything, so a
/// corrupt stored write blocks overlapping work rather than letting it through.
pub fn conflicts_or_fail_closed(first: &str, second: &str) -> bool {
    conflicts(first, second).unwrap_or(true)
}

/// Kotlin's `conflicts(it, it)` validation of a stored reservation.
pub fn validate(reservation: &str) -> Result<(), ReservationError> {
    conflicts(reservation, reservation).map(|_| ())
}

/// One parsed reservation: its kind and its parts, exactly as the Kotlin private `Resource`, with
/// an availability span's validated dates.
struct Resource {
    kind: String,
    parts: Vec<String>,
    span: Option<(NaiveDate, NaiveDate)>,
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

/// `value` as a [`Resource`]; None when it is not one this build reads (no separator or an unknown
/// kind), and an error where the Kotlin throws: a blank value, or a known kind with corrupt JSON,
/// the wrong parts, a non-canonical id or a bad date.
fn parse(value: &str) -> Result<Option<Resource>, ReservationError> {
    let fail = |reason| ReservationError {
        reservation: value.to_string(),
        reason,
    };
    if value.trim().is_empty() {
        return Err(fail("a reservation is blank"));
    }
    let Some(separator) = value.find(':') else {
        return Ok(None);
    };
    let kind = &value[..separator];
    let count = match kind {
        EVENT | INTENT | FOLDER | PLAN | THRESHOLD => 2,
        SPAN | WORKOUT => 3,
        LINKED_EVENT => 5,
        _ => return Ok(None),
    };
    let raw = &value[separator + 1..];
    let parts: Vec<String> =
        serde_json::from_str(raw).map_err(|_| fail("its parts are not a JSON list of strings"))?;
    if !(parts.len() == count
        && parts.iter().all(|part| !part.trim().is_empty())
        && encode(kind, &parts) == value)
    {
        return Err(fail(
            "it does not read back to the value it was parsed from",
        ));
    }
    let id =
        |part: &str| positive_id(part).ok_or_else(|| fail("an id is not positive and canonical"));
    let mut span = None;
    match kind {
        EVENT | THRESHOLD | FOLDER | PLAN => {
            id(&parts[1])?;
        }
        WORKOUT => {
            id(&parts[1])?;
            id(&parts[2])?;
        }
        LINKED_EVENT => {
            id(&parts[1])?;
            id(&parts[3])?;
            id(&parts[4])?;
        }
        SPAN => {
            let date = |part: &str| {
                NaiveDate::parse_from_str(part, "%Y-%m-%d")
                    .ok()
                    .filter(|d| d.to_string() == part)
                    .ok_or_else(|| fail("a span date is not a canonical date"))
            };
            let first = date(&parts[1])?;
            let last = date(&parts[2])?;
            if first > last {
                return Err(fail("a span ends before it starts"));
            }
            span = Some((first, last));
        }
        // Kotlin's `when` has no INTENT branch and no `else`: an availability-intent
        // reservation's parts are not numeric ids, so it is returned unvalidated.
        _ => {}
    }
    Ok(Some(Resource {
        kind: kind.to_string(),
        parts,
        span,
    }))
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

/// `requirePositive`: a positive id written canonically, else None (Kotlin throws).
fn positive_id(value: &str) -> Option<i64> {
    value
        .parse::<i64>()
        .ok()
        .filter(|id| *id > 0 && id.to_string() == value)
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
            assert!(conflicts(first, second).unwrap(), "{first} vs {second}");
            assert!(conflicts(second, first).unwrap(), "{second} vs {first}");
        };
        let assert_separate = |first: &str, second: &str| {
            assert!(!conflicts(first, second).unwrap(), "{first} vs {second}");
            assert!(!conflicts(second, first).unwrap(), "{second} vs {first}");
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
            assert!(conflicts(first, second).unwrap(), "{first} vs {second}");
            assert!(conflicts(second, first).unwrap(), "{second} vs {first}");
        };
        let assert_separate = |first: &str, second: &str| {
            assert!(!conflicts(first, second).unwrap(), "{first} vs {second}");
            assert!(!conflicts(second, first).unwrap(), "{second} vs {first}");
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

    /// Kotlin's `parse` throws on a malformed reservation of a known kind, so `conflicts(it, it)`
    /// rejects it and a store refuses the write. The port returns an error, and the fail-closed
    /// reading treats it as overlapping everything, never as "no conflict" or a panic.
    #[test]
    fn a_malformed_stored_reservation_is_an_error_and_fails_closed() {
        let workout = library_workout("owner", 7, 42);
        for corrupt in [
            "library-workout:not json",
            r#"library-workout:["owner","7"]"#,
            r#"library-workout:["owner","7","x"]"#,
            r#"library-workout:["owner","7","0"]"#,
            r#"library-workout:["owner","07","42"]"#,
            r#"library-workout:["owner","7","42"] "#,
            r#"linked-event:["runner","99","owner","7","-4"]"#,
            r#"availability-target:["runner","2027-01-05","2027-01-03"]"#,
            r#"availability-target:["runner","2027-1-3","2027-01-05"]"#,
            r#"availability-target:["runner","2027-02-30","2027-03-01"]"#,
            r#"plan:["owner"," "]"#,
            "",
            "   ",
        ] {
            assert!(validate(corrupt).is_err(), "{corrupt:?} validates");
            assert!(
                conflicts(corrupt, &workout).is_err(),
                "{corrupt:?} vs workout"
            );
            assert!(
                conflicts(&workout, corrupt).is_err(),
                "workout vs {corrupt:?}"
            );
            assert!(conflicts_or_fail_closed(corrupt, &workout));
            assert!(conflicts_or_fail_closed(&workout, corrupt));
        }
        // Not a reservation this build reads, as in Kotlin: no conflict, but no error either.
        assert_eq!(Ok(()), validate("preferences:plan:7"));
        assert_eq!(Ok(()), validate("*"));
        assert_eq!(Ok(false), conflicts("future-kind:[]", &workout));
        assert_eq!(Ok(()), validate(&workout));
    }
}
