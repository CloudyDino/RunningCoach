//! Whether a new plan is only written to the owner's library or also applied to the selected
//! athlete's calendar, and one replace prompt as it was raised.
//!
//! Mirrors Kotlin's `ReplaceToken.kt` (`CreateMode` + `ReplaceToken`). The Kotlin `require` in the
//! constructor's `init` block throws `IllegalArgumentException`; the Rust mirror asserts, because
//! it is a construction invariant rather than one of the mappings' fallible parse/lookup paths and
//! no mirrored test exercises the violation (see DECISIONS batch 39).

use std::collections::{BTreeMap, BTreeSet};

use chrono::NaiveDate;

/// Whether a new plan is only written to the owner's library or also applied to the selected
/// athlete's calendar.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CreateMode {
    CreateOnly,
    CreateAndApply,
}

/// One replace prompt as it was raised: the applied plan `plan_id` it named, the workout events it
/// counted for deleting, and the requested `replacement_start_date`. The private snapshot cannot be
/// changed through either the input or the returned set.
#[derive(Debug, Clone)]
pub struct ReplaceToken {
    plan_id: i64,
    confirmed_event_ids: BTreeSet<i64>,
    confirmed_event_dates: BTreeMap<i64, NaiveDate>,
    replacement_start_date: Option<NaiveDate>,
}

impl ReplaceToken {
    /// Kotlin's `internal constructor`; `event_dates` and `replacement_start_date` have Kotlin
    /// defaults (`emptyMap()` / `null`), which Rust spells as explicit arguments.
    pub fn new(
        plan_id: i64,
        event_ids: &BTreeSet<i64>,
        event_dates: &BTreeMap<i64, NaiveDate>,
        replacement_start_date: Option<NaiveDate>,
    ) -> ReplaceToken {
        assert!(
            event_dates.keys().all(|id| event_ids.contains(id)),
            "replace-token event dates name events the token did not count"
        );
        ReplaceToken {
            plan_id,
            confirmed_event_ids: event_ids.clone(),
            confirmed_event_dates: event_dates.clone(),
            replacement_start_date,
        }
    }

    pub fn plan_id(&self) -> i64 {
        self.plan_id
    }

    /// The confirmed event ids, a fresh snapshot each read.
    pub fn event_ids(&self) -> BTreeSet<i64> {
        self.confirmed_event_ids.clone()
    }

    /// The confirmed event dates, a fresh snapshot each read.
    pub fn event_dates(&self) -> BTreeMap<i64, NaiveDate> {
        self.confirmed_event_dates.clone()
    }

    pub fn replacement_start_date(&self) -> Option<NaiveDate> {
        self.replacement_start_date
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // Mirrors ReplaceTokenTest.`confirmed event IDs remain unchanged when source or returned set
    // is mutated`. Kotlin's `mutableSetOf(1L, 2L)` becomes a `BTreeSet`; its
    // `(token.eventIds as? MutableSet<Long>)?.add(4L)` becomes mutating the returned snapshot,
    // which in Rust is already a clone and cannot reach the token.
    #[test]
    fn confirmed_event_ids_remain_unchanged_when_source_or_returned_set_is_mutated() {
        let mut source: BTreeSet<i64> = [1, 2].into_iter().collect();
        let token = ReplaceToken::new(7, &source, &BTreeMap::new(), None);
        source.insert(3);
        let mut returned = token.event_ids();
        returned.insert(4);
        assert_eq!(token.event_ids(), BTreeSet::from([1, 2]));
    }
}
