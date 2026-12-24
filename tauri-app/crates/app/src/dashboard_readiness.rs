//! Readiness rows and copy from the current athlete's non-future wellness data.

use chrono::NaiveDate;
use runningcoach_domain::num::kotlin_round;
use runningcoach_domain::wellness::{wellness_series, WellnessRecord};
use runningcoach_domain::wellness_readiness::{
    self, MetricReading, NormalRange, RangePosition, Readiness, ReadinessVerdict, WellnessMetric,
    BASELINE_DAYS, MIN_BASELINE_VALUES, MIN_JUDGED, MIN_RECENT_VALUES, RECENT_DAYS,
};
use runningcoach_domain::workout_model::Zone;
use serde::{Deserialize, Serialize};

pub const DASHBOARD_READINESS_SCHEMA: u32 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
pub enum DashboardReadinessVerdict {
    Ready,
    Easier,
    Unknown,
}

impl From<ReadinessVerdict> for DashboardReadinessVerdict {
    fn from(value: ReadinessVerdict) -> Self {
        match value {
            ReadinessVerdict::Ready => Self::Ready,
            ReadinessVerdict::Easier => Self::Easier,
            ReadinessVerdict::Unknown => Self::Unknown,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadinessRow {
    pub title: String,
    pub value: String,
    pub band_start: f32,
    pub band_end: f32,
    pub marker: Option<f32>,
    pub worse: bool,
    pub trend: Vec<f64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadinessView {
    pub verdict: DashboardReadinessVerdict,
    pub title: String,
    pub detail: String,
    pub rows: Vec<ReadinessRow>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReadinessViewV1 {
    pub schema_version: u32,
    #[serde(flatten)]
    pub view: ReadinessView,
}

impl From<ReadinessView> for ReadinessViewV1 {
    fn from(view: ReadinessView) -> Self {
        Self {
            schema_version: DASHBOARD_READINESS_SCHEMA,
            view,
        }
    }
}

pub fn readiness_view(
    records: &[WellnessRecord],
    today: NaiveDate,
    today_zone: Option<Zone>,
) -> ReadinessView {
    let actual = records
        .iter()
        .filter(|record| record.date <= today)
        .cloned()
        .collect::<Vec<_>>();
    let series = wellness_series(&actual);
    let mut view = readiness_assessment(wellness_readiness::assess(&series, today), today_zone);
    for (row, metric) in view.rows.iter_mut().zip(wellness_readiness::ALL) {
        row.trend = series
            .iter()
            .find(|series| series.field == metric.key())
            .map(|series| {
                series
                    .points
                    .iter()
                    .filter(|(date, _)| {
                        *date >= today - chrono::Duration::days(13) && *date <= today
                    })
                    .map(|(_, value)| *value)
                    .collect()
            })
            .unwrap_or_default();
    }
    view
}

pub fn readiness_assessment(readiness: Readiness, today_zone: Option<Zone>) -> ReadinessView {
    ReadinessView {
        title: readiness_title(readiness.verdict, today_zone),
        detail: readiness_detail(&readiness),
        rows: readiness.readings.iter().map(readiness_row).collect(),
        verdict: readiness.verdict.into(),
    }
}

pub fn readiness_title(verdict: ReadinessVerdict, today_zone: Option<Zone>) -> String {
    match verdict {
        ReadinessVerdict::Easier => "Take it easier today".to_string(),
        ReadinessVerdict::Unknown => "Not enough wellness data".to_string(),
        ReadinessVerdict::Ready => match today_zone {
            None => "Ready to train".to_string(),
            Some(Zone::M) => "Ready for today's marathon-pace session".to_string(),
            Some(Zone::SubT) => "Ready for today's sub-threshold session".to_string(),
            Some(Zone::T) => "Ready for today's threshold session".to_string(),
            Some(Zone::I) => "Ready for today's interval session".to_string(),
            Some(Zone::R) => "Ready for today's repetition session".to_string(),
            Some(_) => "Ready for today's run".to_string(),
        },
    }
}

pub fn readiness_detail(readiness: &Readiness) -> String {
    if readiness.verdict == ReadinessVerdict::Unknown {
        return format!(
            "Readiness needs {MIN_RECENT_VALUES} of the last {RECENT_DAYS} days and \
             {MIN_BASELINE_VALUES} of the {BASELINE_DAYS} before them, for {MIN_JUDGED} \
             of {}.",
            join_and(
                &wellness_readiness::ALL
                    .iter()
                    .map(|metric| metric_name(*metric, false).to_string())
                    .collect::<Vec<_>>()
            )
        );
    }
    let judged = readiness
        .readings
        .iter()
        .filter(|reading| reading.position().is_some())
        .collect::<Vec<_>>();
    let no_recent = readiness
        .readings
        .iter()
        .filter(|reading| reading.recent.is_none())
        .map(|reading| reading.metric)
        .collect::<Vec<_>>();
    let no_range = readiness
        .readings
        .iter()
        .filter(|reading| reading.recent.is_some() && reading.range.is_none())
        .map(|reading| reading.metric)
        .collect::<Vec<_>>();
    let outside = judged
        .iter()
        .filter(|reading| reading.position() != Some(RangePosition::Within))
        .copied()
        .collect::<Vec<_>>();
    let within = judged
        .iter()
        .filter(|reading| reading.position() == Some(RangePosition::Within))
        .map(|reading| reading.metric)
        .collect::<Vec<_>>();
    let main = if readiness.verdict == ReadinessVerdict::Easier {
        format!(
            "{} your normal range.",
            join_and(
                &judged
                    .iter()
                    .filter(|reading| reading.worse())
                    .enumerate()
                    .map(|(index, reading)| outside_phrase(reading, index == 0))
                    .collect::<Vec<_>>()
            )
        )
    } else if outside.is_empty() && within.len() == wellness_readiness::ALL.len() {
        "All three are within your normal range.".to_string()
    } else if outside.is_empty() {
        format!(
            "{} are within your normal range.",
            join_and(
                &within
                    .iter()
                    .enumerate()
                    .map(|(index, metric)| metric_name(*metric, index == 0).to_string())
                    .collect::<Vec<_>>()
            )
        )
    } else {
        let mut text = format!(
            "{} your normal range",
            join_and(
                &outside
                    .iter()
                    .enumerate()
                    .map(|(index, reading)| outside_phrase(reading, index == 0))
                    .collect::<Vec<_>>()
            )
        );
        if !within.is_empty() {
            text.push_str(", ");
            text.push_str(&join_and(
                &within
                    .iter()
                    .map(|metric| metric_name(*metric, false).to_string())
                    .collect::<Vec<_>>(),
            ));
            text.push_str(" within it");
        }
        text.push('.');
        text
    };
    [
        Some(main),
        (!no_recent.is_empty()).then(|| {
            format!(
                "No recent {} data.",
                join_and(
                    &no_recent
                        .iter()
                        .map(|metric| metric_name(*metric, false).to_string())
                        .collect::<Vec<_>>()
                )
            )
        }),
        (!no_range.is_empty()).then(|| {
            format!(
                "Not enough history for a normal range of {}.",
                join_and(
                    &no_range
                        .iter()
                        .map(|metric| metric_name(*metric, false).to_string())
                        .collect::<Vec<_>>()
                )
            )
        }),
    ]
    .into_iter()
    .flatten()
    .collect::<Vec<_>>()
    .join(" ")
}

fn outside_phrase(reading: &&MetricReading, first: bool) -> String {
    format!(
        "{} is {}",
        metric_name(reading.metric, first),
        if reading.position() == Some(RangePosition::Above) {
            "above"
        } else {
            "below"
        }
    )
}

fn metric_name(metric: WellnessMetric, first: bool) -> &'static str {
    match (metric, first) {
        (WellnessMetric::Hrv, true) => "HRV",
        (WellnessMetric::Hrv, false) => "HRV",
        (WellnessMetric::RestingHr, true) => "Resting HR",
        (WellnessMetric::RestingHr, false) => "resting HR",
        (WellnessMetric::Sleep, true) => "Sleep",
        (WellnessMetric::Sleep, false) => "sleep",
    }
}

fn join_and(parts: &[String]) -> String {
    if parts.len() <= 1 {
        return parts.join("");
    }
    format!(
        "{} and {}",
        parts[..parts.len() - 1].join(", "),
        parts.last().expect("at least two parts")
    )
}

pub fn readiness_row(reading: &MetricReading) -> ReadinessRow {
    let (band_start, band_end, marker) = range_shares(reading.range.as_ref(), reading.recent);
    ReadinessRow {
        title: match reading.metric {
            WellnessMetric::Hrv => "HRV".to_string(),
            WellnessMetric::RestingHr => "Resting HR".to_string(),
            WellnessMetric::Sleep => "Sleep".to_string(),
        },
        value: reading
            .recent
            .map(|value| format_metric(reading.metric, value))
            .unwrap_or_else(|| "—".to_string()),
        band_start,
        band_end,
        marker,
        worse: reading.worse(),
        trend: Vec::new(),
    }
}

fn format_metric(metric: WellnessMetric, value: f64) -> String {
    match metric {
        WellnessMetric::Hrv => format!("{} ms", kotlin_round(value) as i64),
        WellnessMetric::RestingHr => format!("{} bpm", kotlin_round(value) as i64),
        WellnessMetric::Sleep => {
            let minutes = kotlin_round(value / 60.0) as i64;
            format!("{}h {:02}m", minutes / 60, minutes % 60)
        }
    }
}

pub fn range_shares(range: Option<&NormalRange>, value: Option<f64>) -> (f32, f32, Option<f32>) {
    let Some(range) = range else {
        return (0.0, 0.0, None);
    };
    let low = range.low.min(value.unwrap_or(range.low));
    let high = range.high.max(value.unwrap_or(range.high));
    let extent = high - low;
    let pad = if extent > 0.0 {
        extent * 0.6
    } else {
        (range.mean.abs() * 0.6).max(1.0)
    };
    let from = low - pad;
    let span = high + pad - from;
    let share = |point: f64| ((point - from) / span) as f32;
    (share(range.low), share(range.high), value.map(share))
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use super::*;

    #[test]
    fn future_records_do_not_affect_readiness() {
        let today = NaiveDate::from_ymd_opt(2027, 3, 3).unwrap();
        let records = (0..35)
            .map(|offset| {
                let date = today - chrono::Duration::days(34 - offset);
                WellnessRecord {
                    date,
                    values: HashMap::from([("hrv".to_string(), 60.0)]),
                }
            })
            .chain(std::iter::once(WellnessRecord {
                date: today + chrono::Duration::days(1),
                values: HashMap::from([("hrv".to_string(), 1.0)]),
            }))
            .collect::<Vec<_>>();
        let view = readiness_view(&records, today, Some(Zone::T));
        assert!(view.rows[0].value.contains("60 ms"));
    }

    #[test]
    fn range_rows_match_the_oracle_geometry_and_titles() {
        let (start, end, marker) = range_shares(
            Some(&NormalRange {
                mean: 50.0,
                low: 45.0,
                high: 55.0,
            }),
            Some(60.0),
        );
        assert!((start - 3.0 / 11.0).abs() < 1e-6);
        assert!((end - 19.0 / 33.0).abs() < 1e-6);
        assert_eq!(marker, Some(8.0 / 11.0));
    }
}
