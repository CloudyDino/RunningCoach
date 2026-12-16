//! Availability interpretation shared by calendar and plan inputs — AvailabilityRules.kt.

use crate::availability::{Availability, DayAvailability};
use crate::constants::RUN_TYPES;

/// A missing or unknown intervals.icu availability is UNAVAILABLE (AC 9). The match is on the enum's exact names,
/// case-sensitive: `"normal"` is UNAVAILABLE, as in Kotlin.
pub fn parse(value: Option<&str>) -> Availability {
    match value {
        Some("NORMAL") => Availability::Normal,
        Some("LIMITED") => Availability::Limited,
        Some("UNAVAILABLE") => Availability::Unavailable,
        _ => Availability::Unavailable,
    }
}

/// A LIMITED day with a non-empty sports list containing no running sport is UNAVAILABLE (AC 12).
pub fn effective(availability: Availability, can_train_sports: Option<&[String]>) -> Availability {
    if availability == Availability::Limited {
        if let Some(sports) = can_train_sports {
            if !sports.is_empty() && !sports.iter().any(|s| RUN_TYPES.contains(&s.as_str())) {
                return Availability::Unavailable;
            }
        }
    }
    availability
}

/// Keep a training-time cap only on a LIMITED day (AC 13).
pub fn day(availability: Availability, cap_sec: Option<i32>) -> DayAvailability {
    DayAvailability {
        availability,
        cap_sec: cap_sec.filter(|_| availability == Availability::Limited),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_is_case_sensitive_and_unknown_is_unavailable() {
        assert_eq!(parse(Some("NORMAL")), Availability::Normal);
        assert_eq!(parse(Some("LIMITED")), Availability::Limited);
        assert_eq!(parse(Some("UNAVAILABLE")), Availability::Unavailable);
        assert_eq!(parse(Some("normal")), Availability::Unavailable);
        assert_eq!(parse(Some("")), Availability::Unavailable);
        assert_eq!(parse(None), Availability::Unavailable);
    }

    #[test]
    fn effective_downgrades_limited_without_running() {
        let sports: Vec<String> = ["Ride".to_string(), "Walk".to_string()]
            .into_iter()
            .collect();
        assert_eq!(
            effective(Availability::Limited, Some(&sports)),
            Availability::Unavailable
        );
        let running: Vec<String> = ["Run".to_string()].into_iter().collect();
        assert_eq!(
            effective(Availability::Limited, Some(&running)),
            Availability::Limited
        );
        // An empty or missing list keeps LIMITED.
        assert_eq!(
            effective(Availability::Limited, Some(&[])),
            Availability::Limited
        );
        assert_eq!(
            effective(Availability::Limited, None),
            Availability::Limited
        );
        // Other availabilities pass through.
        assert_eq!(effective(Availability::Normal, None), Availability::Normal);
        assert_eq!(
            effective(Availability::Unavailable, Some(&running)),
            Availability::Unavailable
        );
    }

    #[test]
    fn cap_survives_only_on_limited() {
        assert_eq!(
            day(Availability::Limited, Some(3600)).cap_sec,
            Some(3600)
        );
        assert_eq!(day(Availability::Normal, Some(3600)).cap_sec, None);
        assert_eq!(day(Availability::Unavailable, Some(3600)).cap_sec, None);
        assert_eq!(day(Availability::Limited, None).cap_sec, None);
    }
}