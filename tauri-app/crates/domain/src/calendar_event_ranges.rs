//! Covered days of intervals.icu events, whose end timestamp is exclusive — CalendarEventRanges.kt.

use chrono::{Duration, NaiveDate};

use crate::calendar_event::CalendarEvent;

/// Raised where the Kotlin domain throws `IllegalArgumentException` (an unparseable end date).
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarEventRangesError(pub String);

const DATE_LENGTH: usize = 10;

/// The last day covered by an event starting `start` whose exclusive end is `end_date_local` (AC 21);
/// a missing or earlier end covers `start` alone. An end after midnight still covers its own day.
pub fn last_covered_day(
    start: NaiveDate,
    end_date_local: Option<&str>,
) -> Result<NaiveDate, CalendarEventRangesError> {
    let end_str = match end_date_local {
        None => return Ok(start),
        Some(s) => s,
    };
    let chars: Vec<char> = end_str.chars().collect();
    let date_part: String = chars.iter().take(DATE_LENGTH).collect();
    let end_date = NaiveDate::parse_from_str(&date_part, "%Y-%m-%d")
        .map_err(|_| CalendarEventRangesError(format!("Invalid date: {date_part}")))?;
    let rest: String = chars.iter().skip(DATE_LENGTH).collect();
    let midnight = rest.chars().all(|c| !('1'..='9').contains(&c));
    let covered = if midnight {
        end_date - Duration::days(1)
    } else {
        end_date
    };
    Ok(covered.max(start))
}

/// Events whose covered range overlaps `from` through `to`, inclusive. Borrows from `events`, as
/// Kotlin's filtered list holds the same objects.
pub fn overlapping(
    events: &[CalendarEvent],
    from: NaiveDate,
    to: NaiveDate,
) -> Vec<&CalendarEvent> {
    events
        .iter()
        .filter(|e| e.date <= to && e.last_date >= from)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `CalendarEventRangesTest.kt`.
    #[test]
    fn exclusive_midnight_ends_before_their_date_while_timed_ends_cover_their_date() {
        let start = d(2024, 2, 28);
        assert_eq!(last_covered_day(start, None).unwrap(), start);
        assert_eq!(
            last_covered_day(start, Some("2024-02-28T00:00:00")).unwrap(),
            start
        );
        assert_eq!(
            last_covered_day(start, Some("2024-02-29T00:00:00")).unwrap(),
            start
        );
        assert_eq!(
            last_covered_day(start, Some("2024-02-29T00:01:00")).unwrap(),
            d(2024, 2, 29)
        );
        assert_eq!(
            last_covered_day(start, Some("2024-03-01T00:00:00")).unwrap(),
            d(2024, 2, 29)
        );
        assert!(last_covered_day(start, Some("2024-02-30T00:00:00")).is_err());
    }

    #[test]
    fn overlap_includes_both_boundaries_and_excludes_events_outside() {
        let first = d(2027, 3, 10);
        let last = d(2027, 3, 20);
        let events = vec![
            CalendarEvent {
                last_date: first,
                ..CalendarEvent::new(1, "SICK", d(2027, 3, 1), "Sick", None, None)
            },
            CalendarEvent::new(2, "SICK", last, "Sick", None, None),
            CalendarEvent::new(3, "SICK", d(2027, 3, 9), "Sick", None, None),
            CalendarEvent::new(4, "SICK", d(2027, 3, 21), "Sick", None, None),
        ];
        assert_eq!(
            vec![1i64, 2],
            overlapping(&events, first, last)
                .iter()
                .map(|e| e.id)
                .collect::<Vec<_>>()
        );
    }
}
