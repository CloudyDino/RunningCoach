//! A plan folder; `start_date` is None when intervals.icu stores none, ported from the `FolderSnapshot` data
//! class in `FolderCalendar.kt`.

use chrono::NaiveDate;

#[derive(Debug, Clone, PartialEq)]
pub struct FolderSnapshot {
    pub id: i64,
    pub name: String,
    pub start_date: Option<NaiveDate>,
    pub description: Option<String>,
    pub athlete_id: Option<String>,
    pub starting_ctl: Option<i32>,
    pub starting_atl: Option<i32>,
}
