//! Maps stored acknowledgements; legacy malformed entries are excluded, never partially applied —
//! DeviationMapping.kt.

use std::collections::BTreeMap;

use chrono::NaiveDate;
use runningcoach_data::preference_records::{AcceptedDeviationRecord, PlanRecord};
use runningcoach_domain::accepted_deviation::AcceptedDeviation;

/// The accepted deviations [record] stores (move SPEC AC 110), as the domain reads them; an entry
/// whose dates do not parse is left out rather than failing the record.
pub(crate) fn accepted_deviations(record: &PlanRecord) -> Vec<AcceptedDeviation> {
    record
        .accepted_deviations
        .iter()
        .filter_map(|r| {
            let date = r.date.parse::<NaiveDate>().ok()?;
            // Kotlin's `r.weekMonday?.let { parse it ?: return@mapNotNull null }`: a present but
            // unparseable monday excludes the entry, as an unparseable date does.
            let week_monday = match r.week_monday.as_deref() {
                Some(text) => Some(text.parse::<NaiveDate>().ok()?),
                None => None,
            };
            let targets = r
                .targets
                .iter()
                .map(|(workout_id, text)| {
                    text.parse::<NaiveDate>()
                        .ok()
                        .map(|date| (*workout_id, date))
                })
                .collect::<Option<BTreeMap<i64, NaiveDate>>>()?;
            Some(AcceptedDeviation {
                workout_id: r.workout_id,
                date,
                label: r.label.clone(),
                week_monday,
                reason: r.reason.clone(),
                targets,
            })
        })
        .collect()
}

/// [deviation] as a record stores it.
pub(crate) fn accepted_deviation_record(deviation: &AcceptedDeviation) -> AcceptedDeviationRecord {
    AcceptedDeviationRecord {
        workout_id: deviation.workout_id,
        date: deviation.date.format("%Y-%m-%d").to_string(),
        label: deviation.label.clone(),
        week_monday: deviation
            .week_monday
            .map(|monday| monday.format("%Y-%m-%d").to_string()),
        reason: deviation.reason.clone(),
        targets: deviation
            .targets
            .iter()
            .map(|(workout_id, date)| (*workout_id, date.format("%Y-%m-%d").to_string()))
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Mirrors `DeviationMappingTest.kt`.
    #[test]
    fn only_complete_valid_acknowledgements_survive_and_round_trip() {
        let accepted = AcceptedDeviationRecord {
            workout_id: 1,
            date: "2026-03-04".to_string(),
            label: "rule".to_string(),
            week_monday: Some("2026-03-02".to_string()),
            reason: "reason".to_string(),
            targets: indexmap::IndexMap::from([(2, "2026-03-05".to_string())]),
        };
        let record = PlanRecord {
            folder_id: 10,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "synthetic".to_string(),
            accepted_deviations: vec![
                accepted.clone(),
                AcceptedDeviationRecord {
                    date: "bad".to_string(),
                    ..accepted.clone()
                },
                AcceptedDeviationRecord {
                    week_monday: Some("bad".to_string()),
                    ..accepted.clone()
                },
                AcceptedDeviationRecord {
                    targets: indexmap::IndexMap::from([(2, "bad".to_string())]),
                    ..accepted.clone()
                },
            ],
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
