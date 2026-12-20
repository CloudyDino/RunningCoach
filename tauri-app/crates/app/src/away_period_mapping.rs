//! Maps stored away periods to stable negative calendar-span IDs — AwayPeriodMapping.kt.

use chrono::NaiveDate;
use runningcoach_data::preference_platform::name_based_uuid;
use runningcoach_data::preference_records::AwayPeriodRecord;
use runningcoach_domain::availability_rules;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::constants::SECONDS_PER_MINUTE;
use runningcoach_domain::span_kind::SpanKind;

use crate::MappingError;

/// The athlete's away [periods] as AWAY spans, in stored order, each with a negative id, which no
/// intervals.icu event has, taken from the period's stable id ([`AwayPeriodRecord::stable_id`]), so
/// it stays put through edits and other periods' adds and deletes; a period's max minutes become
/// its cap.
pub(crate) fn away_spans(periods: &[AwayPeriodRecord]) -> Result<Vec<CalendarSpan>, MappingError> {
    periods
        .iter()
        .enumerate()
        .map(|(index, period)| {
            Ok(CalendarSpan {
                cap_sec: period
                    .max_minutes
                    .map(|minutes| minutes * SECONDS_PER_MINUTE),
                ..CalendarSpan::new(
                    span_id(&period.stable_id(index as i32)),
                    SpanKind::Away,
                    parse_date(&period.first)?,
                    parse_date(&period.last)?,
                    "",
                    period.note.clone(),
                    availability_rules::parse(Some(period.availability.as_str())),
                )
            })
        })
        .collect()
}

/// `spanId(id)`: the period's stable id as a negative span id no intervals.icu event has — the high
/// 64 bits of its name-based UUID, cleared of their sign, minus one more.
fn span_id(id: &str) -> i64 {
    let uuid = name_based_uuid(id).replace('-', "");
    // Kotlin reads the first 16 hex digits as an unsigned long and reinterprets it as a signed one.
    let high_bits = u64::from_str_radix(&uuid[..16], 16).expect("16 hex digits") as i64;
    -1 - (high_bits & i64::MAX)
}

/// `LocalDate.parse`, as every stored date reads here.
fn parse_date(text: &str) -> Result<NaiveDate, MappingError> {
    text.parse::<NaiveDate>()
        .map_err(|_| MappingError::InvalidDate(text.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_domain::availability::Availability;

    /// Mirrors `AwayPeriodMappingTest.kt`.
    #[test]
    fn away_span_identity_matches_desktop_name_uuid_and_preserves_restrictions() {
        let period = AwayPeriodRecord {
            first: "2026-03-04".to_string(),
            last: "2026-03-06".to_string(),
            availability: "LIMITED".to_string(),
            max_minutes: Some(30),
            note: Some("Travel".to_string()),
            id: Some("synthetic".to_string()),
        };
        let spans = away_spans(std::slice::from_ref(&period)).expect("spans");
        let span = match spans.as_slice() {
            [span] => span,
            _ => panic!("a single span"),
        };
        assert_eq!(span.event_id, -6847362997700604601);
        assert_eq!(span.first, NaiveDate::from_ymd_opt(2026, 3, 4).unwrap());
        assert_eq!(span.last, NaiveDate::from_ymd_opt(2026, 3, 6).unwrap());
        assert_eq!(span.availability, Availability::Limited);
        assert_eq!(span.cap_sec, Some(1800));
        assert_eq!(span.note.as_deref(), Some("Travel"));
        let unicode = AwayPeriodRecord {
            id: Some("Away café 🏃".to_string()),
            ..period
        };
        let unicode_spans = away_spans(&[unicode]).expect("spans");
        let unicode_span = match unicode_spans.as_slice() {
            [span] => span,
            _ => panic!("a single span"),
        };
        assert_eq!(unicode_span.event_id, -545016702004835556);
    }
}
