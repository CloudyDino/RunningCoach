//! What a validated plan builds toward — PlanGoal.kt.

use chrono::{Duration, NaiveDate};

use crate::calendar_math::{
    lead_in_weeks, monday_on_or_before, plan_weeks, MAINTENANCE_WEEKS,
};
use crate::plan_type::PlanType;
use crate::post_race;

/// The race a Post-race plan recovers from: its `race_date` and `race_distance_m` (SPEC AC 122).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RecoveryRace {
    pub race_date: NaiveDate,
    pub race_distance_m: f64,
}

impl RecoveryRace {
    /// The recovery's last day (`PostRace.lastRecoveryDay`), the plan's last day (SPEC AC 122, 128).
    pub fn last_recovery_day(&self) -> NaiveDate {
        post_race::last_recovery_day(self.race_date, self.race_distance_m)
    }
}

/// What a validated plan builds toward, with what its `type` needs (SPEC §3): a Race plan its race's `date` and
/// `distance_m`; a Base plan its `weeks` full weeks (AC 110); a Post-race plan the `race` it recovers from (AC 122).
/// The `PlanType` answers every per-type question.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum PlanGoal {
    Race { date: NaiveDate, distance_m: f64 },
    Base { weeks: i32 },
    Maintenance,
    PostRace { race: RecoveryRace },
}

impl PlanGoal {
    pub fn r#type(&self) -> PlanType {
        match self {
            PlanGoal::Race { .. } => PlanType::Race,
            PlanGoal::Base { .. } => PlanType::Base,
            PlanGoal::Maintenance => PlanType::Maintenance,
            PlanGoal::PostRace { .. } => PlanType::PostRace,
        }
    }

    /// The plan's weeks when it starts on `start`, counted from the Monday on or before it as a spec counts them:
    /// through race week or the last recovery day's week, else the lead-in plus a Base plan's weeks or a Maintenance
    /// plan's.
    pub fn weeks(&self, start: NaiveDate) -> i32 {
        let lead_in = lead_in_weeks(monday_on_or_before(start), Some(start));
        match self {
            PlanGoal::Race { date, .. } => plan_weeks(start, *date),
            PlanGoal::Base { weeks } => lead_in + weeks,
            PlanGoal::Maintenance => lead_in + MAINTENANCE_WEEKS,
            PlanGoal::PostRace { race } => plan_weeks(start, race.last_recovery_day()),
        }
    }

    /// The plan's last day when it starts on `start`: race day, a Post-race plan's last recovery day (AC 128), or
    /// the Sunday of the last of `weeks` for a plan without a race.
    pub fn last_day(&self, start: NaiveDate) -> NaiveDate {
        match self {
            PlanGoal::Race { date, .. } => *date,
            PlanGoal::PostRace { race } => race.last_recovery_day(),
            PlanGoal::Base { .. } | PlanGoal::Maintenance => {
                monday_on_or_before(start) + Duration::weeks(self.weeks(start) as i64) - Duration::days(1)
            }
        }
    }
}

/// The `PlanGoal` a `PlanRequest` asks for, as entered: a Race goal's `date` is None until chosen; a Base goal runs
/// `weeks` full weeks; a Post-race goal's `race` is None until its race day is chosen, and its `v_race` is the
/// current volume as of race day in the method's unit (SPEC AC 127), None when the caller has none and a typed
/// current volume stands in. Validation reports each missing value; a validated goal keeps no V_race, which becomes
/// the spec's current volume.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum PlanGoalInput {
    Race {
        date: Option<NaiveDate>,
        distance_m: f64,
    },
    Base {
        weeks: i32,
    },
    Maintenance,
    PostRace {
        race: Option<RecoveryRace>,
        v_race: Option<f64>,
    },
}

impl PlanGoalInput {
    pub fn r#type(&self) -> PlanType {
        match self {
            PlanGoalInput::Race { .. } => PlanType::Race,
            PlanGoalInput::Base { .. } => PlanType::Base,
            PlanGoalInput::Maintenance => PlanType::Maintenance,
            PlanGoalInput::PostRace { .. } => PlanType::PostRace,
        }
    }

    /// The goal this input validates to; None while its race date or race day is still to be chosen.
    pub fn goal(&self) -> Option<PlanGoal> {
        match self {
            PlanGoalInput::Race { date, distance_m } => {
                date.map(|date| PlanGoal::Race {
                    date,
                    distance_m: *distance_m,
                })
            }
            PlanGoalInput::Base { weeks } => Some(PlanGoal::Base { weeks: *weeks }),
            PlanGoalInput::Maintenance => Some(PlanGoal::Maintenance),
            PlanGoalInput::PostRace { race, .. } => race.map(|race| PlanGoal::PostRace { race }),
        }
    }

    /// A Base input with the Kotlin default `weeks = DEFAULT_BASE_WEEKS`.
    pub fn base_default() -> PlanGoalInput {
        PlanGoalInput::Base {
            weeks: crate::calendar_math::DEFAULT_BASE_WEEKS,
        }
    }

    /// The goal a plan-type selector's `type` stands for, read from the form's fields for it: `race_date` and
    /// `race_distance_m` for a Race plan, `base_weeks` for a Base plan, and `post_race` with its `v_race` for a
    /// Post-race plan. The other types' fields are ignored, so switching types keeps them.
    pub fn of(
        r#type: PlanType,
        race_date: Option<NaiveDate>,
        race_distance_m: f64,
        base_weeks: i32,
        post_race: Option<RecoveryRace>,
        v_race: Option<f64>,
    ) -> PlanGoalInput {
        match r#type {
            PlanType::Race => PlanGoalInput::Race {
                date: race_date,
                distance_m: race_distance_m,
            },
            PlanType::Base => PlanGoalInput::Base { weeks: base_weeks },
            PlanType::Maintenance => PlanGoalInput::Maintenance,
            PlanType::PostRace => PlanGoalInput::PostRace {
                race: post_race,
                v_race,
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::NaiveDate;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[test]
    fn race_goal_weeks_and_last_day() {
        let goal = PlanGoal::Race {
            date: d(2027, 2, 20),
            distance_m: 10000.0,
        };
        assert_eq!(goal.r#type(), PlanType::Race);
        // planWeeks counts from the Monday on or before start, so a Race goal's weeks do not change with a
        // non-Monday start (the lead-in is only added for Base and Maintenance).
        assert_eq!(goal.weeks(d(2026, 10, 5)), goal.weeks(d(2026, 10, 7)));
        assert_eq!(goal.weeks(d(2026, 10, 5)), 20);
        assert_eq!(goal.last_day(d(2026, 10, 5)), d(2027, 2, 20));
    }

    #[test]
    fn base_and_maintenance_weeks() {
        let base = PlanGoal::Base { weeks: 10 };
        assert_eq!(base.r#type(), PlanType::Base);
        // Monday start: no lead-in, 10 weeks.
        assert_eq!(base.weeks(d(2026, 11, 23)), 10);
        // Wednesday start: lead-in 1 + 10.
        assert_eq!(base.weeks(d(2026, 11, 25)), 11);
        // Last day: Sunday of the last week (Nov 23 + 10 weeks - 1 day).
        assert_eq!(base.last_day(d(2026, 11, 23)), d(2027, 1, 31));
        let maintenance = PlanGoal::Maintenance;
        assert_eq!(maintenance.r#type(), PlanType::Maintenance);
        assert_eq!(maintenance.weeks(d(2026, 11, 23)), 16);
        assert_eq!(maintenance.weeks(d(2026, 11, 25)), 17);
    }

    #[test]
    fn post_race_goal_uses_last_recovery_day() {
        let goal = PlanGoal::PostRace {
            race: RecoveryRace {
                race_date: d(2026, 11, 20),
                race_distance_m: 10000.0,
            },
        };
        assert_eq!(goal.r#type(), PlanType::PostRace);
        assert_eq!(goal.last_day(d(2026, 11, 23)), d(2026, 11, 27));
        // Weeks run through the last recovery day's week.
        assert!(goal.weeks(d(2026, 11, 23)) >= 1);
    }

    #[test]
    fn goal_input_validates() {
        let race = PlanGoalInput::Race {
            date: None,
            distance_m: 10000.0,
        };
        assert!(race.goal().is_none());
        let race_chosen = PlanGoalInput::Race {
            date: Some(d(2027, 2, 20)),
            distance_m: 10000.0,
        };
        assert!(race_chosen.goal().is_some());
        let post = PlanGoalInput::PostRace {
            race: None,
            v_race: Some(30.0),
        };
        assert!(post.goal().is_none());
        let post_chosen = PlanGoalInput::PostRace {
            race: Some(RecoveryRace {
                race_date: d(2026, 11, 20),
                race_distance_m: 10000.0,
            }),
            v_race: Some(30.0),
        };
        assert!(post_chosen.goal().is_some());
    }

    #[test]
    fn goal_input_of_reads_the_form() {
        let from_race = PlanGoalInput::of(
            PlanType::Race,
            Some(d(2027, 2, 20)),
            10000.0,
            10,
            None,
            None,
        );
        assert_eq!(from_race.r#type(), PlanType::Race);
        let from_base = PlanGoalInput::of(PlanType::Base, None, 10000.0, 8, None, None);
        assert_eq!(from_base, PlanGoalInput::Base { weeks: 8 });
        assert_eq!(
            PlanGoalInput::base_default(),
            PlanGoalInput::Base {
                weeks: crate::calendar_math::DEFAULT_BASE_WEEKS
            }
        );
        let from_maintenance = PlanGoalInput::of(PlanType::Maintenance, None, 0.0, 0, None, None);
        assert_eq!(from_maintenance, PlanGoalInput::Maintenance);
        let from_post = PlanGoalInput::of(
            PlanType::PostRace,
            None,
            0.0,
            0,
            Some(RecoveryRace {
                race_date: d(2026, 11, 20),
                race_distance_m: 10000.0,
            }),
            Some(30.0),
        );
        assert_eq!(from_post.r#type(), PlanType::PostRace);
    }
}