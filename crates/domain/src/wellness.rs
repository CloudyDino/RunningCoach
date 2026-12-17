//! One day of wellness data and its series — Wellness.kt.

use std::collections::HashMap;

use chrono::NaiveDate;

/// One day of wellness data; `values` holds only the numeric fields present that day.
#[derive(Debug, Clone, PartialEq)]
pub struct WellnessRecord {
    pub date: NaiveDate,
    pub values: HashMap<String, f64>,
}

/// One wellness field's values by date, oldest first.
#[derive(Debug, Clone, PartialEq)]
pub struct WellnessSeries {
    pub field: String,
    pub points: Vec<(NaiveDate, f64)>,
}

/// One series per field present in any of `records`, sorted by field name (AC 3).
pub fn wellness_series(records: &[WellnessRecord]) -> Vec<WellnessSeries> {
    // Kotlin's sortedBy is stable, as Rust's sort_by_key is.
    let mut sorted: Vec<&WellnessRecord> = records.iter().collect();
    sorted.sort_by_key(|r| r.date);
    let mut fields: Vec<String> = sorted
        .iter()
        .flat_map(|r| r.values.keys().cloned())
        .collect();
    fields.sort();
    fields.dedup();
    fields
        .into_iter()
        .map(|field| {
            let points = sorted
                .iter()
                .filter_map(|r| r.values.get(&field).map(|v| (r.date, *v)))
                .collect();
            WellnessSeries { field, points }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `WellnessTest.kt`.
    #[test]
    fn records_become_sorted_series_without_missing_fields() {
        let monday = d(2027, 3, 1);
        let tuesday = d(2027, 3, 2);
        let records = vec![
            WellnessRecord {
                date: tuesday,
                values: HashMap::from([
                    ("sleepSecs".to_string(), 27000.0),
                    ("hrv".to_string(), 52.0),
                ]),
            },
            WellnessRecord {
                date: monday,
                values: HashMap::from([
                    ("restingHR".to_string(), 48.0),
                    ("hrv".to_string(), 50.0),
                    ("sleepScore".to_string(), 80.0),
                ]),
            },
            WellnessRecord {
                date: d(2027, 3, 3),
                values: HashMap::new(),
            },
        ];
        let series = wellness_series(&records);
        assert_eq!(
            vec!["hrv", "restingHR", "sleepScore", "sleepSecs"],
            series
                .iter()
                .map(|s| s.field.as_str())
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![(monday, 50.0), (tuesday, 52.0)],
            series[0].points
        );
    }
}