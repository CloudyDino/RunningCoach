//! `parseDisplayDate` — the inverse of `formatDisplayDate` — DisplayDateParse.kt.
//!
//! Typed as a date: ISO `2026-12-01`, or `Tue 1 Dec 2026` with any weekday or none, in any letter case. It accepts
//! and resolves exactly what the desktop's java.time `parseDisplayDate` does: the ISO form strictly, and `d MMM yyyy`
//! as java.time's smart resolver does, which moves a day past the month's end to its last day (`31 Feb 2026` is 28 Feb).
//!
//! **Date-range deviation:** kotlinx-datetime's `LocalDate` spans years ±999999999, but chrono's `NaiveDate` only
//! spans ±262143, so an extreme year java.time accepts (e.g. `1 Jan +999999999`) reads as `None` here. Realistic
//! running dates are unaffected. See `docs/DECISIONS.md`.

use chrono::NaiveDate;

const ENGLISH_MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

/// Words in the shown form: weekday, day, month and year.
const DISPLAY_WORDS: usize = 4;

const YEAR_PAD: usize = 4;
const ISO_YEAR_MAX_DIGITS: usize = 10;
const FIELD_MAX_DIGITS: usize = 19;
const MAX_YEAR: i64 = 999_999_999;
const MAX_DAY: i32 = 31;

/// The characters java.util.regex's `\s` matches; JavaScript's `\s` also takes Unicode spaces, so it is spelled out.
fn is_java_whitespace(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\u{000B}' | '\u{000C}' | '\r')
}

/// Typed `text` as a date, the inverse of `formatDisplayDate`: ISO `2026-12-01`, or `Tue 1 Dec 2026` with any
/// weekday or none, in any letter case; None when it is neither.
pub fn parse_display_date(text: &str) -> Option<NaiveDate> {
    let trimmed = text.trim();
    if let Some(d) = parse_iso_date(trimmed) {
        return Some(d);
    }
    // The weekday is dropped, so editing the shown day never needs the weekday corrected as well.
    let words: Vec<&str> = trimmed
        .split(|c: char| is_java_whitespace(c))
        .filter(|w| !w.is_empty())
        .collect();
    let day_month_year: &[&str] = if words.len() == DISPLAY_WORDS {
        &words[1..]
    } else {
        &words
    };
    let joined = day_month_year.join(" ");
    parse_day_month_year(&joined)
}

/// java.time's `ISO_LOCAL_DATE`: a padded or signed year, two-digit month and day, resolved strictly.
fn parse_iso_date(text: &str) -> Option<NaiveDate> {
    let mut cursor = Cursor::new(text);
    let year = cursor.padded_year(ISO_YEAR_MAX_DIGITS)?;
    if !cursor.take('-') {
        return None;
    }
    let month = cursor.digits(2, 2)?.parse::<u32>().ok()?;
    if !cursor.take('-') {
        return None;
    }
    let day = cursor.digits(2, 2)?.parse::<u32>().ok()?;
    if !cursor.at_end() || !(-MAX_YEAR..=MAX_YEAR).contains(&year) {
        return None;
    }
    date_or_null(year as i32, month, day)
}

/// java.time's case-insensitive English `d MMM yyyy`, resolved smartly.
fn parse_day_month_year(text: &str) -> Option<NaiveDate> {
    let mut cursor = Cursor::new(text);
    // `d` reads up to 19 digits; a minus sign is read but no negative day is valid, and a plus sign is refused.
    if cursor.peek() == Some('-') {
        return None;
    }
    let day = small_value(&cursor.digits(1, FIELD_MAX_DIGITS)?);
    if !cursor.take(' ') {
        return None;
    }
    let month = cursor.month_name()?;
    if !cursor.take(' ') {
        return None;
    }
    // `yyyy` is the year of the era, which has no negative or zero value.
    let year = cursor.padded_year(FIELD_MAX_DIGITS)?;
    if !cursor.at_end() || !(1..=MAX_DAY).contains(&day) || !(1..=MAX_YEAR).contains(&year) {
        return None;
    }
    let last_day = month_length(year as i32, month);
    date_or_null(year as i32, month, i32::min(day, last_day) as u32)
}

/// `digits` as an Int when it is at most 31 or so; any larger value, however written, is out of range.
fn small_value(digits: &str) -> i32 {
    let significant = digits.trim_start_matches('0');
    if significant.len() > 2 {
        i32::MAX
    } else if significant.is_empty() {
        0
    } else {
        significant.parse::<i32>().unwrap_or(0)
    }
}

fn month_length(year: i32, month: u32) -> i32 {
    match month {
        2 => {
            if is_leap(year) {
                29
            } else {
                28
            }
        }
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

fn is_leap(year: i32) -> bool {
    year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
}

fn date_or_null(year: i32, month: u32, day: u32) -> Option<NaiveDate> {
    NaiveDate::from_ymd_opt(year, month, day)
}

/// Reads `text` left to right as java.time's strict parser does. Char-indexed (not byte-indexed) so it matches
/// kotlinx-datetime's `String` indexing for any input.
struct Cursor {
    chars: Vec<char>,
    at: usize,
}

impl Cursor {
    fn new(text: &str) -> Cursor {
        Cursor {
            chars: text.chars().collect(),
            at: 0,
        }
    }

    fn at_end(&self) -> bool {
        self.at == self.chars.len()
    }

    fn peek(&self) -> Option<char> {
        self.chars.get(self.at).copied()
    }

    fn take(&mut self, ch: char) -> bool {
        let matched = self.peek() == Some(ch);
        if matched {
            self.at += 1;
        }
        matched
    }

    /// Between `min` and `max` ASCII digits, as many as there are; None when fewer than `min`.
    fn digits(&mut self, min: usize, max: usize) -> Option<String> {
        let start = self.at;
        while self.at < self.chars.len()
            && self.at - start < max
            && self.chars[self.at].is_ascii_digit()
        {
            self.at += 1;
        }
        if self.at - start >= min {
            Some(self.chars[start..self.at].iter().collect())
        } else {
            self.at = start;
            None
        }
    }

    /// A year as java.time's `EXCEEDS_PAD` sign style reads it strictly: exactly four digits unsigned, a plus sign
    /// before more than four, a minus sign before at least four and not zero; None otherwise, or when its value
    /// cannot be a year.
    fn padded_year(&mut self, max: usize) -> Option<i64> {
        let sign = self.peek().filter(|c| *c == '+' || *c == '-');
        if sign.is_some() {
            self.at += 1;
        }
        let digits = self.digits(YEAR_PAD, max)?;
        let significant = digits.trim_start_matches('0');
        // More than ten significant digits is beyond any year, and would also overflow an i64 here.
        let value = if significant.len() > ISO_YEAR_MAX_DIGITS {
            i64::MAX
        } else if significant.is_empty() {
            0
        } else {
            significant.parse::<i64>().unwrap_or(i64::MAX)
        };
        match sign {
            None => (digits.len() == YEAR_PAD).then_some(value),
            Some('+') => (digits.len() > YEAR_PAD).then_some(value),
            Some('-') => {
                if value == 0 {
                    None
                } else {
                    Some(-value)
                }
            }
            Some(_) => None,
        }
    }

    /// An English three-letter month name in any letter case, as java.time compares text: its month number.
    fn month_name(&mut self) -> Option<u32> {
        for (index, name) in ENGLISH_MONTHS.iter().enumerate() {
            if self.at + name.chars().count() <= self.chars.len() {
                let matches = name
                    .chars()
                    .enumerate()
                    .all(|(i, nc)| same_letter(self.chars[self.at + i], nc));
                if matches {
                    self.at += name.chars().count();
                    return Some(index as u32 + 1);
                }
            }
        }
        None
    }
}

/// Case-insensitive letter equality, using Unicode case mapping (so `ſ` matches `s`), as java.time compares text.
fn same_letter(a: char, b: char) -> bool {
    a == b
        || a.to_uppercase().collect::<String>() == b.to_uppercase().collect::<String>()
        || a.to_lowercase().collect::<String>() == b.to_lowercase().collect::<String>()
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn typed_dates_read_as_the_desktop_reads_them() {
        let cases: &[(&str, NaiveDate)] = &[
            ("2026-12-01", d(2026, 12, 1)),
            (" 2024-02-29 ", d(2024, 2, 29)),
            ("-0001-06-15", d(-1, 6, 15)),
            ("+12026-12-01", d(12026, 12, 1)),
            ("Tue 1 Dec 2026", d(2026, 12, 1)),
            ("tue  1 dEC\t2026", d(2026, 12, 1)),
            ("Xyz 01 Dec 2026", d(2026, 12, 1)),
            ("Tuesday 1 Dec 2026", d(2026, 12, 1)),
            ("31 Feb 2026", d(2026, 2, 28)),
            ("31 Feb 2024", d(2024, 2, 29)),
            ("31 Apr 2026", d(2026, 4, 30)),
            ("1 ſep 2026", d(2026, 9, 1)),
        ];
        for (text, expected) in cases {
            assert_eq!(parse_display_date(text), Some(*expected), "{text}");
        }
    }

    #[test]
    fn texts_the_desktop_refuses_are_refused() {
        let cases: &[&str] = &[
            "",
            "garbage",
            "2026-02-29",
            "2026-02-31",
            "2026-1-01",
            "+2026-12-01",
            "12026-12-01",
            "0000-00-00",
            "-0000-01-01",
            "+1000000000-01-01",
            "32 Jan 2026",
            "0 Jan 2026",
            "+1 Jan 2026",
            "1 Jan 0000",
            "1 Jan 26",
            "1 Jan -2026",
            "1 Jan +2026",
            "1 Jan 12026",
            "1 Jan +1000000000",
            "1 Sept 2026",
            "Tue Wed 1 Dec 2026",
            "Tue\u{00A0}1 Dec 2026",
            "1\u{00A0}Dec 2026",
            "1 Dec 2026 extra",
            "Tue 1 Dec2026",
        ];
        for text in cases {
            assert_eq!(parse_display_date(text), None, "{text}");
        }
    }

    #[test]
    fn extreme_years_beyond_chronos_range_read_as_none() {
        // DEVIATION from the Kotlin oracle: java.time/kotlinx accept year 999999999, but chrono's NaiveDate only
        // spans ±262143, so these read as None here. See docs/DECISIONS.md.
        assert_eq!(parse_display_date("+999999999-12-31"), None);
        assert_eq!(parse_display_date("1 Jan +999999999"), None);
    }
}
