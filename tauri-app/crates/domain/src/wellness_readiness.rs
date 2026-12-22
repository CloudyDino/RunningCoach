//! Readiness to train from HRV, resting heart rate and sleep — WellnessReadiness.kt.
//!
//! Each field's recent value is the mean of the last `RECENT_DAYS` days, today included; its normal
//! range is the mean of the `BASELINE_DAYS` days before them, less and plus one sample standard
//! deviation, at least the field's `minSpread`. App default (no book source).

use crate::num::KotlinSum;
use chrono::{Duration, NaiveDate};

use crate::wellness::WellnessSeries;

/// A wellness field readiness reads: its key in the intervals.icu wellness record, whether a lower
/// value is better, and [`min_spread`], the least half-width of its normal range in the field's unit
/// (ms, bpm, seconds), about the noise of a day's reading, so a steady baseline never narrows the
/// range to a point. App default (no book source).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum WellnessMetric {
    Hrv,
    RestingHr,
    Sleep,
}

/// The metrics in declaration order, as Kotlin's `WellnessMetric.entries` does.
pub const ALL: [WellnessMetric; 3] = [
    WellnessMetric::Hrv,
    WellnessMetric::RestingHr,
    WellnessMetric::Sleep,
];

impl WellnessMetric {
    /// The field's key in the intervals.icu wellness record.
    pub const fn key(&self) -> &'static str {
        match self {
            WellnessMetric::Hrv => "hrv",
            WellnessMetric::RestingHr => "restingHR",
            WellnessMetric::Sleep => "sleepSecs",
        }
    }

    /// Whether a lower value is better.
    pub const fn lower_is_better(&self) -> bool {
        match self {
            WellnessMetric::Hrv => false,
            WellnessMetric::RestingHr => true,
            WellnessMetric::Sleep => false,
        }
    }

    /// The least half-width of its normal range in the field's unit, about the noise of a day's
    /// reading, so a steady baseline never narrows the range to a point.
    pub const fn min_spread(&self) -> f64 {
        match self {
            WellnessMetric::Hrv => 3.0,
            WellnessMetric::RestingHr => 2.0,
            WellnessMetric::Sleep => 20.0 * 60.0,
        }
    }
}

/// The athlete's normal range of a wellness field: its baseline [`mean`] less and plus one standard
/// deviation, or the field's [`WellnessMetric::min_spread`] when that is wider.
#[derive(Debug, Clone, PartialEq)]
pub struct NormalRange {
    pub mean: f64,
    pub low: f64,
    pub high: f64,
}

/// Where a recent value sits against its [`NormalRange`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RangePosition {
    Below,
    Within,
    Above,
}

/// One field's reading: the mean of its [`recent`] values, its normal [`range`], each null without
/// enough values, and where the first sits in the second ([`position`], null unless both are known).
#[derive(Debug, Clone, PartialEq)]
pub struct MetricReading {
    pub metric: WellnessMetric,
    pub recent: Option<f64>,
    pub range: Option<NormalRange>,
}

impl MetricReading {
    /// Where the recent value sits in the normal range, null unless both are known.
    pub fn position(&self) -> Option<RangePosition> {
        let value = self.recent?;
        let r = self.range.as_ref()?;
        Some(if value < r.low {
            RangePosition::Below
        } else if value > r.high {
            RangePosition::Above
        } else {
            RangePosition::Within
        })
    }

    /// Whether the reading is outside its normal range on the worse side: HRV or sleep below it,
    /// resting HR above it.
    pub fn worse(&self) -> bool {
        self.position()
            == Some(if self.metric.lower_is_better() {
                RangePosition::Above
            } else {
                RangePosition::Below
            })
    }
}

/// The readiness verdict: ready to train as planned, take it easier, or not enough data to say.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ReadinessVerdict {
    Ready,
    Easier,
    Unknown,
}

/// The [`verdict`] and the [`readings`] it is read from, one per [`WellnessMetric`], in its order.
#[derive(Debug, Clone, PartialEq)]
pub struct Readiness {
    pub verdict: ReadinessVerdict,
    pub readings: Vec<MetricReading>,
}

/// Days, today included, whose mean is a field's recent value.
pub const RECENT_DAYS: i64 = 7;

/// Days before the recent ones whose mean and spread are a field's normal range.
pub const BASELINE_DAYS: i64 = 28;

/// Values a field needs in the recent days and in the baseline days to be judged.
pub const MIN_RECENT_VALUES: usize = 3;
pub const MIN_BASELINE_VALUES: usize = 14;

/// Fields that must be judged, none worse, for a READY verdict.
pub const MIN_JUDGED: usize = 2;

/// Readiness on `today` from `series`, intervals.icu's wellness fields by date: EASIER when any
/// judged field is outside its normal range on the worse side, else READY when at least `MIN_JUDGED`
/// fields are judged, else UNKNOWN. Values after `today` are ignored.
pub fn assess(series: &[WellnessSeries], today: NaiveDate) -> Readiness {
    let readings: Vec<MetricReading> = ALL
        .iter()
        .map(|&metric| {
            let points: &[(NaiveDate, f64)] = series
                .iter()
                .find(|s| s.field == metric.key())
                .map_or(&[], |s| s.points.as_slice());
            reading(metric, points, today)
        })
        .collect();
    let judged: Vec<&MetricReading> = readings.iter().filter(|r| r.position().is_some()).collect();
    let verdict = if judged.iter().any(|r| r.worse()) {
        ReadinessVerdict::Easier
    } else if judged.len() >= MIN_JUDGED {
        ReadinessVerdict::Ready
    } else {
        ReadinessVerdict::Unknown
    };
    Readiness { verdict, readings }
}

/// `metric`'s reading on `today` from its dated `points`: each half null without its minimum number
/// of values.
pub fn reading(
    metric: WellnessMetric,
    points: &[(NaiveDate, f64)],
    today: NaiveDate,
) -> MetricReading {
    let recent_from = today - Duration::days(RECENT_DAYS - 1);
    let baseline_from = recent_from - Duration::days(BASELINE_DAYS);
    let recent: Vec<f64> = points
        .iter()
        .filter(|(d, _)| *d >= recent_from && *d <= today)
        .map(|(_, v)| *v)
        .collect();
    let baseline: Vec<f64> = points
        .iter()
        .filter(|(d, _)| *d >= baseline_from && *d < recent_from)
        .map(|(_, v)| *v)
        .collect();
    MetricReading {
        metric,
        recent: if recent.len() >= MIN_RECENT_VALUES {
            Some(average(&recent))
        } else {
            None
        },
        range: if baseline.len() >= MIN_BASELINE_VALUES {
            Some(normal_range(&baseline, metric.min_spread()))
        } else {
            None
        },
    }
}

/// The mean of `values` less and plus their sample standard deviation, at least `min_spread`;
/// `values` has at least two.
fn normal_range(values: &[f64], min_spread: f64) -> NormalRange {
    let mean = average(values);
    let sd = (values.iter().map(|v| (v - mean) * (v - mean)).kotlin_sum()
        / (values.len() - 1) as f64)
        .sqrt();
    let spread = sd.max(min_spread);
    NormalRange {
        mean,
        low: mean - spread,
        high: mean + spread,
    }
}

/// Kotlin's `average()`: the sum over the count, in order.
fn average(values: &[f64]) -> f64 {
    values.iter().kotlin_sum() / values.len() as f64
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wellness::WellnessSeries;
    use chrono::Duration;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn today() -> NaiveDate {
        d(2027, 3, 3)
    }

    /// `days` days ending `last`, alternating `base` − `swing` and `base` + `swing`, so the spread is
    /// about `swing`.
    fn steady(base: f64, swing: f64, days: i64, last: NaiveDate) -> Vec<(NaiveDate, f64)> {
        (0..days)
            .map(|i| {
                let date = last - Duration::days(days - 1 - i);
                let value = base + if i % 2 == 0 { -swing } else { swing };
                (date, value)
            })
            .collect()
    }

    /// 28 baseline days around `base` ± `swing`, then the last 7 days at `recent`.
    fn series(field: &str, base: f64, swing: f64, recent: f64) -> WellnessSeries {
        let today = today();
        let recent_from = today - Duration::days(6);
        let mut points = steady(base, swing, 28, recent_from - Duration::days(1));
        for it in 0..7 {
            points.push((recent_from + Duration::days(it), recent));
        }
        WellnessSeries {
            field: field.to_string(),
            points,
        }
    }

    /// `count` values of `value` on the days ending `last`, one a day.
    fn days(count: i64, last: NaiveDate, value: f64) -> Vec<(NaiveDate, f64)> {
        (0..count)
            .map(|i| (last - Duration::days(i), value))
            .collect()
    }

    #[test]
    fn normal_range_uses_prior_baseline() {
        let today = today();
        let r = reading(
            WellnessMetric::Hrv,
            &series("hrv", 60.0, 5.0, 61.0).points,
            today,
        );

        let range = r.range.as_ref().expect("a range");
        assert!((range.mean - 60.0).abs() < 1e-9);
        // 28 values at ±5: the sample deviation is 5 × √(28 / 27).
        assert!((range.low - (60.0 - 5.0 * (28.0_f64 / 27.0).sqrt())).abs() < 1e-9);
        assert_eq!(r.recent, Some(61.0));
        assert_eq!(r.position(), Some(RangePosition::Within));
    }

    #[test]
    fn within_and_better_are_ready() {
        let today = today();
        let ready = assess(
            &[
                series("hrv", 60.0, 5.0, 61.0),
                series("restingHR", 48.0, 2.0, 48.0),
                series("sleepSecs", 27000.0, 1800.0, 27500.0),
            ],
            today,
        );
        assert_eq!(ready.verdict, ReadinessVerdict::Ready);
        assert_eq!(
            ready.readings.iter().map(|r| r.metric).collect::<Vec<_>>(),
            ALL.to_vec()
        );

        // HRV well above its range and resting HR well below are good signs, never a reason to ease off.
        let better = assess(
            &[
                series("hrv", 60.0, 5.0, 75.0),
                series("restingHR", 48.0, 2.0, 42.0),
            ],
            today,
        );
        assert_eq!(better.verdict, ReadinessVerdict::Ready);
        assert!(!better.readings.iter().any(|r| r.worse()));
    }

    #[test]
    fn worse_metric_needs_easier_training() {
        let today = today();
        // Each field's baseline, spread, and a recent value outside its range on the worse side.
        let fields: [(&str, (f64, f64), f64); 3] = [
            ("hrv", (60.0, 5.0), 50.0),
            ("restingHR", (48.0, 2.0), 53.0),
            ("sleepSecs", (27000.0, 1800.0), 24000.0),
        ];
        for (field, _, worse) in fields {
            let all: Vec<WellnessSeries> = fields
                .iter()
                .map(|(f, base, w)| {
                    let recent = if *f == field { *w } else { base.0 };
                    series(f, base.0, base.1, recent)
                })
                .collect();
            let readiness = assess(&all, today);
            assert_eq!(
                readiness.verdict,
                ReadinessVerdict::Easier,
                "{field} at {worse}"
            );
            let worse_keys: Vec<&str> = readiness
                .readings
                .iter()
                .filter(|r| r.worse())
                .map(|r| r.metric.key())
                .collect();
            assert_eq!(worse_keys, vec![field]);
        }
    }

    #[test]
    fn minimum_values_and_window_boundaries() {
        let today = today();
        let recent_from = today - Duration::days(6);
        let baseline = steady(60.0, 5.0, 28, recent_from - Duration::days(1));
        // 2 recent values give no recent value, 3 give their mean.
        assert_eq!(
            reading(
                WellnessMetric::Hrv,
                &[baseline.clone(), days(2, today, 60.0)].concat(),
                today
            )
            .recent,
            None
        );
        assert_eq!(
            reading(
                WellnessMetric::Hrv,
                &[baseline.clone(), days(3, today, 60.0)].concat(),
                today
            )
            .recent,
            Some(60.0)
        );
        // 13 baseline values give no range, 14 give one.
        let recent = days(7, today, 60.0);
        assert_eq!(
            reading(
                WellnessMetric::Hrv,
                &[baseline[15..].to_vec(), recent.clone()].concat(),
                today
            )
            .range,
            None
        );
        assert!(reading(
            WellnessMetric::Hrv,
            &[baseline[14..].to_vec(), recent.clone()].concat(),
            today
        )
        .range
        .is_some());
        // The baseline is exactly the 28 days before the recent ones: a value the day before them
        // changes nothing.
        let before = (recent_from - Duration::days(BASELINE_DAYS + 1), 500.0);
        assert_eq!(
            reading(
                WellnessMetric::Hrv,
                &[baseline.clone(), recent.clone()].concat(),
                today
            )
            .range,
            reading(
                WellnessMetric::Hrv,
                &[vec![before], baseline.clone(), recent.clone()].concat(),
                today
            )
            .range
        );

        let one = assess(&[series("hrv", 60.0, 5.0, 60.0)], today);
        assert_eq!(one.verdict, ReadinessVerdict::Unknown);
        assert_eq!(assess(&[], today).verdict, ReadinessVerdict::Unknown);

        // One judged field outside on the worse side is still a reason to take it easier.
        assert_eq!(
            assess(&[series("restingHR", 48.0, 2.0, 55.0)], today).verdict,
            ReadinessVerdict::Easier
        );
    }

    #[test]
    fn minimum_spread_prevents_overreaction() {
        let today = today();
        let recent_from = today - Duration::days(6);
        // Every baseline day at 48 bpm: no spread at all, so the range is 48 ± 2.
        let constant = days(28, recent_from - Duration::days(1), 48.0);
        let mut one_beat_more = days(6, today, 48.0);
        one_beat_more.push((recent_from, 49.0));
        let steady = reading(
            WellnessMetric::RestingHr,
            &[constant.clone(), one_beat_more.clone()].concat(),
            today,
        );
        assert_eq!(
            steady.range,
            Some(NormalRange {
                mean: 48.0,
                low: 46.0,
                high: 50.0
            })
        );
        assert_eq!(steady.position(), Some(RangePosition::Within));
        assert!(!steady.worse());
        // 20 days at 48 and 8 at 49 spread by about half a beat: still 2 bpm either side of the mean.
        let mut whole_beats = days(20, recent_from - Duration::days(1), 48.0);
        whole_beats.extend(days(8, recent_from - Duration::days(21), 49.0));
        let range = reading(
            WellnessMetric::RestingHr,
            &[whole_beats.clone(), one_beat_more.clone()].concat(),
            today,
        )
        .range
        .expect("a range");
        assert!((range.high - range.low - 4.0).abs() < 1e-9);
        // HRV keeps 3 ms and sleep 20 minutes either side.
        let mut hrv_points = days(28, recent_from - Duration::days(1), 60.0);
        hrv_points.extend(days(7, today, 60.0));
        let hrv = reading(WellnessMetric::Hrv, &hrv_points, today);
        assert_eq!(
            hrv.range,
            Some(NormalRange {
                mean: 60.0,
                low: 57.0,
                high: 63.0
            })
        );
        let sleep = days(28, recent_from - Duration::days(1), 27000.0);
        assert_eq!(
            reading(WellnessMetric::Sleep, &sleep, today).range,
            Some(NormalRange {
                mean: 27000.0,
                low: 25800.0,
                high: 28200.0
            })
        );
        // Past the floor, the range still says take it easier.
        let higher = days(7, today, 51.0);
        assert!(reading(
            WellnessMetric::RestingHr,
            &[constant, higher].concat(),
            today
        )
        .worse());
    }

    #[test]
    fn future_values_are_ignored() {
        let today = today();
        let mut s = series("hrv", 60.0, 5.0, 60.0);
        s.points.push((today + Duration::days(1), 10.0));
        let r = reading(WellnessMetric::Hrv, &s.points, today);
        assert_eq!(r.recent, Some(60.0));
        assert_eq!(r.position(), Some(RangePosition::Within));
    }

    #[test]
    fn leap_day_is_included_in_the_recent_window() {
        let date = d(2024, 3, 1);
        let points = vec![(d(2024, 2, 28), 50.0), (d(2024, 2, 29), 60.0), (date, 70.0)];
        assert_eq!(
            reading(WellnessMetric::Hrv, &points, date).recent,
            Some(60.0)
        );
    }
}
