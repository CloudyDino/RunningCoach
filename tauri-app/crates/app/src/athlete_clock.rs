//! Athlete-local dates from the interval's account timezone — `AthleteClock.kt`.

use chrono::{DateTime, NaiveDate, Utc};
use chrono_tz::Tz;

/// The athlete's local day at `instant`, or `None` when the IANA zone is missing or invalid.
pub fn athlete_date_at(timezone: Option<&str>, instant: DateTime<Utc>) -> Option<NaiveDate> {
    date_at(timezone, instant)
}

/// The athlete's local day, or the supplied device-local date for the same instant.
pub fn athlete_date_at_or_fallback(
    timezone: Option<&str>,
    instant: DateTime<Utc>,
    device_date: NaiveDate,
) -> NaiveDate {
    athlete_date_at(timezone, instant).unwrap_or(device_date)
}

fn date_at(timezone: Option<&str>, instant: DateTime<Utc>) -> Option<NaiveDate> {
    let zone: Tz = timezone?.parse().ok()?;
    Some(instant.with_timezone(&zone).date_naive())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn instant(text: &str) -> DateTime<Utc> {
        DateTime::parse_from_rfc3339(text)
            .expect("a valid instant")
            .with_timezone(&Utc)
    }

    fn date(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).expect("a valid date")
    }

    /// Mirrors `AthleteClockTest.athleteDateUsesIanaZoneAndDaylightSaving`.
    #[test]
    fn athlete_date_uses_iana_zone_and_daylight_saving() {
        let at = instant("2026-03-08T04:30:00Z");
        assert_eq!(
            athlete_date_at(Some("America/New_York"), at),
            Some(date(2026, 3, 7))
        );
        assert_eq!(
            athlete_date_at(Some("Pacific/Auckland"), at),
            Some(date(2026, 3, 8))
        );
        assert_eq!(
            athlete_date_at(Some("America/New_York"), instant("2026-03-08T07:30:00Z")),
            Some(date(2026, 3, 8))
        );
    }

    /// Mirrors `AthleteClockTest.missingOrInvalidZonesUseFallbackOnlyWhereRequested`.
    #[test]
    fn missing_or_invalid_zones_use_fallback_only_where_requested() {
        let at = instant("2026-03-08T04:30:00Z");
        let fallback = date(2026, 3, 7);
        for timezone in [None, Some(""), Some("Not/AZone")] {
            assert_eq!(athlete_date_at(timezone, at), None);
            assert_eq!(
                athlete_date_at_or_fallback(timezone, at, fallback),
                fallback
            );
        }
    }
}
