//! The scoped preference resources needed by one consistent read.

use chrono::{Days, NaiveDate};
use runningcoach_data::preferences_access::PreferenceResources;
use runningcoach_data::reservation::{Resource, ResourceSet};
use runningcoach_domain::calendar_span::{MAX_REPORT_AGE_DAYS, READ_LOOKBACK_DAYS};

use crate::write_reservations;

/// The analysis window starts this many days before the athlete's local today.
pub const ANALYSIS_EVENTS_BACK_DAYS: i64 = 28;
/// The analysis window ends this many days after the athlete's local today.
pub const ANALYSIS_EVENTS_AHEAD_DAYS: i64 = 366;

/// Resources on which an athlete's safety-history read depends.
pub fn preference_read_resources(
    athlete_id: &str,
    owner_id: Option<&str>,
    folder_id: Option<i64>,
) -> ResourceSet {
    preference_read_resources_for_plans(athlete_id, owner_id, folder_id)
}

/// The same consistent read, widened to every owner folder the current projection may expose.
pub fn preference_read_resources_for_plans(
    athlete_id: &str,
    owner_id: Option<&str>,
    folder_ids: impl IntoIterator<Item = i64>,
) -> ResourceSet {
    let mut resources = vec![PreferenceResources::athlete(athlete_id)];
    for folder_id in folder_ids {
        resources.push(PreferenceResources::plan(&folder_id.to_string()));
        resources.push(owner_id.map_or(Resource::Exclusive, |owner_id| {
            write_reservations::plan(owner_id, folder_id)
        }));
    }
    ResourceSet::new(resources)
}

/// Reservation covering every calendar day that the analysis read may inspect.
pub fn analysis_availability_reservation(athlete_id: &str, today: Option<NaiveDate>) -> Resource {
    let (first, last) = match today {
        Some(today) => (
            today
                .checked_sub_days(Days::new(
                    MAX_REPORT_AGE_DAYS.max(ANALYSIS_EVENTS_BACK_DAYS + READ_LOOKBACK_DAYS) as u64,
                ))
                .expect("the analysis lookback is within the supported date range"),
            today
                .checked_add_days(Days::new(ANALYSIS_EVENTS_AHEAD_DAYS as u64))
                .expect("the analysis horizon is within the supported date range"),
        ),
        None => (
            NaiveDate::from_ymd_opt(1, 1, 1).expect("the minimum date is valid"),
            NaiveDate::from_ymd_opt(9999, 12, 31).expect("the maximum date is valid"),
        ),
    };
    write_reservations::availability_span(athlete_id, first, last)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn athlete_and_plan_partitions_are_read_together() {
        let resources = preference_read_resources("runner", Some("owner"), Some(42));
        assert_eq!(resources.len(), 3);
        assert!(resources.contains(&PreferenceResources::athlete("runner")));
        assert!(resources.contains(&PreferenceResources::plan("42")));
        assert!(resources.contains(&write_reservations::plan("owner", 42)));
    }

    #[test]
    fn an_unknown_owner_fails_closed_for_a_plan_read() {
        let resources = preference_read_resources("runner", None, Some(42));
        assert!(resources.contains(&Resource::Exclusive));
    }

    #[test]
    fn an_athlete_read_does_not_reserve_another_plan() {
        let resources = preference_read_resources("runner", Some("owner"), None);
        assert_eq!(
            resources,
            ResourceSet::new([PreferenceResources::athlete("runner")])
        );
    }

    #[test]
    fn an_unknown_today_covers_every_supported_calendar_day() {
        assert_eq!(
            analysis_availability_reservation("runner", None),
            Resource::AvailabilitySpan {
                athlete: "runner".to_string(),
                first: NaiveDate::from_ymd_opt(1, 1, 1).unwrap(),
                last: NaiveDate::from_ymd_opt(9999, 12, 31).unwrap(),
            }
        );
    }

    #[test]
    fn a_known_today_covers_injury_and_event_lookbacks() {
        assert_eq!(
            analysis_availability_reservation("runner", NaiveDate::from_ymd_opt(2027, 3, 4)),
            Resource::AvailabilitySpan {
                athlete: "runner".to_string(),
                first: NaiveDate::from_ymd_opt(2017, 3, 6).unwrap(),
                last: NaiveDate::from_ymd_opt(2028, 3, 4).unwrap(),
            }
        );
    }
}
