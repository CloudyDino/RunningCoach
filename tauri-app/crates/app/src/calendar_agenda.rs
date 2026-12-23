//! Pure week/day/span grouping for the phone Calendar agenda — `ui/CalendarAgenda.kt`.

use chrono::{Datelike, NaiveDate};

use crate::calendar_month::{CalendarDay, CalendarWeek, SpanEntry};

/// One read-only row in the agenda.
#[derive(Debug, Clone, PartialEq)]
pub enum AgendaRow {
    Span(SpanEntry),
    Day { day: CalendarDay, rest: bool },
}

impl AgendaRow {
    pub fn empty(&self) -> Option<bool> {
        match self {
            Self::Span(_) => None,
            Self::Day { day, .. } => Some(day.entries.is_empty()),
        }
    }
}

/// One week in the agenda, retaining the grid's figures and stable day objects.
#[derive(Debug, Clone, PartialEq)]
pub struct AgendaWeek {
    pub week: CalendarWeek,
    pub rows: Vec<AgendaRow>,
}

impl AgendaWeek {
    pub fn first(&self) -> NaiveDate {
        self.week
            .days
            .first()
            .expect("calendar weeks contain seven days")
            .date
    }

    pub fn last(&self) -> NaiveDate {
        self.week
            .days
            .last()
            .expect("calendar weeks contain seven days")
            .date
    }

    pub fn today(&self) -> bool {
        self.week.days.iter().any(|day| day.is_today)
    }
}

/// Group a month projection into agenda rows in its existing week/day ordering.
pub fn agenda_weeks(weeks: &[CalendarWeek]) -> Vec<AgendaWeek> {
    weeks
        .iter()
        .cloned()
        .map(|week| {
            let rows = week
                .days
                .iter()
                .flat_map(|day| {
                    day.spans
                        .iter()
                        .filter(|span| span.shows_label())
                        .cloned()
                        .map(AgendaRow::Span)
                        .chain(std::iter::once(AgendaRow::Day {
                            day: day.clone(),
                            rest: day.entries.is_empty() && week.planned > 0,
                        }))
                })
                .collect();
            AgendaWeek { week, rows }
        })
        .collect()
}

/// A short inclusive range: `12 Dec`, `12–15 Dec`, or `30 Nov – 2 Dec`.
pub fn agenda_range(first: NaiveDate, last: NaiveDate) -> String {
    if first == last {
        day_month(first)
    } else if first.year() == last.year() && first.month() == last.month() {
        format!("{}–{}", first.day(), day_month(last))
    } else {
        format!("{} – {}", day_month(first), day_month(last))
    }
}

/// The drag/selection range label used by the later phone agenda action bar.
pub fn range_bar_label(first: NaiveDate, last: NaiveDate) -> String {
    let days = (last - first).num_days() + 1;
    format!(
        "{} · {} {}",
        agenda_range(first, last),
        days,
        if days == 1 { "day" } else { "days" }
    )
}

fn day_month(date: NaiveDate) -> String {
    crate::calendar_month::agenda_day_month(date)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::calendar_month::{CalendarRevision, EntryContext, MonthInput};
    use chrono::NaiveDate;
    use runningcoach_domain::calendar_event::CalendarEvent;
    use std::collections::HashMap;

    fn d(y: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, month, day).unwrap()
    }

    #[test]
    fn span_rows_lead_days_and_rest_depends_on_the_weeks_planned_count() {
        let events = vec![
            CalendarEvent::new(
                2,
                CalendarEvent::WORKOUT,
                d(2026, 12, 8),
                "Easy 8 km",
                None,
                None,
            ),
            CalendarEvent {
                last_date: d(2026, 12, 15),
                description: Some("synthetic".to_string()),
                ..CalendarEvent::new(1, "INJURED", d(2026, 12, 12), "Calf", None, None)
            },
        ];
        let projection = crate::calendar_month::build_month(MonthInput {
            month: d(2026, 12, 1),
            events,
            activities: vec![],
            matched_workouts: HashMap::new(),
            context: EntryContext {
                today: d(2026, 12, 9),
                ..Default::default()
            },
            unapplied: None,
            revision: CalendarRevision::default(),
        });
        let agenda = agenda_weeks(&projection.weeks);
        let rows = agenda
            .iter()
            .find(|week| week.first() == d(2026, 12, 7))
            .unwrap();
        assert!(matches!(rows.rows[5], AgendaRow::Span(_)));
        assert!(matches!(
            &rows.rows[6],
            AgendaRow::Day { rest: true, day } if day.date == d(2026, 12, 12)
        ));
        assert_eq!(
            rows.rows
                .iter()
                .filter_map(|row| {
                    matches!(row, AgendaRow::Day { day, .. } if !day.entries.is_empty())
                        .then_some(())
                })
                .count(),
            1
        );
        let unplanned_week = agenda
            .iter()
            .find(|week| week.first() == d(2026, 12, 14))
            .unwrap();
        assert!(unplanned_week.rows.iter().all(|row| matches!(
            row,
            AgendaRow::Day { rest: false, day } if day.entries.is_empty()
        ) || matches!(row, AgendaRow::Span(_))));
    }

    #[test]
    fn range_labels_match_the_oracle() {
        assert_eq!(agenda_range(d(2026, 12, 12), d(2026, 12, 12)), "12 Dec");
        assert_eq!(agenda_range(d(2026, 12, 12), d(2026, 12, 15)), "12–15 Dec");
        assert_eq!(
            agenda_range(d(2026, 11, 30), d(2026, 12, 2)),
            "30 Nov – 2 Dec"
        );
        assert_eq!(
            range_bar_label(d(2026, 12, 12), d(2026, 12, 15)),
            "12–15 Dec · 4 days"
        );
        assert_eq!(
            range_bar_label(d(2026, 12, 12), d(2026, 12, 12)),
            "12 Dec · 1 day"
        );
    }
}
