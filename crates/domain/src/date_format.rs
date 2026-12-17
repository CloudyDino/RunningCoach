//! English weekday, day and month, as used in suggestion text — DateFormat.kt.

use chrono::NaiveDate;

use crate::english_date_format::{format_english_short_date, format_english_weekday_date};

/// English weekday, day and month, as used in suggestion text.
pub fn format_short_date(date: NaiveDate) -> String {
    format_english_short_date(date)
}

/// English weekday, day, month and year, as used in date fields.
pub fn format_display_date(date: NaiveDate) -> String {
    format_english_weekday_date(date)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wrappers_delegate_to_the_english_formatters() {
        let date = NaiveDate::from_ymd_opt(2026, 11, 25).expect("a real date");
        assert_eq!(format_short_date(date), "Wed 25 Nov");
        assert_eq!(format_display_date(date), "Wed 25 Nov 2026");
    }
}
