//! A race plan's non-blocking later-race note — LaterRaceNote.kt.

use chrono::{Duration, NaiveDate};

use crate::english_date_format::format_english_weekday_date;
use crate::graded_return::ReturnWindow;
use crate::later_race_date::later_race_date;

/// A race plan's non-blocking note that a return from time away runs into its peak and taper (SPEC AC 46), naming
/// `earliest_race_date`, the first race date on the race's weekday whose peak week starts after the return (AC 47).
#[derive(Debug, Clone, PartialEq)]
pub struct LaterRaceNote {
    pub earliest_race_date: NaiveDate,
}

impl LaterRaceNote {
    pub fn message(&self) -> String {
        format!(
            "Your return from time away runs into the peak and taper; consider a later race, on or after {}.",
            format_english_weekday_date(self.earliest_race_date)
        )
    }

    /// The note for a Race plan racing on `race_date`, whose peak week, the one before its taper weeks, is
    /// `peak_weeks_before_race` weeks before race week (SPEC AC 53), when any of `windows` overlaps that week, a
    /// taper week or race week (AC 46): an Away card's (AC 77).
    pub fn for_race(
        race_date: NaiveDate,
        peak_weeks_before_race: i32,
        windows: &[ReturnWindow],
    ) -> Option<LaterRaceNote> {
        let peak_monday = crate::calendar_math::monday_on_or_before(race_date)
            - Duration::weeks(peak_weeks_before_race as i64);
        LaterRaceNote::for_peak(race_date, peak_monday, windows)
    }

    pub(crate) fn for_peak(
        race_date: NaiveDate,
        peak_monday: NaiveDate,
        windows: &[ReturnWindow],
    ) -> Option<LaterRaceNote> {
        let date = later_race_date(race_date, peak_monday, windows)?;
        Some(LaterRaceNote {
            earliest_race_date: date,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::date_stretch::DateStretch;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn message_names_the_earliest_later_race() {
        let windows = [
            ReturnWindow {
                stretch: DateStretch::new(d(2027, 3, 10), d(2027, 3, 16)),
            },
            ReturnWindow {
                stretch: DateStretch::new(d(2027, 3, 24), d(2027, 3, 30)),
            },
        ];
        assert_eq!(
            LaterRaceNote::for_race(d(2027, 4, 11), 2, &windows).map(|n| n.message()),
            Some(
                "Your return from time away runs into the peak and taper; consider a later race, on or after Sun 2 May 2027."
                    .to_string()
            )
        );
    }
}
