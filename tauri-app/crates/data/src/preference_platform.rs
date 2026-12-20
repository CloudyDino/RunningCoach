//! Stored-preference platform seams (`PreferencePlatform.kt`).
//!
//! Kotlin's `nameBasedUuid` and `newAwayPeriodId` are `expect`/`actual`; both targets' actuals
//! reduce to one behaviour each (MD5-based UUID v3 and a random UUID v4), and the desktop and web
//! outputs were verified byte-identical, so both are pure functions here (DECISIONS batch 37).
//! `isValidStoredDate` parses with kotlinx-datetime's `LocalDate.Formats.ISO`; its parser is
//! ported from the 0.8.0 source rather than pulled as a crate.

use crate::encoding::md5;

/// The name-based UUID (version 3, MD5) Kotlin's `nameBasedUuid` derives from `seed`: the MD5
/// digest with the version and variant bits set, formatted `8-4-4-4-12` lowercase hex.
pub fn name_based_uuid(seed: &str) -> String {
    let mut bytes = md5(seed.as_bytes());
    bytes[6] = (bytes[6] & 0x0f) | 0x30;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    uuid_string(&bytes)
}

/// A fresh random version-4 UUID string, as Kotlin's `newAwayPeriodId` gives one.
pub fn new_away_period_id() -> String {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).expect("the platform CSPRNG is available on every target");
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    uuid_string(&bytes)
}

fn uuid_string(bytes: &[u8; 16]) -> String {
    let hex: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
    format!(
        "{}-{}-{}-{}-{}",
        &hex[0..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..32]
    )
}

/// Whether `date` reads as the ISO date `LocalDate.parse` accepts, exactly as kotlinx-datetime
/// 0.8.0's `LocalDate.Formats.ISO` parser does (ported from its source):
///
/// - the year is unsigned with exactly four digits, `-` with four to nine, or `+` with five to
///   nine, and within `LocalDate`'s range (-999999999..=999999999);
/// - then `-` with exactly two month digits (01..=12) and `-` with exactly two day digits that
///   form a real day of that month and year (proleptic-Gregorian leap years);
/// - and the whole input is consumed.
pub fn is_valid_stored_date(date: &str) -> bool {
    let bytes = date.as_bytes();
    let (negative, rest) = match bytes.first() {
        Some(b'-') => (true, &bytes[1..]),
        Some(b'+') => (false, &bytes[1..]),
        _ => (false, bytes),
    };
    let year_end = rest
        .iter()
        .position(|b| !b.is_ascii_digit())
        .unwrap_or(rest.len());
    let year_digits = &rest[..year_end];
    let year_len_ok = match bytes.first() {
        Some(b'-') => (4..=9).contains(&year_digits.len()),
        Some(b'+') => (5..=9).contains(&year_digits.len()),
        _ => year_digits.len() == 4,
    };
    if !year_len_ok || year_digits.is_empty() {
        return false;
    }
    let magnitude: i64 = match std::str::from_utf8(year_digits)
        .ok()
        .and_then(|digits| digits.parse().ok())
    {
        Some(magnitude) => magnitude,
        None => return false,
    };
    let year = if negative { -magnitude } else { magnitude };
    if !(-999_999_999..=999_999_999).contains(&year) {
        return false;
    }
    let tail = &rest[year_end..];
    if tail.len() != 6 || tail[0] != b'-' || tail[3] != b'-' {
        return false;
    }
    if !tail[1].is_ascii_digit()
        || !tail[2].is_ascii_digit()
        || !tail[4].is_ascii_digit()
        || !tail[5].is_ascii_digit()
    {
        return false;
    }
    let month = (tail[1] - b'0') as i32 * 10 + (tail[2] - b'0') as i32;
    let day = (tail[4] - b'0') as i32 * 10 + (tail[5] - b'0') as i32;
    (1..=12).contains(&month) && (1..=days_in_month(year, month)).contains(&day)
}

fn days_in_month(year: i64, month: i32) -> i32 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        _ => {
            if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 {
                29
            } else {
                28
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn name_based_uuid_matches_the_pinned_legacy_ids() {
        // PreferenceRecordsCommonTest.`legacyAwayIdsMatchDesktopForAsciiAndUnicode` pins these
        // through AwayPeriodRecord.stableId; the seeds are its exact interpolation, and the two
        // actuals (Java's UUID.nameUUIDFromBytes and the web's hand-rolled MD5) were verified
        // byte-identical on both seeds.
        assert_eq!(
            "ff67106b-2991-35f0-8984-8957d9478b3a",
            name_based_uuid("away-period:0:2027-04-01:2027-04-01:UNAVAILABLE:null:null"),
        );
        assert_eq!(
            "e9238994-b6e5-3254-b8e2-32d8d435cf39",
            name_based_uuid("away-period:4:2026-02-28:2026-03-02:LIMITED:45:Tréning"),
        );
        // The test's third assertion (a note with an unpaired surrogate derives the same id as
        // the same note with `?`) is structural in Rust: a `String` cannot hold an unpaired
        // surrogate, so both Kotlin inputs are the one Rust string.
    }

    #[test]
    fn fresh_ids_are_version_four_uuids() {
        // PreferenceRecordsCommonTest.`freshAwayIdsAreDistinctVersionFourUuids`, against the seam
        // itself rather than AwayPeriodRecord.newId().
        let ids: Vec<String> = (0..3).map(|_| new_away_period_id()).collect();
        assert!(ids.iter().all(|id| is_version_four_uuid(id)), "{ids:?}");
        let unique: std::collections::BTreeSet<&String> = ids.iter().collect();
        assert_eq!(ids.len(), unique.len());
    }

    /// `[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}`
    fn is_version_four_uuid(id: &str) -> bool {
        let groups: Vec<&str> = id.split('-').collect();
        groups.len() == 5
            && [8, 4, 4, 4, 12].iter().zip(&groups).all(|(len, group)| {
                group.len() == *len && group.bytes().all(|b| b.is_ascii_hexdigit())
            })
            && groups[2].starts_with('4')
            && matches!(groups[3].as_bytes()[0], b'8'..=b'b')
    }

    #[test]
    fn stored_dates_require_a_valid_iso_date() {
        // PreferenceRecordsCommonTest.`storedDatesRequireAValidIsoDate`
        for date in [
            "2024-02-29",
            "2026-12-31",
            "2000-02-29",
            "0000-01-01",
            "-0001-12-31",
            "+10000-01-01",
        ] {
            assert!(is_valid_stored_date(date), "{date}");
        }
        for date in [
            "2023-02-29",
            "1900-02-29",
            "2026-13-01",
            "2026-01-32",
            "2026-1-01",
            "10000-01-01",
            "",
        ] {
            assert!(!is_valid_stored_date(date), "{date}");
        }
    }

    #[test]
    fn shared_date_validation_preserves_desktop_parsing() {
        // StoredDateCompatibilityTest.`shared date validation preserves desktop parsing`: each
        // date against java.time.LocalDate.parse's outcome, which the Kotlin test asserts
        // isValidStoredDate matches.
        let dates = [
            "2024-02-29",
            "2023-02-29",
            "2000-02-29",
            "1900-02-29",
            "2026-01-01",
            "2026-1-01",
            "0000-01-01",
            "-0001-12-31",
            "+10000-01-01",
            "10000-01-01",
            "2026-01-01T00:00",
            "",
        ];
        let java_valid = [
            true, false, true, false, true, false, true, true, true, false, false, false,
        ];
        for (date, valid) in dates.iter().zip(java_valid) {
            assert_eq!(valid, is_valid_stored_date(date), "{date}");
        }
    }
}
