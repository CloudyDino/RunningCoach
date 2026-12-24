//! Pure Dashboard Fitness projection over intervals.icu wellness records.

use chrono::{Duration, NaiveDate};
use runningcoach_domain::num::kotlin_round;
use runningcoach_domain::wellness::WellnessRecord;
use serde::{Deserialize, Serialize};

pub const DASHBOARD_FITNESS_SCHEMA: u32 = 1;
pub const FITNESS_WEEKS_BACK: i64 = 6;
pub const FITNESS_WEEKS_AHEAD: i64 = 2;
pub const FORM_PERCENT_PLOT_LIMIT: f64 = 100.0;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FitnessDay {
    pub date: NaiveDate,
    pub fitness: f64,
    pub fatigue: f64,
}

impl FitnessDay {
    pub fn form(&self) -> f64 {
        self.fitness - self.fatigue
    }

    pub fn form_value(&self, as_percent: bool) -> Option<f64> {
        if !as_percent {
            return self.form().is_finite().then(|| self.form());
        }
        if !self.fitness.is_finite() || self.fitness <= 0.0 {
            return None;
        }
        let value = (self.form() / self.fitness) * 100.0;
        value.is_finite().then_some(value)
    }

    pub fn plot_form_value(&self, as_percent: bool) -> Option<f64> {
        self.form_value(as_percent).map(|value| {
            if as_percent {
                value.clamp(-FORM_PERCENT_PLOT_LIMIT, FORM_PERCENT_PLOT_LIMIT)
            } else {
                value
            }
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FormZone {
    Transition,
    Fresh,
    Grey,
    Optimal,
    HighRisk,
}

impl FormZone {
    pub const ALL: [Self; 5] = [
        Self::Transition,
        Self::Fresh,
        Self::Grey,
        Self::Optimal,
        Self::HighRisk,
    ];

    pub fn of(form: f64, as_percent: bool) -> Self {
        let value = if as_percent { kotlin_round(form) } else { form };
        if as_percent && value > 20.0 {
            return Self::Transition;
        }
        let floors = if as_percent {
            [
                (5.0, Self::Fresh),
                (-10.0, Self::Grey),
                (-30.0, Self::Optimal),
            ]
        } else {
            [
                (25.0, Self::Transition),
                (5.0, Self::Fresh),
                (-10.0, Self::Grey),
            ]
        };
        for (floor, zone) in floors {
            if value >= floor {
                return zone;
            }
        }
        if !as_percent && value >= -30.0 {
            Self::Optimal
        } else {
            Self::HighRisk
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::Transition => "Transition",
            Self::Fresh => "Fresh",
            Self::Grey => "Grey zone",
            Self::Optimal => "Optimal",
            Self::HighRisk => "High risk",
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub struct FitnessView {
    pub today: NaiveDate,
    pub days: Vec<FitnessDay>,
    pub form_as_percent: bool,
}

impl FitnessView {
    pub fn past(&self) -> impl DoubleEndedIterator<Item = &FitnessDay> {
        self.days.iter().filter(|day| day.date <= self.today)
    }

    pub fn projected(&self) -> impl DoubleEndedIterator<Item = &FitnessDay> {
        self.days.iter().filter(|day| day.date > self.today)
    }

    pub fn current(&self) -> Option<&FitnessDay> {
        self.past().next_back()
    }
}

pub fn fitness_window(today: NaiveDate) -> (NaiveDate, NaiveDate) {
    (
        today - Duration::weeks(FITNESS_WEEKS_BACK),
        today + Duration::weeks(FITNESS_WEEKS_AHEAD),
    )
}

pub fn fitness_view(
    records: &[WellnessRecord],
    today: NaiveDate,
    form_as_percent: bool,
) -> FitnessView {
    let (oldest, newest) = fitness_window(today);
    let mut days = records
        .iter()
        .filter(|record| oldest <= record.date && record.date <= newest)
        .filter_map(|record| {
            let fitness = *record.values.get("ctl")?;
            let fatigue = *record.values.get("atl")?;
            (fitness.is_finite() && fatigue.is_finite()).then_some(FitnessDay {
                date: record.date,
                fitness,
                fatigue,
            })
        })
        .collect::<Vec<_>>();
    days.sort_by_key(|day| day.date);
    FitnessView {
        today,
        days,
        form_as_percent,
    }
}

pub fn fitness_figure(value: f64) -> String {
    (kotlin_round(value) as i64).to_string()
}

pub fn form_figure(value: f64, as_percent: bool) -> String {
    let text = fitness_figure(value).replace('-', "−");
    if as_percent {
        format!("{text}%")
    } else {
        text
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FitnessDayV1 {
    pub date: String,
    pub fitness: f64,
    pub fatigue: f64,
    pub form_raw: Option<f64>,
    pub form_display: Option<f64>,
    pub form_plot: Option<f64>,
    pub zone: Option<FormZone>,
    pub projected: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FitnessViewV1 {
    pub schema_version: u32,
    pub today: String,
    pub current: Option<String>,
    pub form_as_percent: bool,
    pub dash_projected: bool,
    pub days: Vec<FitnessDayV1>,
}

impl From<&FitnessView> for FitnessViewV1 {
    fn from(view: &FitnessView) -> Self {
        let days = view
            .days
            .iter()
            .map(|day| {
                let display = day.form_value(view.form_as_percent);
                FitnessDayV1 {
                    date: day.date.to_string(),
                    fitness: day.fitness,
                    fatigue: day.fatigue,
                    form_raw: day.form().is_finite().then(|| day.form()),
                    form_display: display,
                    form_plot: day.plot_form_value(view.form_as_percent),
                    zone: display.map(|value| FormZone::of(value, view.form_as_percent)),
                    projected: day.date > view.today,
                }
            })
            .collect();
        Self {
            schema_version: DASHBOARD_FITNESS_SCHEMA,
            today: view.today.to_string(),
            current: view.current().map(|day| day.date.to_string()),
            form_as_percent: view.form_as_percent,
            dash_projected: true,
            days,
        }
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use super::*;

    fn record(today: NaiveDate, offset: i64, ctl: Option<f64>, atl: Option<f64>) -> WellnessRecord {
        let mut values = HashMap::new();
        if let Some(ctl) = ctl {
            values.insert("ctl".to_string(), ctl);
        }
        if let Some(atl) = atl {
            values.insert("atl".to_string(), atl);
        }
        WellnessRecord {
            date: today + Duration::days(offset),
            values,
        }
    }

    #[test]
    fn only_complete_pairs_are_sorted_and_future_points_are_projected() {
        let today = NaiveDate::from_ymd_opt(2027, 3, 3).unwrap();
        let view = fitness_view(
            &[
                record(today, 2, Some(44.0), Some(40.0)),
                record(today, 0, Some(45.4), Some(52.6)),
                record(today, -1, Some(45.0), None),
                record(today, 1, Some(44.8), Some(47.0)),
            ],
            today,
            false,
        );
        assert_eq!(
            vec![today, today + Duration::days(1), today + Duration::days(2)],
            view.days.iter().map(|day| day.date).collect::<Vec<_>>()
        );
        assert_eq!(Some(today), view.current().map(|day| day.date));
        assert_eq!(
            vec![1, 2],
            view.projected()
                .map(|day| (day.date - today).num_days())
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn percent_is_strict_and_plot_only_is_clamped() {
        let day = FitnessDay {
            date: NaiveDate::from_ymd_opt(2027, 3, 3).unwrap(),
            fitness: 3.0,
            fatigue: 17.0,
        };
        assert_eq!(Some(-466.6666666666667), day.form_value(true));
        assert_eq!(Some(-100.0), day.plot_form_value(true));
        assert_eq!("−467%", form_figure(day.form_value(true).unwrap(), true));
        assert_eq!(
            None,
            FitnessDay {
                fitness: 0.0,
                ..day.clone()
            }
            .form_value(true)
        );
        assert_eq!(
            None,
            FitnessDay {
                fitness: f64::NAN,
                ..day
            }
            .form_value(true)
        );
    }

    #[test]
    fn percent_transition_is_strictly_above_rounded_twenty() {
        assert_eq!(FormZone::Fresh, FormZone::of(20.49, true));
        assert_eq!(FormZone::Transition, FormZone::of(20.5, true));
        assert_eq!(FormZone::Grey, FormZone::of(4.49, true));
        assert_eq!(FormZone::Grey, FormZone::of(4.49, false));
    }
}
