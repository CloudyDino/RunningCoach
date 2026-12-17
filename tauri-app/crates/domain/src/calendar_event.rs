//! A calendar event covering `date` through `last_date` inclusive; plan events carry the folder and
//! workout they were applied from — CalendarEvent.kt.

use chrono::NaiveDate;

use crate::workout_model::WorkoutDoc;

/// A calendar event covering `date` through `last_date` inclusive; plan events carry the folder and
/// workout they were applied from.
#[derive(Debug, Clone, PartialEq)]
pub struct CalendarEvent {
    pub id: i64,
    pub category: String,
    pub date: NaiveDate,
    pub name: String,
    pub plan_folder_id: Option<i64>,
    pub plan_workout_id: Option<i64>,
    /// Defaults to `date` (a single-day event).
    pub last_date: NaiveDate,
    pub description: Option<String>,
    /// intervals.icu `training_availability`, as sent; None when the event has none.
    pub training_availability: Option<String>,
    pub max_training_time_sec: Option<i32>,
    pub can_train_sports: Option<Vec<String>>,
    pub r#type: Option<String>,
    pub distance_m: Option<f64>,
    pub distance_target_m: Option<f64>,
    pub doc: Option<WorkoutDoc>,
    pub external_id: Option<String>,
}

impl CalendarEvent {
    /// `category` of a planned workout, as intervals.icu spells it.
    pub const WORKOUT: &'static str = "WORKOUT";

    /// `category` of the athlete's goal races, in priority order, as intervals.icu spells them
    /// (SPEC AC 150).
    pub const RACE_A: &'static str = "RACE_A";
    pub const RACE_B: &'static str = "RACE_B";
    pub const RACE_C: &'static str = "RACE_C";

    /// A new single-day event: `last_date` defaults to `date`, the optional fields to None. Set them
    /// with struct update, as the Kotlin named arguments do.
    pub fn new(
        id: i64,
        category: &str,
        date: NaiveDate,
        name: &str,
        plan_folder_id: Option<i64>,
        plan_workout_id: Option<i64>,
    ) -> CalendarEvent {
        CalendarEvent {
            id,
            category: category.to_string(),
            date,
            name: name.to_string(),
            plan_folder_id,
            plan_workout_id,
            last_date: date,
            description: None,
            training_availability: None,
            max_training_time_sec: None,
            can_train_sports: None,
            r#type: None,
            distance_m: None,
            distance_target_m: None,
            doc: None,
            external_id: None,
        }
    }
}
