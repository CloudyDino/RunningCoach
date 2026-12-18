//! The resolved availability a plan is built around — PlanAvailability.kt.
//!
//! The `around` companion (which resolves availability from `CalendarSpan`s) was deferred to the calendar port;
//! it needs `CalendarSpan`, `Availabilities.resolveRange` and `GradedReturn.window`, all of which are now
//! ported, so it lives here too. The struct and its four query methods are self-contained. See
//! `docs/MIGRATION.md`.

use chrono::{Duration, NaiveDate};
use std::collections::HashMap;

use crate::availabilities;
use crate::availability::{Availability, DayAvailability};
use crate::calendar_span::CalendarSpan;
use crate::date_stretch::{stretches_of, DateStretch};
use crate::graded_return;

/// `days` holds every plan date that is not NORMAL, and `earlier_stretches` the days before the start date of the
/// away stretches whose return window reaches it, or that run on into the plan. `earlier_v_pre` is the V_pre of an
/// earlier stretch, by its first day, where its caller knows it from before the plan (a realigned plan's, AC 135);
/// any other stretch's comes from the plan's own weeks (AC 35).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct PlanAvailability {
    pub days: HashMap<NaiveDate, DayAvailability>,
    pub earlier_stretches: Vec<DateStretch>,
    pub earlier_v_pre: HashMap<NaiveDate, f64>,
}

impl PlanAvailability {
    /// The empty availability (Kotlin's `PlanAvailability.NONE`).
    pub fn none() -> PlanAvailability {
        PlanAvailability::default()
    }

    pub fn at(&self, date: NaiveDate) -> DayAvailability {
        self.days
            .get(&date)
            .copied()
            .unwrap_or(DayAvailability::NORMAL)
    }

    /// The maximal runs of consecutive UNAVAILABLE `days` and `earlier_stretches` days, by first day: adjacent
    /// periods are merged (AC 30), so a stretch running on from before the start date into the plan is one stretch
    /// at its full length.
    pub fn away_stretches(&self) -> Vec<DateStretch> {
        let mut dates: Vec<NaiveDate> = self
            .days
            .iter()
            .filter(|(_, v)| v.availability == Availability::Unavailable)
            .map(|(k, _)| *k)
            .collect();
        for stretch in &self.earlier_stretches {
            dates.extend(stretch.dates().expect("valid stretch"));
        }
        stretches_of(&dates)
    }

    /// The maximal runs of consecutive LIMITED `days`: they add no return window (AC 38), but their weeks are held
    /// (AC 96).
    pub fn limited_stretches(&self) -> Vec<DateStretch> {
        let dates: Vec<NaiveDate> = self
            .days
            .iter()
            .filter(|(_, v)| v.availability == Availability::Limited)
            .map(|(k, _)| *k)
            .collect();
        stretches_of(&dates)
    }

    /// The `limited_stretches` split where their cap changes, each with its cap in seconds (None: none), as a
    /// record stores them (SPEC AC 185).
    pub fn limited_spans(&self) -> Vec<(DateStretch, Option<i32>)> {
        let mut groups: HashMap<Option<i32>, Vec<NaiveDate>> = HashMap::new();
        for (date, v) in &self.days {
            if v.availability == Availability::Limited {
                groups.entry(v.cap_sec).or_default().push(*date);
            }
        }
        let mut out: Vec<(DateStretch, Option<i32>)> = Vec::new();
        for (cap_sec, dates) in groups {
            for stretch in stretches_of(&dates) {
                out.push((stretch, cap_sec));
            }
        }
        // Stretches have unique first days, so this total order is deterministic.
        out.sort_by_key(|a| a.0.first);
        out
    }
}

/// The availability of a plan from `start` through `last`, each date resolved from `spans` (SPEC AC 24), with
/// the days before `start`, back to `from`, of the away stretches of 3 days or more whose return window reaches
/// it, or that run on into the plan, each judged at its full length across the start date (AC 30). The `away`
/// days before `start` count as away too, as a realigned plan's layoff and recorded stretches do (AC 135).
pub fn around(
    spans: &[CalendarSpan],
    from: NaiveDate,
    start: NaiveDate,
    last: NaiveDate,
    away: &[NaiveDate],
) -> PlanAvailability {
    let plan_days = availabilities::resolve_range(spans, start, last);
    let before = availabilities::resolve_range(spans, from, start - Duration::days(1));
    // `(before + planDays)` filters to the UNAVAILABLE keys; `stretches_of` sorts and dedups, so the union
    // order with the recorded away days does not matter.
    let mut dates: Vec<NaiveDate> = before
        .iter()
        .chain(plan_days.iter())
        .filter(|(_, v)| v.availability == Availability::Unavailable)
        .map(|(k, _)| *k)
        .collect();
    dates.extend(away.iter().filter(|d| **d < start).copied());
    let earlier: Vec<DateStretch> = stretches_of(&dates)
        .into_iter()
        .filter(|it| {
            it.first < start
                && (it.last >= start
                    || graded_return::window(*it)
                        .map(|w| w.last() >= start)
                        .unwrap_or(false))
        })
        .map(|mut it| {
            it.last = it.last.min(start - Duration::days(1));
            it
        })
        .collect();
    PlanAvailability {
        days: plan_days.into_iter().collect(),
        earlier_stretches: earlier,
        earlier_v_pre: HashMap::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::availability_rules;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    fn limited(cap: Option<i32>) -> DayAvailability {
        availability_rules::day(Availability::Limited, cap)
    }

    fn unavailable() -> DayAvailability {
        DayAvailability {
            availability: Availability::Unavailable,
            cap_sec: None,
        }
    }

    #[test]
    fn none_is_empty_and_normal() {
        let pa = PlanAvailability::none();
        assert!(pa.days.is_empty());
        assert_eq!(pa.at(d(2026, 11, 23)), DayAvailability::NORMAL);
        assert!(pa.away_stretches().is_empty());
        assert!(pa.limited_stretches().is_empty());
        assert!(pa.limited_spans().is_empty());
    }

    #[test]
    fn at_resolves_or_defaults_normal() {
        let mut days = HashMap::new();
        days.insert(d(2026, 11, 23), limited(Some(3600)));
        let pa = PlanAvailability {
            days,
            ..PlanAvailability::default()
        };
        assert_eq!(pa.at(d(2026, 11, 23)).cap_sec, Some(3600));
        assert_eq!(pa.at(d(2026, 11, 24)), DayAvailability::NORMAL);
    }

    #[test]
    fn stretches_merge_consecutive_days() {
        let mut days = HashMap::new();
        days.insert(d(2026, 11, 23), unavailable());
        days.insert(d(2026, 11, 24), unavailable());
        days.insert(d(2026, 11, 26), unavailable());
        let pa = PlanAvailability {
            days,
            ..PlanAvailability::default()
        };
        let stretches = pa.away_stretches();
        assert_eq!(stretches.len(), 2);
        assert_eq!(stretches[0].first, d(2026, 11, 23));
        assert_eq!(stretches[0].last, d(2026, 11, 24));
        assert_eq!(stretches[1].first, d(2026, 11, 26));
        assert_eq!(stretches[1].last, d(2026, 11, 26));
    }

    #[test]
    fn earlier_stretches_merge_into_away() {
        let earlier = vec![DateStretch::new(d(2026, 11, 20), d(2026, 11, 22))];
        let mut days = HashMap::new();
        days.insert(d(2026, 11, 23), unavailable());
        let pa = PlanAvailability {
            days,
            earlier_stretches: earlier,
            ..PlanAvailability::default()
        };
        // The earlier stretch runs on into the plan: one stretch at its full length (AC 30).
        let stretches = pa.away_stretches();
        assert_eq!(stretches.len(), 1);
        assert_eq!(stretches[0].first, d(2026, 11, 20));
        assert_eq!(stretches[0].last, d(2026, 11, 23));
    }

    #[test]
    fn limited_spans_split_where_cap_changes() {
        let mut days = HashMap::new();
        days.insert(d(2026, 11, 23), limited(Some(3600)));
        days.insert(d(2026, 11, 24), limited(Some(3600)));
        days.insert(d(2026, 11, 26), limited(None));
        let pa = PlanAvailability {
            days,
            ..PlanAvailability::default()
        };
        let spans = pa.limited_spans();
        assert_eq!(spans.len(), 2);
        assert_eq!(spans[0].0.first, d(2026, 11, 23));
        assert_eq!(spans[0].0.last, d(2026, 11, 24));
        assert_eq!(spans[0].1, Some(3600));
        assert_eq!(spans[1].0.first, d(2026, 11, 26));
        assert_eq!(spans[1].1, None);
    }

    #[test]
    fn limited_stretches_ignore_unavailable() {
        let mut days = HashMap::new();
        days.insert(d(2026, 11, 23), limited(Some(1800)));
        days.insert(d(2026, 11, 25), unavailable());
        let pa = PlanAvailability {
            days,
            ..PlanAvailability::default()
        };
        let stretches = pa.limited_stretches();
        assert_eq!(stretches.len(), 1);
        assert_eq!(stretches[0].first, d(2026, 11, 23));
    }
}
