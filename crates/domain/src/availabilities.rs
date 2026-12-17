//! Resolves intervals.icu training availability (SPEC D12) from plain spans; read-only, nothing here
//! is ever written — Availabilities.kt.

use std::collections::BTreeMap;

use chrono::{Duration, NaiveDate};

use crate::availability::{Availability, DayAvailability};
use crate::availability_rules;
use crate::calendar_span::CalendarSpan;

/// `date`'s availability: the most restrictive effective availability of the `spans` covering it,
/// NORMAL when none does (AC 11). A LIMITED day's cap is the smallest cap of the LIMITED spans covering
/// it, none when none has one (AC 13).
pub fn resolve(spans: &[CalendarSpan], date: NaiveDate) -> DayAvailability {
    let covering: Vec<&CalendarSpan> = spans.iter().filter(|s| s.covers(date)).collect();
    let availability = match covering.iter().map(|s| s.effective_availability()).max() {
        Some(availability) => availability,
        None => return DayAvailability::NORMAL,
    };
    let caps: Vec<i32> = covering
        .iter()
        .filter(|s| s.effective_availability() == Availability::Limited)
        .filter_map(|s| s.cap_sec)
        .collect();
    availability_rules::day(availability, caps.iter().min().copied())
}

/// Each date from `from` through `to` whose resolved availability is not NORMAL.
pub fn resolve_range(
    spans: &[CalendarSpan],
    from: NaiveDate,
    to: NaiveDate,
) -> BTreeMap<NaiveDate, DayAvailability> {
    let mut map = BTreeMap::new();
    let mut date = from;
    while date <= to {
        let resolved = resolve(spans, date);
        if resolved.availability != Availability::Normal {
            map.insert(date, resolved);
        }
        date += Duration::days(1);
    }
    map
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::span_kind::SpanKind;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn span(
        id: i64,
        kind: SpanKind,
        first: NaiveDate,
        last: NaiveDate,
        availability: Availability,
        cap_sec: Option<i32>,
    ) -> CalendarSpan {
        CalendarSpan {
            cap_sec,
            ..CalendarSpan::new(id, kind, first, last, "Span", None, availability)
        }
    }

    #[test]
    fn resolve_takes_the_most_restrictive_covering_span() {
        let sick = span(
            1,
            SpanKind::Sick,
            d(2027, 3, 1),
            d(2027, 3, 10),
            Availability::Unavailable,
            None,
        );
        let limited = span(
            2,
            SpanKind::Sick,
            d(2027, 3, 5),
            d(2027, 3, 15),
            Availability::Limited,
            Some(3600),
        );
        // 3 Mar: only the sick span covers, UNAVAILABLE.
        assert_eq!(
            resolve(&[sick.clone(), limited.clone()], d(2027, 3, 3)).availability,
            Availability::Unavailable
        );
        // 7 Mar: both cover; UNAVAILABLE is the most restrictive, and the cap stays off it.
        let both = resolve(&[sick, limited], d(2027, 3, 7));
        assert_eq!(both.availability, Availability::Unavailable);
        assert_eq!(both.cap_sec, None);
    }

    #[test]
    fn limited_day_cap_is_the_smallest_of_the_limited_spans() {
        let a = span(
            1,
            SpanKind::Sick,
            d(2027, 3, 1),
            d(2027, 3, 10),
            Availability::Limited,
            Some(3600),
        );
        let b = span(
            2,
            SpanKind::Sick,
            d(2027, 3, 1),
            d(2027, 3, 10),
            Availability::Limited,
            Some(1800),
        );
        let day = resolve(&[a, b], d(2027, 3, 5));
        assert_eq!(day.availability, Availability::Limited);
        assert_eq!(day.cap_sec, Some(1800));
    }

    #[test]
    fn resolve_range_keeps_only_non_normal_days() {
        let sick = span(
            1,
            SpanKind::Sick,
            d(2027, 3, 3),
            d(2027, 3, 4),
            Availability::Unavailable,
            None,
        );
        let range = resolve_range(&[sick], d(2027, 3, 1), d(2027, 3, 6));
        assert_eq!(range.len(), 2);
        assert!(range.contains_key(&d(2027, 3, 3)));
        assert!(range.contains_key(&d(2027, 3, 4)));
        assert!(!range.contains_key(&d(2027, 3, 2)));
    }
}
