//! Maps stored acknowledgements — DeviationMapping.kt. `NaiveDate` serde rejects malformed stored
//! dates before this layer, so every loaded acknowledgement is copied as a complete value.

use std::collections::BTreeMap;

use chrono::NaiveDate;
use runningcoach_data::preference_records::{AcceptedDeviationRecord, PlanRecord};
use runningcoach_domain::accepted_deviation::AcceptedDeviation;

/// The accepted deviations [record] stores (move SPEC AC 110), as the domain reads them.
pub(crate) fn accepted_deviations(record: &PlanRecord) -> Vec<AcceptedDeviation> {
    record
        .accepted_deviations
        .iter()
        .map(|r| AcceptedDeviation {
            workout_id: r.workout_id,
            date: r.date,
            label: r.label.clone(),
            week_monday: r.week_monday,
            reason: r.reason.clone(),
            targets: r
                .targets
                .iter()
                .map(|(workout_id, date)| (*workout_id, *date))
                .collect::<BTreeMap<i64, NaiveDate>>(),
        })
        .collect()
}

/// [deviation] as a record stores it.
pub(crate) fn accepted_deviation_record(deviation: &AcceptedDeviation) -> AcceptedDeviationRecord {
    AcceptedDeviationRecord {
        workout_id: deviation.workout_id,
        date: deviation.date,
        label: deviation.label.clone(),
        week_monday: deviation.week_monday,
        reason: deviation.reason.clone(),
        targets: deviation
            .targets
            .iter()
            .map(|(workout_id, date)| (*workout_id, *date))
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stored_date(text: &str) -> NaiveDate {
        text.parse().expect("a valid stored date")
    }

    /// Mirrors `DeviationMappingTest.kt`.
    #[test]
    fn valid_acknowledgements_round_trip() {
        let accepted = AcceptedDeviationRecord {
            workout_id: 1,
            date: stored_date("2026-03-04"),
            label: "rule".to_string(),
            week_monday: Some(stored_date("2026-03-02")),
            reason: "reason".to_string(),
            targets: indexmap::IndexMap::from([(2, stored_date("2026-03-05"))]),
        };
        let record = PlanRecord {
            folder_id: 10,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "synthetic".to_string(),
            accepted_deviations: vec![accepted.clone()],
            ..PlanRecord::default()
        };
        let mapped = accepted_deviations(&record);
        let mapped = match mapped.as_slice() {
            [deviation] => deviation,
            _ => panic!("a single mapped deviation"),
        };
        assert_eq!(
            mapped.targets.get(&2),
            Some(&NaiveDate::from_ymd_opt(2026, 3, 5).unwrap())
        );
        assert_eq!(accepted_deviation_record(mapped), accepted);
    }
}
