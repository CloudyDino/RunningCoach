//! The desktop's English date presentation — EnglishDateFormat.kt.

use chrono::{Datelike, NaiveDate};

const MONTHS: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];
const WEEKDAYS: [&str; 7] = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];

/// Match the desktop's English `d MMM yyyy` date presentation.
pub fn format_english_date(date: NaiveDate) -> String {
    let year_of_era = if date.year() > 0 {
        date.year() as i64
    } else {
        1 - date.year() as i64
    };
    let year = format!("{year_of_era:04}");
    let month = MONTHS[date.month0() as usize];
    let day = date.day();
    let sign = if year_of_era > 9999 { "+" } else { "" };
    format!("{day} {month} {sign}{year}")
}

/// Match the desktop's English `EEE d MMM yyyy` date presentation.
pub fn format_english_weekday_date(date: NaiveDate) -> String {
    format!(
        "{} {}",
        WEEKDAYS[date.weekday().num_days_from_monday() as usize],
        format_english_date(date)
    )
}

/// Match the desktop's English `EEE d MMM` date presentation.
pub fn format_english_short_date(date: NaiveDate) -> String {
    format!(
        "{} {}",
        WEEKDAYS[date.weekday().num_days_from_monday() as usize],
        format_english_day_month(date)
    )
}

/// Match the desktop's English `d MMM` date presentation.
pub fn format_english_day_month(date: NaiveDate) -> String {
    format!("{} {}", date.day(), MONTHS[date.month0() as usize])
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn formats_match_desktop() {
        let date = d(2026, 11, 25);
        assert_eq!(format_english_date(date), "25 Nov 2026");
        assert_eq!(format_english_weekday_date(date), "Wed 25 Nov 2026");
        assert_eq!(format_english_short_date(date), "Wed 25 Nov");
        assert_eq!(format_english_day_month(date), "25 Nov");
    }

    #[test]
    fn years_outside_4_digits_get_a_prefix() {
        let future = d(10000, 1, 5);
        assert_eq!(format_english_date(future), "5 Jan +10000");
        let past = d(5, 3, 1);
        assert_eq!(format_english_date(past), "1 Mar 0005");
    }
}
