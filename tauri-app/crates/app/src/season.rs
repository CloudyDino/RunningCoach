//! The versioned Dashboard season-strip projection.

use chrono::{Duration, NaiveDate};
use runningcoach_data::preference_records::PlanRecord;
use runningcoach_domain::analysed_plan::AnalysedPlan;
use runningcoach_domain::english_date_format::format_english_short_date;
use runningcoach_domain::hard_days::WorkoutKind;
use runningcoach_domain::planned_week::PlanPhaseName;
use serde::{Deserialize, Serialize};

pub const SEASON_SCHEMA: u32 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
pub enum SeasonPhase {
    Base,
    Build,
    Peak,
    Taper,
}

impl From<PlanPhaseName> for SeasonPhase {
    fn from(value: PlanPhaseName) -> Self {
        match value {
            PlanPhaseName::Base => Self::Base,
            PlanPhaseName::Build => Self::Build,
            PlanPhaseName::Peak => Self::Peak,
            PlanPhaseName::Taper => Self::Taper,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeasonRace {
    pub date: String,
    pub distance_m: Option<f64>,
    pub goal_sec: Option<i32>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeasonWeek {
    pub phase: SeasonPhase,
    pub race: bool,
    pub down: bool,
    pub past: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhaseSpan {
    pub text: String,
    pub first: usize,
    pub last: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Season {
    pub plan_name: String,
    pub start: NaiveDate,
    pub weeks: Vec<SeasonWeek>,
    pub current: Option<usize>,
    pub week_number: Option<usize>,
    pub full_weeks: usize,
    pub race: Option<SeasonRace>,
    pub days_to_go: Option<i64>,
    pub weeks_left: usize,
}

impl Season {
    pub fn spans(&self) -> Vec<PhaseSpan> {
        self.weeks
            .iter()
            .enumerate()
            .fold(Vec::new(), |mut out, (index, week)| {
                let text = if week.race {
                    "Race".to_string()
                } else {
                    phase_label(week.phase).to_string()
                };
                if let Some(last) = out
                    .last_mut()
                    .filter(|last: &&mut PhaseSpan| last.text == text)
                {
                    last.last = index;
                } else {
                    out.push(PhaseSpan {
                        text,
                        first: index,
                        last: index,
                    });
                }
                out
            })
    }

    pub fn marker(&self) -> Option<String> {
        self.current.map(|_| {
            format!(
                "you · {}",
                self.week_number
                    .map(|week| format!("wk {week}"))
                    .unwrap_or_else(|| "lead-in".to_string())
            )
        })
    }

    pub fn position(&self) -> String {
        let Some(index) = self.current else {
            return if self.weeks_left > 0 {
                format!("Starts {}", format_english_short_date(self.start))
            } else {
                "Plan finished".to_string()
            };
        };
        let week = self.weeks[index];
        let phase = if week.race {
            "race week".to_string()
        } else {
            phase_label(week.phase).to_lowercase()
        };
        format!(
            "{} · {phase}",
            self.week_number
                .map(|week| format!("Week {week} of {}", self.full_weeks))
                .unwrap_or_else(|| "Lead-in week".to_string())
        )
    }
}

pub fn plan_phases(volumes: &[f64], race_week: Option<usize>, lead_in: usize) -> Vec<SeasonPhase> {
    let Some(race_week) = race_week else {
        return vec![SeasonPhase::Base; volumes.len()];
    };
    let training = lead_in..race_week.min(volumes.len());
    if training.is_empty() {
        return (0..volumes.len())
            .map(|index| {
                if index >= race_week {
                    SeasonPhase::Taper
                } else {
                    SeasonPhase::Base
                }
            })
            .collect();
    }
    let mut top = volumes[training.start];
    let mut peak = training.start;
    for index in training.clone() {
        if volumes[index] >= top {
            top = volumes[index];
            peak = index;
        }
    }
    let rise = training
        .clone()
        .find(|index| volumes[*index] > volumes[training.start])
        .unwrap_or(peak);
    (0..volumes.len())
        .map(|index| {
            if index > peak {
                SeasonPhase::Taper
            } else if index == peak {
                SeasonPhase::Peak
            } else if index >= rise {
                SeasonPhase::Build
            } else {
                SeasonPhase::Base
            }
        })
        .collect()
}

#[allow(clippy::too_many_arguments)]
pub fn season(
    plan_name: String,
    start: NaiveDate,
    volumes: &[f64],
    today: NaiveDate,
    race: Option<(NaiveDate, Option<f64>, Option<i32>)>,
    lead_in: usize,
    down_weeks: &[i32],
) -> Option<Season> {
    if volumes.is_empty() {
        return None;
    }
    let race_week = race
        .as_ref()
        .map(|(date, _, _)| week_index(start, *date))
        .filter(|index| *index >= 0 && (*index as usize) < volumes.len());
    let phases = plan_phases(
        volumes,
        race_week.and_then(|index| (index >= 0).then_some(index as usize)),
        lead_in,
    );
    let today_index = week_index(start, today);
    let current = (today_index >= 0 && (today_index as usize) < volumes.len())
        .then_some(today_index as usize);
    let ahead = race.filter(|(date, _, _)| *date >= today);
    Some(Season {
        plan_name,
        start,
        weeks: phases
            .into_iter()
            .enumerate()
            .map(|(index, phase)| SeasonWeek {
                phase,
                race: race_week == Some(index as i64),
                down: down_weeks.contains(&(index as i32)),
                past: (index as i64) < today_index,
            })
            .collect(),
        current,
        week_number: current.and_then(|index| {
            let week = index + 1;
            week.checked_sub(lead_in).filter(|week| *week >= 1)
        }),
        full_weeks: volumes.len().saturating_sub(lead_in),
        race: ahead.map(|(date, distance_m, goal_sec)| SeasonRace {
            date: date.to_string(),
            distance_m,
            goal_sec,
        }),
        days_to_go: ahead.map(|(date, _, _)| (date - today).num_days()),
        weeks_left: if today_index <= 0 {
            volumes.len()
        } else {
            volumes.len().saturating_sub(today_index as usize)
        },
    })
}

pub fn season_of(
    plan: &AnalysedPlan,
    name: Option<&str>,
    record: Option<&PlanRecord>,
    today: NaiveDate,
) -> Option<Season> {
    let start = plan.folder.start_date?;
    let race_date = record.and_then(PlanRecord::goal_race_date).or_else(|| {
        plan.workouts
            .iter()
            .filter(|workout| workout.kind == WorkoutKind::Race)
            .map(|workout| workout.date)
            .min()
    });
    let race = race_date.map(|date| {
        (
            date,
            record.and_then(|record| record.goal_race_date().and(record.race_distance_meters)),
            record.and_then(|record| record.goal_time_sec),
        )
    });
    let volumes = (0..plan.week_count())
        .map(|index| plan.week_volume(index))
        .collect::<Vec<_>>();
    season(
        name.unwrap_or("Plan").to_string(),
        start,
        &volumes,
        today,
        race,
        plan.lead_in_weeks().max(0) as usize,
        record.map_or(&[], |record| record.down_week_indexes.as_slice()),
    )
}

pub fn phase_label(phase: SeasonPhase) -> &'static str {
    match phase {
        SeasonPhase::Base => "Base",
        SeasonPhase::Build => "Build",
        SeasonPhase::Peak => "Peak",
        SeasonPhase::Taper => "Taper",
    }
}

fn week_index(start: NaiveDate, date: NaiveDate) -> i64 {
    (date - start)
        .num_days()
        .div_euclid(Duration::weeks(1).num_days())
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SeasonV1 {
    pub schema_version: u32,
    pub season: Season,
    pub spans: Vec<PhaseSpan>,
    pub marker: Option<String>,
    pub position: String,
}

impl From<&Season> for SeasonV1 {
    fn from(season: &Season) -> Self {
        Self {
            schema_version: SEASON_SCHEMA,
            season: season.clone(),
            spans: season.spans(),
            marker: season.marker(),
            position: season.position(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(2027, 3, day).unwrap()
    }

    #[test]
    fn phases_and_current_week_follow_plan_volume_curve() {
        assert_eq!(
            vec![
                SeasonPhase::Base,
                SeasonPhase::Build,
                SeasonPhase::Peak,
                SeasonPhase::Taper,
                SeasonPhase::Taper
            ],
            plan_phases(&[10.0, 12.0, 15.0, 12.0, 8.0], Some(4), 0)
        );
        let season = season(
            "Plan".to_string(),
            d(1),
            &[10.0, 12.0, 15.0],
            d(8),
            None,
            0,
            &[],
        )
        .unwrap();
        assert_eq!(season.current, Some(1));
        assert_eq!(season.week_number, Some(2));
        assert_eq!(season.marker().as_deref(), Some("you · wk 2"));
        assert_eq!(season.weeks_left, 2);
    }

    #[test]
    fn empty_plans_have_no_season_and_finished_plans_stay_finished() {
        assert!(season("None".to_string(), d(1), &[], d(10), None, 0, &[]).is_none());
        let finished =
            season("Done".to_string(), d(1), &[10.0, 10.0], d(20), None, 0, &[]).unwrap();
        assert_eq!("Plan finished", finished.position());
    }
}
