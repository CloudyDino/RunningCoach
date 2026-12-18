//! Places plan folders and planned events on the calendar — FolderCalendar.kt. The `FolderSnapshot`
//! data class lives in `folder_snapshot.rs`; this is the file's `FolderCalendar` sealed interface and
//! `CalendarMapper` object.

use chrono::{Datelike, Duration, NaiveDate, Weekday};

use crate::folder_snapshot::FolderSnapshot;
use crate::plan_workout::PlanWorkout;

/// A folder's workouts on the calendar, or why they cannot be dated.
#[derive(Debug, Clone, PartialEq)]
pub enum FolderCalendar {
    /// Each workout with its date, in folder order.
    Aligned {
        dated: Vec<(PlanWorkout, NaiveDate)>,
    },
    Misaligned {
        error: String,
    },
}

/// The weekday's name as kotlinx-datetime's `DayOfWeek` spells it in the misaligned message.
pub fn weekday_name(weekday: Weekday) -> &'static str {
    match weekday {
        Weekday::Mon => "MONDAY",
        Weekday::Tue => "TUESDAY",
        Weekday::Wed => "WEDNESDAY",
        Weekday::Thu => "THURSDAY",
        Weekday::Fri => "FRIDAY",
        Weekday::Sat => "SATURDAY",
        Weekday::Sun => "SUNDAY",
    }
}

/// `workouts` dated at `folder`'s start plus `day` (AC 5); a missing or non-Monday start dates none
/// (AC 6).
pub fn folder_calendar(folder: &FolderSnapshot, workouts: &[PlanWorkout]) -> FolderCalendar {
    match folder.start_date {
        None => FolderCalendar::Misaligned {
            error: format!("Folder '{}' ({}) has no start date", folder.name, folder.id),
        },
        Some(start) => {
            if start.weekday() != Weekday::Mon {
                FolderCalendar::Misaligned {
                    error: format!(
                        "Folder '{}' ({}) starts on {}, {}, not a Monday",
                        folder.name,
                        folder.id,
                        weekday_name(start.weekday()),
                        start
                    ),
                }
            } else {
                FolderCalendar::Aligned {
                    dated: workouts
                        .iter()
                        .map(|w| (w.clone(), start + Duration::days(w.day as i64)))
                        .collect(),
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn workouts() -> Vec<PlanWorkout> {
        vec![
            PlanWorkout {
                id: 1,
                folder_id: 9,
                day: 0,
                name: "Easy 3.0 mi".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 2,
                folder_id: 9,
                day: 10,
                name: "Long Run 8.0 mi".to_string(),
                description: None,
                doc: None,
            },
        ]
    }

    fn folder(start: Option<NaiveDate>) -> FolderSnapshot {
        FolderSnapshot {
            id: 9,
            name: "Spring".to_string(),
            start_date: start,
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    /// Mirrors `FolderCalendarTest.kt`.
    #[test]
    fn dates_workouts_from_monday_in_folder_order() {
        let workouts = workouts();
        let calendar = folder_calendar(&folder(Some(d(2027, 3, 1))), &workouts);
        assert_eq!(
            FolderCalendar::Aligned {
                dated: vec![
                    (workouts[0].clone(), d(2027, 3, 1)),
                    (workouts[1].clone(), d(2027, 3, 11)),
                ],
            },
            calendar
        );
    }

    #[test]
    fn rejects_missing_or_misaligned_start() {
        assert_eq!(
            FolderCalendar::Misaligned {
                error: "Folder 'Spring' (9) has no start date".to_string(),
            },
            folder_calendar(&folder(None), &workouts())
        );
        assert_eq!(
            FolderCalendar::Misaligned {
                error: "Folder 'Spring' (9) starts on TUESDAY, 2027-03-02, not a Monday"
                    .to_string(),
            },
            folder_calendar(&folder(Some(d(2027, 3, 2))), &workouts())
        );
    }
}
