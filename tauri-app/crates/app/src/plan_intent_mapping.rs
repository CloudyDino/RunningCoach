//! Converts plan safety intent to and from durable records — PlanIntentMapping.kt.

use std::collections::BTreeMap;

use chrono::NaiveDate;
use runningcoach_data::preference_records::{
    DateRangeRecord, GoalBeforeLayoffRecord, PlanRecord, ProgressionBasisRecord, RunVolumeRecord,
    StretchRecord, WeekLevelsRecord,
};
use runningcoach_domain::availability::Availability;
use runningcoach_domain::availability_rules;
use runningcoach_domain::date_stretch::{stretches_of, DateStretch};
use runningcoach_domain::goal_before_layoff::{GoalBeforeLayoff, GoalUpdate};
use runningcoach_domain::plan_intent::PlanIntent;
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::run_spike_guard::RunVolume;
use runningcoach_domain::training_method::method_for;
use runningcoach_domain::week_levels::WeekLevels;

use crate::names::{
    availability_name, method_id_from_name, plan_type_from_name, plan_type_name, weekday_from_name,
    weekday_name,
};
use crate::MappingError;

/// `PlanRecord.withIntent(intent, limitedSpans)`: the record with `intent` written into it (SPEC AC
/// 185, 224) — its plan type, taper weeks, down weeks, the volumes and longest runs of the weeks they
/// replaced, its away stretches and the `limited_spans` its limited stretches are, each with its cap,
/// its limited weekdays, run caps, levels, realigned layoff and build day.
pub(crate) fn with_intent(
    record: &PlanRecord,
    intent: &PlanIntent,
    limited_spans: &[(DateStretch, Option<i32>)],
) -> PlanRecord {
    let mut stretches: Vec<StretchRecord> = intent
        .away_stretches
        .iter()
        .map(|s| stretch_record(s, Availability::Unavailable, None))
        .collect();
    stretches.extend(
        limited_spans
            .iter()
            .map(|(dates, cap_sec)| stretch_record(dates, Availability::Limited, *cap_sec)),
    );
    PlanRecord {
        plan_type: plan_type_name(intent.plan_type).to_string(),
        taper_weeks: intent.taper_weeks,
        down_week_indexes: intent.down_week_indexes.iter().copied().collect(),
        // The record keys these by week index as an `i64`; the intent keys them as an `i32`
        // (DECISIONS batch 38).
        replaced_longest_runs: intent
            .replaced_longest_runs
            .iter()
            .map(|(&week, &run)| (week as i64, run))
            .collect(),
        replaced_volumes: intent
            .replaced_volumes
            .iter()
            .map(|(&week, &volume)| (week as i64, volume))
            .collect(),
        stretches,
        limited_weekdays: intent
            .limited_weekdays
            .iter()
            .map(|(&day, &cap)| (weekday_name(day).to_string(), cap))
            .collect(),
        run_caps: intent.run_caps.as_ref().map(|caps| {
            caps.iter()
                .map(|(&date, &cap)| (date.format("%Y-%m-%d").to_string(), cap))
                .collect()
        }),
        levels: intent.levels.as_ref().map(week_levels_record),
        realigned_layoff: intent.realigned_layoff.as_ref().map(date_range_record),
        built_on: intent
            .built_on
            .map(|built_on| built_on.format("%Y-%m-%d").to_string()),
        daniels_max_run_meters: intent.daniels_max_run,
        guard_held_weeks: intent.guard_held_weeks.iter().copied().collect(),
        ..record.clone()
    }
}

/// `planIntent(record)`: the intent the record stores (SPEC AC 185–187) — every field as
/// [`plan_record`](crate::generated_plan_record_mapping::plan_record) wrote it, its limited spans
/// merged back into maximal limited stretches, and those with a cap into maximal capped ones, and a
/// Race plan's race week as its method plans it for the race distance. A record from before intents
/// were stored reads as a Race plan with down weeks Off and nothing else.
pub(crate) fn plan_intent(record: &PlanRecord) -> Result<PlanIntent, MappingError> {
    let (away, limited): (Vec<&StretchRecord>, Vec<&StretchRecord>) =
        record.stretches.iter().partition(|r| {
            availability_rules::parse(Some(r.availability.as_str())) == Availability::Unavailable
        });
    let plan_type = plan_type_from_name(&record.plan_type)?;
    let race_distance_m = record
        .race_distance_meters
        .filter(|_| record.goal_race_date().is_some());
    // A plan's method is read leniently: an unknown stored name is None, as `entries.firstOrNull`
    // yields (unlike its plan type, which throws).
    let method = method_id_from_name(&record.method);
    let race_week =
        method.and_then(|id| race_distance_m.map(|distance| method_for(id).race_week(distance)));
    let mut limited_dates: Vec<NaiveDate> = Vec::new();
    for r in limited.iter().copied() {
        limited_dates.extend(stretch_dates(r)?);
    }
    let mut capped_dates: Vec<NaiveDate> = Vec::new();
    for r in limited.iter().copied().filter(|r| r.cap_sec.is_some()) {
        capped_dates.extend(stretch_dates(r)?);
    }
    let limited_weekdays = record
        .limited_weekdays
        .iter()
        .map(|(name, cap)| Ok((weekday_from_name(name)?, *cap)))
        .collect::<Result<BTreeMap<u32, Option<i32>>, MappingError>>()?;
    let run_caps = record
        .run_caps
        .as_ref()
        .map(|caps| {
            caps.iter()
                .map(|(key, cap)| Ok((parse_date(key)?, *cap)))
                .collect::<Result<BTreeMap<NaiveDate, f64>, MappingError>>()
        })
        .transpose()?;
    let levels = record.levels.as_ref().map(|levels| WeekLevels {
        before_week1: levels.before_week_1,
        weeks: levels.weeks.clone(),
        lead_in: levels.lead_in,
        before_lead_in: levels.before_lead_in,
    });
    let realigned_layoff = match &record.realigned_layoff {
        Some(layoff) => Some(DateStretch::new(
            parse_date(&layoff.first)?,
            parse_date(&layoff.last)?,
        )),
        None => None,
    };
    let built_on = record.built_on.as_deref().map(parse_date).transpose()?;
    let recovery_from = record
        .race_date
        .as_deref()
        .filter(|_| plan_type == PlanType::PostRace)
        .map(parse_date)
        .transpose()?;
    Ok(PlanIntent {
        plan_type,
        taper_weeks: record.taper_weeks,
        race_week,
        down_week_indexes: record.down_week_indexes.iter().copied().collect(),
        replaced_longest_runs: record
            .replaced_longest_runs
            .iter()
            .map(|(&week, &run)| (week as i32, run))
            .collect(),
        replaced_volumes: record
            .replaced_volumes
            .iter()
            .map(|(&week, &volume)| (week as i32, volume))
            .collect(),
        away_stretches: away
            .iter()
            .copied()
            .map(stretch)
            .collect::<Result<Vec<_>, MappingError>>()?,
        limited_stretches: stretches_of(&limited_dates),
        capped_stretches: stretches_of(&capped_dates),
        limited_weekdays,
        run_caps,
        levels,
        realigned_layoff,
        built_on,
        recovery_from,
        recovery_distance_m: record
            .race_distance_meters
            .filter(|_| plan_type == PlanType::PostRace),
        daniels_max_run: record.daniels_max_run_meters,
        guard_held_weeks: record.guard_held_weeks.iter().copied().collect(),
    })
}

/// `dateRangeRecord(dates)`: the days as a record stores a realigned plan's layoff.
pub(crate) fn date_range_record(dates: &DateStretch) -> DateRangeRecord {
    DateRangeRecord {
        first: dates.first.format("%Y-%m-%d").to_string(),
        last: dates.last.format("%Y-%m-%d").to_string(),
    }
}

/// `weekLevelsRecord(levels)`: the levels as a record stores them.
pub(crate) fn week_levels_record(levels: &WeekLevels) -> WeekLevelsRecord {
    WeekLevelsRecord {
        before_week_1: levels.before_week1,
        weeks: levels.weeks.clone(),
        lead_in: levels.lead_in,
        before_lead_in: levels.before_lead_in,
    }
}

/// `stretchRecord(dates, availability, capSec)`: the days as a record stores a stretch with its
/// `availability` and, for a limited one, its cap in seconds.
pub(crate) fn stretch_record(
    dates: &DateStretch,
    availability: Availability,
    cap_sec: Option<i32>,
) -> StretchRecord {
    StretchRecord {
        first: dates.first.format("%Y-%m-%d").to_string(),
        last: dates.last.format("%Y-%m-%d").to_string(),
        availability: availability_name(availability).to_string(),
        cap_sec,
    }
}

/// `stretch(r)`: the days a stored stretch covers.
pub(crate) fn stretch(record: &StretchRecord) -> Result<DateStretch, MappingError> {
    Ok(DateStretch::new(
        parse_date(&record.first)?,
        parse_date(&record.last)?,
    ))
}

/// A stored stretch's days, where the Kotlin `stretch(r).dates` reads them; the `require` on an
/// inverted stretch is the [`MappingError::InvalidStretch`].
fn stretch_dates(record: &StretchRecord) -> Result<Vec<NaiveDate>, MappingError> {
    stretch(record)?
        .dates()
        .map_err(|error| MappingError::InvalidStretch(error.to_string()))
}

/// `LocalDate.parse`, as every stored date reads here.
fn parse_date(text: &str) -> Result<NaiveDate, MappingError> {
    text.parse::<NaiveDate>()
        .map_err(|_| MappingError::InvalidDate(text.to_string()))
}

/// `progressionBasis(record)`: a plan's progression basis as its record stores it. The recent runs
/// are read leniently — one whose date does not parse, or whose volume is not finite and positive, is
/// left out rather than failing the record (`runCatching`).
pub(crate) fn progression_basis(record: &ProgressionBasisRecord) -> ProgressionBasis {
    ProgressionBasis {
        current_volume: Some(record.current_volume),
        recent_longest_run: record.recent_longest_run,
        current_volume_edited: record.current_volume_edited,
        // The record stores no peak week; Kotlin's `ProgressionBasis(...)` leaves it at its null
        // default, and only caps the default target.
        peak_week: None,
        recent_runs: record
            .recent_runs
            .iter()
            .filter_map(|run| {
                let date = run.date.parse::<NaiveDate>().ok()?;
                let volume = RunVolume {
                    date,
                    volume: run.volume,
                };
                (volume.volume.is_finite() && volume.volume > 0.0).then_some(volume)
            })
            .collect(),
    }
}

/// `progressionBasisRecord(basis)`: the basis as a record stores it; null without a current volume,
/// which rule 1 then takes from the athlete's basis.
pub(crate) fn progression_basis_record(basis: &ProgressionBasis) -> Option<ProgressionBasisRecord> {
    basis
        .current_volume
        .map(|current_volume| ProgressionBasisRecord {
            current_volume,
            recent_longest_run: basis.recent_longest_run,
            current_volume_edited: basis.current_volume_edited,
            recent_runs: basis
                .recent_runs
                .iter()
                .map(|run| RunVolumeRecord {
                    date: run.date.format("%Y-%m-%d").to_string(),
                    volume: run.volume,
                })
                .collect(),
        })
}

/// `goalBeforeLayoff(record)`: the goal before the layoff the record stores; a record without
/// `layoff_last` stands for its first day only.
pub(crate) fn goal_before_layoff(
    record: &GoalBeforeLayoffRecord,
) -> Result<GoalBeforeLayoff, MappingError> {
    let start = parse_date(&record.layoff_start)?;
    let layoff_last = record
        .layoff_last
        .as_deref()
        .map(parse_date)
        .transpose()?
        .unwrap_or(start);
    Ok(GoalBeforeLayoff {
        layoff_start: start,
        goal_sec: record.goal_time_sec,
        layoff_last,
    })
}

/// `goalBeforeLayoffRecord(goal)`: the goal as a record stores it.
pub(crate) fn goal_before_layoff_record(goal: &GoalBeforeLayoff) -> GoalBeforeLayoffRecord {
    GoalBeforeLayoffRecord {
        layoff_start: goal.layoff_start.format("%Y-%m-%d").to_string(),
        goal_time_sec: goal.goal_sec,
        layoff_last: Some(goal.layoff_last.format("%Y-%m-%d").to_string()),
    }
}

/// `PlanRecord.withGoal(update)`: the record with the goal `update` moves, its goal before the layoff
/// the goal before the stretches it moved for (SPEC AC 215, 148); without one, the goal it stores
/// already.
pub(crate) fn with_goal(record: &PlanRecord, update: Option<&GoalUpdate>) -> PlanRecord {
    match update {
        None => record.clone(),
        Some(update) => PlanRecord {
            // Kotlin's `goalTimeSec` is `Int?` and `update.goalSec` an `Int`, so `copy` boxes it.
            goal_time_sec: Some(update.goal_sec),
            goal_before_layoff: Some(goal_before_layoff_record(&update.from)),
            ..record.clone()
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_domain::plan_generator;
    use std::collections::BTreeSet;

    fn d(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).expect("a real date")
    }

    /// Mirrors `PlanIntentMappingTest.kt`.
    #[test]
    fn plan_safety_intent_survives_record_round_trip() {
        let away = DateStretch::new(d(2026, 3, 1), d(2026, 3, 4));
        let limited = DateStretch::new(d(2026, 3, 5), d(2026, 3, 6));
        let date = d(2026, 3, 5);
        let intent = PlanIntent {
            plan_type: PlanType::Base,
            down_week_indexes: BTreeSet::from([3, 1]),
            replaced_longest_runs: BTreeMap::from([(1, 12.0)]),
            replaced_volumes: BTreeMap::from([(3, 30.0)]),
            away_stretches: vec![away],
            limited_stretches: vec![limited],
            capped_stretches: vec![limited],
            limited_weekdays: BTreeMap::from([(plan_generator::MON, Some(1200))]),
            run_caps: Some(BTreeMap::from([(date, 5.0)])),
            levels: Some(WeekLevels::new(20.0, vec![21.0, 22.0])),
            realigned_layoff: Some(away),
            built_on: Some(date),
            ..Default::default()
        };
        let initial = PlanRecord {
            folder_id: 10,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "synthetic".to_string(),
            ..Default::default()
        };
        let written = with_intent(&initial, &intent, &[(limited, Some(1200))]);
        assert_eq!(written.down_week_indexes, vec![1, 3]);
        assert_eq!(plan_intent(&written).expect("an intent"), intent);
    }

    /// Mirrors `PlanIntentMappingTest.kt`.
    #[test]
    fn older_layoff_and_progression_records_preserve_defaults() {
        let record = GoalBeforeLayoffRecord {
            layoff_start: "2026-03-01".to_string(),
            goal_time_sec: 1200,
            layoff_last: None,
        };
        let goal = goal_before_layoff(&record).expect("a goal");
        assert_eq!(goal.layoff_last, d(2026, 3, 1));
        assert_eq!(
            goal_before_layoff_record(&goal).layoff_last,
            Some("2026-03-01".to_string())
        );
        let plan = PlanRecord {
            folder_id: 10,
            owner_id: "owner".to_string(),
            athlete_id: "athlete".to_string(),
            method: "synthetic".to_string(),
            goal_time_sec: Some(1200),
            ..Default::default()
        };
        assert_eq!(with_goal(&plan, None), plan);
        let updated = with_goal(
            &plan,
            Some(&GoalUpdate {
                goal_sec: 1300,
                from: goal,
            }),
        );
        assert_eq!(updated.goal_time_sec, Some(1300));
        assert_eq!(
            updated
                .goal_before_layoff
                .as_ref()
                .and_then(|goal| goal.layoff_last.as_deref()),
            Some("2026-03-01")
        );
        let basis = ProgressionBasisRecord {
            current_volume: 20.0,
            recent_longest_run: Some(8.0),
            current_volume_edited: true,
            recent_runs: Vec::new(),
        };
        assert_eq!(
            progression_basis_record(&progression_basis(&basis)),
            Some(basis)
        );
    }

    /// Mirrors `PlanIntentMappingTest.kt`.
    #[test]
    fn dated_spike_history_survives_the_generated_plan_record() {
        let run = RunVolume {
            date: d(2026, 3, 5),
            volume: 5000.0,
        };
        let stored = progression_basis_record(&ProgressionBasis {
            current_volume: Some(20_000.0),
            recent_runs: vec![run],
            ..Default::default()
        });

        assert_eq!(
            stored.as_ref().map(|stored| stored.recent_runs.clone()),
            Some(vec![RunVolumeRecord {
                date: "2026-03-05".to_string(),
                volume: 5000.0,
            }])
        );
        assert_eq!(
            stored.map(|stored| progression_basis(&stored).recent_runs),
            Some(vec![run])
        );
    }
}
