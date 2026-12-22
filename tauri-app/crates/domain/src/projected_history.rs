//! History the plan builder assumes is complete by a future plan's start date — ProjectedHistory.kt.

use crate::num::KotlinSum;
use std::collections::{BTreeSet, HashMap};

use chrono::{Duration, NaiveDate};

use crate::analytics;
use crate::anchor::{self, AnchorCandidate, AnchorSource};
use crate::calendar_event::CalendarEvent;
use crate::calendar_math;
use crate::calendar_span::CalendarSpan;
use crate::calendar_workouts::CalendarWorkouts;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::{FIVE_K_M, RUN_TYPES};
use crate::date_stretch::days_between_long;
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::num::kotlin_round;
use crate::plan_workout::PlanWorkout;
use crate::run_activity::RunActivity;
use crate::training_method::{MethodBands, TrainingMethod};
use crate::vdot;
use crate::workout_classifier;
use crate::workout_model::{
    DistanceUnit, LeafStep, StepIntensity, StepNode, VolumeUnit, WorkoutDoc,
};

/// The folder id a projected calendar is read from: no intervals.icu folder has it.
const PROJECTED_FOLDER_ID: i64 = -2;

/// History the plan builder assumes is complete by a future plan's start date.
#[derive(Debug, Clone, PartialEq)]
pub struct ProjectedHistory {
    pub activities: Vec<RunActivity>,
    pub quality_weeks: i32,
    pub covered_future_weeks: i32,
    pub as_of: NaiveDate,
    /// Pending workouts before the start week, paired with dates for estimated CTL/ATL loads.
    pub planned_workouts: Vec<(NaiveDate, PlanWorkout)>,
}

impl ProjectedHistory {
    pub fn has_future_coverage(&self) -> bool {
        self.covered_future_weeks > 0
    }
}

/// A start is future only when its Monday–Sunday week is after the current week.
pub fn is_future_start(today: NaiveDate, start: NaiveDate) -> bool {
    calendar_math::monday_on_or_before(start) > calendar_math::monday_on_or_before(today)
}

/// The Monday on or before `start`; the partial start week does not enter the projected history.
pub fn history_as_of(start: NaiveDate) -> NaiveDate {
    calendar_math::monday_on_or_before(start)
}

/// Builds projected history from completed activities and the athlete's current calendar.
pub fn build(
    history: &[RunActivity],
    events: &[CalendarEvent],
    today: NaiveDate,
    start: NaiveDate,
    method: &TrainingMethod,
    bands: Option<&MethodBands>,
    spans: &[CalendarSpan],
) -> Option<ProjectedHistory> {
    if !is_future_start(today, start) {
        return None;
    }

    let start_week = calendar_math::monday_on_or_before(start);
    let planned: Vec<&CalendarEvent> = events
        .iter()
        .filter(|e| {
            e.category == CalendarEvent::WORKOUT
                && e.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
                && e.date >= today
                && e.date < start_week
        })
        .collect();
    let completed_events: BTreeSet<i64> = history
        .iter()
        .filter(|a| a.start_date_local.date() <= today)
        .filter_map(|a| a.paired_event_id)
        .collect();
    let unpaired_run_logged_today = history.iter().any(|a| {
        a.start_date_local.date() == today
            && a.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
            && a.paired_event_id.is_none()
    });
    let pending: Vec<&CalendarEvent> = planned
        .iter()
        .filter(|e| {
            !completed_events.contains(&e.id) && !(unpaired_run_logged_today && e.date == today)
        })
        .copied()
        .collect();
    let monday: Option<NaiveDate> = planned
        .iter()
        .map(|e| e.date)
        .min()
        .map(calendar_math::monday_on_or_before);
    let workouts: Vec<PlanWorkout> = match monday {
        None => Vec::new(),
        Some(monday) => planned
            .iter()
            .map(|e| PlanWorkout {
                id: e.id,
                folder_id: PROJECTED_FOLDER_ID,
                day: days_between_long(monday, e.date) as i32,
                name: e.name.clone(),
                description: e.description.clone(),
                doc: e
                    .doc
                    .clone()
                    .filter(|d| CalendarWorkouts::is_readable(Some(d)))
                    .or_else(|| fallback_doc(e))
                    .or_else(|| e.doc.clone()),
            })
            .collect(),
    };
    let classified: Vec<ClassifiedWorkout> = match monday {
        None => Vec::new(),
        Some(monday) => {
            let folder = FolderSnapshot {
                id: PROJECTED_FOLDER_ID,
                name: "Projected calendar".to_string(),
                start_date: Some(monday),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            };
            workout_classifier::classify_calendar(
                &folder,
                &workouts,
                method,
                bands,
                DistanceUnit::MI,
                &BTreeSet::new(),
            )
            .workouts
        }
    };
    let classified_by_id: HashMap<i64, &ClassifiedWorkout> =
        classified.iter().map(|cw| (cw.workout.id, cw)).collect();
    let projected_activities: Vec<RunActivity> = pending
        .iter()
        .filter_map(|event| {
            let workout = classified_by_id.get(&event.id).copied()?;
            let distance = if method.volume_unit() == VolumeUnit::DistanceM {
                workout.volume
            } else {
                workout.zone_distance_m.values().kotlin_sum()
            };
            let moving_time = if method.volume_unit() == VolumeUnit::TimeSec {
                workout.volume
            } else {
                workout.zone_time_sec.values().kotlin_sum()
            };
            Some(RunActivity {
                id: format!("calendar:{}", event.id),
                start_date_local: event.date.and_hms_opt(12, 0, 0).expect("a real time"),
                r#type: event.r#type.clone(),
                distance_m: Some(distance),
                moving_time_sec: as_seconds(moving_time),
                elapsed_time_sec: as_seconds(moving_time),
                race: workout.kind == WorkoutKind::Race,
                paired_event_id: Some(event.id),
                intervals: vec![],
                name: Some(event.name.clone()),
                average_heartrate: None,
                icu_training_load: None,
            })
        })
        .collect();
    let current_week = calendar_math::monday_on_or_before(today);
    let completed_run_weeks: BTreeSet<NaiveDate> = history
        .iter()
        .filter(|a| a.start_date_local.date() <= today && analytics::counts_for_volume(a))
        .map(|a| calendar_math::monday_on_or_before(a.start_date_local.date()))
        .collect();
    let planned_run_weeks: BTreeSet<NaiveDate> = projected_activities
        .iter()
        .filter(|a| analytics::counts_for_volume(a))
        .map(|a| calendar_math::monday_on_or_before(a.start_date_local.date()))
        .collect();
    let mut covered_future_weeks = 0;
    let mut last_covered_week = current_week;
    let mut week = current_week;
    while week < start_week {
        let has_planned_run = planned_run_weeks.contains(&week);
        if restricted_week(spans, week) {
            if week > current_week && has_planned_run {
                covered_future_weeks += 1;
                last_covered_week = week;
            }
            week += Duration::weeks(1);
            continue;
        }
        if week == current_week {
            if !completed_run_weeks.contains(&week) && !has_planned_run {
                break;
            }
        } else {
            if !has_planned_run {
                break;
            }
            covered_future_weeks += 1;
            last_covered_week = week;
        }
        week += Duration::weeks(1);
    }
    let as_of = if covered_future_weeks > 0 {
        history_as_of(start).min(last_covered_week + Duration::weeks(1))
    } else {
        today
    };
    let quality_weeks = classified
        .iter()
        .filter(|cw| cw.kind == WorkoutKind::Quality)
        .map(|cw| calendar_math::monday_on_or_before(cw.date))
        .filter(|m| *m < as_of)
        .filter(|m| !restricted_week(spans, *m))
        .collect::<BTreeSet<NaiveDate>>()
        .len() as i32;
    Some(ProjectedHistory {
        activities: history
            .iter()
            .filter(|a| a.start_date_local.date() <= today)
            .cloned()
            .chain(projected_activities)
            .collect(),
        quality_weeks,
        covered_future_weeks,
        as_of,
        planned_workouts: pending
            .iter()
            .filter_map(|event| {
                let cw = classified_by_id.get(&event.id)?;
                Some((event.date, cw.workout.clone()))
            })
            .collect(),
    })
}

/// A projected VDOT is a conservative app interpretation of Daniels' guidance: only a real anchor,
/// after six distinct planned quality weeks at its current paces, and at most one VDOT point.
pub fn projected_anchor(
    base: Option<&AnchorCandidate>,
    quality_weeks: i32,
) -> Option<AnchorCandidate> {
    let base = base?;
    if base.source == AnchorSource::EasyRuns || quality_weeks < 6 {
        return None;
    }
    let vdot = anchor::anchor_vdot(base) + 1.0;
    let time = vdot::race_time_sec_or_null(vdot, FIVE_K_M)?;
    Some(AnchorCandidate {
        source: base.source,
        date: base.date,
        distance_m: FIVE_K_M,
        time_sec: time,
        activity_id: None,
    })
}

fn fallback_doc(event: &CalendarEvent) -> Option<WorkoutDoc> {
    let distance = (event.distance_m.or(event.distance_target_m)).filter(|&d| d > 0.0)?;
    Some(WorkoutDoc {
        steps: vec![StepNode::Leaf(LeafStep::new(
            None,
            None,
            Some(distance),
            Some(DistanceUnit::MI),
            None,
            StepIntensity::Active,
        ))],
    })
}

fn as_seconds(x: f64) -> Option<i32> {
    if x.is_finite() && x > 0.0 && x <= i32::MAX as f64 {
        Some(kotlin_round(x) as i32)
    } else {
        None
    }
}

fn restricted_week(spans: &[CalendarSpan], monday: NaiveDate) -> bool {
    spans
        .iter()
        .any(|s| s.restricts() && s.first < monday + Duration::weeks(1) && s.last >= monday)
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::anchor::anchor_vdot;
    use crate::availability::Availability;
    use crate::constants::METERS_PER_MILE;
    use crate::plan_generator::SUN;
    use crate::span_kind::SpanKind;
    use crate::training_method::{method_for, MethodId};
    use crate::workout_model::step_labels;

    /// Mirrors `ProjectedHistoryCommonTest.kt`.
    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn calendar_run(
        id: i64,
        date: NaiveDate,
        distance_m: f64,
        doc: Option<WorkoutDoc>,
    ) -> CalendarEvent {
        let mut event = CalendarEvent::new(
            id,
            CalendarEvent::WORKOUT,
            date,
            "Planned run",
            Some(8),
            Some(id),
        );
        event.r#type = Some("Run".to_string());
        event.distance_m = Some(distance_m);
        event.doc = Some(doc.unwrap_or_else(|| WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some("easy"),
                None,
                Some(distance_m),
                Some(DistanceUnit::MI),
                None,
                StepIntensity::Active,
            ))],
        }));
        event
    }

    fn span_name(kind: SpanKind) -> &'static str {
        match kind {
            SpanKind::Sick => "sick",
            SpanKind::Injured => "injured",
            SpanKind::Holiday => "holiday",
            SpanKind::Away => "away",
        }
    }

    fn restricted_span(id: i64, kind: SpanKind, first: NaiveDate, last: NaiveDate) -> CalendarSpan {
        CalendarSpan::new(
            id,
            kind,
            first,
            last,
            span_name(kind),
            None,
            Availability::Unavailable,
        )
    }

    fn today() -> NaiveDate {
        d(2026, 1, 5)
    }

    fn start() -> NaiveDate {
        d(2026, 2, 2)
    }

    #[test]
    fn future_calendar_runs_become_completed_history_for_starting_figures() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let mut events = Vec::new();
        for week in 0..4 {
            for day in [0, 1, 3, 6] {
                events.push(calendar_run(
                    week * 10 + day,
                    today + Duration::weeks(week) + Duration::days(day),
                    5.0 * METERS_PER_MILE,
                    None,
                ));
            }
        }

        let projection =
            build(&[], &events, today, start, &method, None, &[]).expect("a projection");

        assert_eq!(16, projection.planned_workouts.len());
        assert_eq!(d(2026, 2, 2), projection.as_of);
        let basis = analytics::volume_basis(
            &projection.activities,
            projection.as_of,
            VolumeUnit::DistanceM,
            &[],
            &[],
        );
        assert!(
            (20.0 * METERS_PER_MILE - basis.current_volume.expect("current volume")).abs() < 0.001
        );
        assert!(
            (5.0 * METERS_PER_MILE - basis.recent_longest_run.expect("longest run")).abs() < 0.001
        );
        let pattern = analytics::recent_run_pattern(&projection.activities, projection.as_of, &[])
            .expect("a pattern");
        assert_eq!(4, pattern.runs_per_week);
    }

    #[test]
    fn coverage_stops_at_the_last_scheduled_week_and_drops_a_non_monday_start_week() {
        let today = today();
        let method = method_for(MethodId::Daniels);
        let mut events = Vec::new();
        for week in 0..4 {
            for day in [0, 1, 3, 6] {
                events.push(calendar_run(
                    week * 10 + day,
                    today + Duration::weeks(week) + Duration::days(day),
                    5.0 * METERS_PER_MILE,
                    None,
                ));
            }
        }
        events.push(calendar_run(
            91,
            d(2026, 2, 3),
            30.0 * METERS_PER_MILE,
            None,
        ));
        let future_start = d(2026, 2, 4);

        let projection =
            build(&[], &events, today, future_start, &method, None, &[]).expect("a projection");
        let basis = analytics::volume_basis(
            &projection.activities,
            projection.as_of,
            VolumeUnit::DistanceM,
            &[],
            &[],
        );

        assert_eq!(d(2026, 2, 2), projection.as_of);
        assert_eq!(16, projection.planned_workouts.len());
        assert!(projection
            .planned_workouts
            .iter()
            .all(|(date, _)| *date < d(2026, 2, 2)));
        assert_eq!(3, projection.covered_future_weeks);
        assert!(projection.has_future_coverage());
        assert!(
            (20.0 * METERS_PER_MILE - basis.current_volume.expect("current volume")).abs() < 0.001
        );
        assert!(
            (5.0 * METERS_PER_MILE - basis.recent_longest_run.expect("longest run")).abs() < 0.001
        );
    }

    #[test]
    fn a_current_week_run_alone_does_not_provide_future_coverage() {
        let today = today();
        let method = method_for(MethodId::Daniels);
        let projection = build(
            &[],
            &[calendar_run(
                1,
                today + Duration::days(2),
                5.0 * METERS_PER_MILE,
                None,
            )],
            today,
            d(2026, 4, 6),
            &method,
            None,
            &[],
        )
        .expect("a projection");

        assert_eq!(0, projection.covered_future_weeks);
        assert!(!projection.has_future_coverage());
        assert_eq!(today, projection.as_of);
    }

    #[test]
    fn one_contiguous_future_run_week_is_enough_coverage() {
        let today = today();
        let method = method_for(MethodId::Daniels);
        let projection = build(
            &[],
            &[
                calendar_run(1, today + Duration::days(2), 5.0 * METERS_PER_MILE, None),
                calendar_run(2, today + Duration::days(9), 5.0 * METERS_PER_MILE, None),
            ],
            today,
            d(2026, 4, 6),
            &method,
            None,
            &[],
        )
        .expect("a projection");

        assert_eq!(1, projection.covered_future_weeks);
        assert!(projection.has_future_coverage());
        assert_eq!(d(2026, 1, 19), projection.as_of);
    }

    #[test]
    fn lone_distant_run_after_an_empty_week_does_not_extend_coverage() {
        let today = today();
        let method = method_for(MethodId::Daniels);
        let projection = build(
            &[],
            &[
                calendar_run(1, today + Duration::days(2), 5.0 * METERS_PER_MILE, None),
                calendar_run(2, today + Duration::days(23), 5.0 * METERS_PER_MILE, None),
            ],
            today,
            d(2026, 2, 2),
            &method,
            None,
            &[],
        )
        .expect("a projection");

        assert_eq!(0, projection.covered_future_weeks);
        assert!(!projection.has_future_coverage());
        assert_eq!(today, projection.as_of);
    }

    #[test]
    fn coverage_continues_across_an_empty_holiday_week() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let holiday = restricted_span(70, SpanKind::Holiday, d(2026, 1, 12), d(2026, 1, 18));
        let projection = build(
            &[],
            &[
                calendar_run(1, d(2026, 1, 7), 5.0 * METERS_PER_MILE, None),
                calendar_run(2, d(2026, 1, 21), 5.0 * METERS_PER_MILE, None),
            ],
            today,
            start,
            &method,
            None,
            &[holiday],
        )
        .expect("a projection");

        assert_eq!(1, projection.covered_future_weeks);
        assert!(projection.has_future_coverage());
        assert_eq!(d(2026, 1, 26), projection.as_of);
    }

    #[test]
    fn away_current_week_does_not_prevent_the_following_planned_week_from_starting_coverage() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let away = restricted_span(71, SpanKind::Away, d(2026, 1, 5), d(2026, 1, 11));
        let projection = build(
            &[],
            &[calendar_run(1, d(2026, 1, 14), 5.0 * METERS_PER_MILE, None)],
            today,
            start,
            &method,
            None,
            &[away],
        )
        .expect("a projection");

        assert_eq!(1, projection.covered_future_weeks);
        assert!(projection.has_future_coverage());
        assert_eq!(d(2026, 1, 19), projection.as_of);
    }

    #[test]
    fn planned_runs_in_a_restricted_week_still_count_as_coverage() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let holiday = restricted_span(72, SpanKind::Holiday, d(2026, 1, 12), d(2026, 1, 18));
        let projection = build(
            &[],
            &[
                calendar_run(1, d(2026, 1, 7), 5.0 * METERS_PER_MILE, None),
                calendar_run(2, d(2026, 1, 14), 5.0 * METERS_PER_MILE, None),
                calendar_run(3, d(2026, 1, 21), 5.0 * METERS_PER_MILE, None),
            ],
            today,
            start,
            &method,
            None,
            &[holiday],
        )
        .expect("a projection");

        assert_eq!(2, projection.covered_future_weeks);
        assert!(projection.has_future_coverage());
        assert_eq!(d(2026, 1, 26), projection.as_of);
    }

    #[test]
    fn duration_only_workout_without_a_pace_does_not_add_a_zero_distance_pattern_day() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let mut events = Vec::new();
        for week in 0..4 {
            let monday = today + Duration::weeks(week);
            for day in [0, 1, 2] {
                events.push(calendar_run(
                    week * 10 + day,
                    monday + Duration::days(day),
                    5.0 * METERS_PER_MILE,
                    None,
                ));
            }
            if week == 1 {
                events.push(calendar_run(
                    19,
                    monday + Duration::days(6),
                    0.0,
                    Some(WorkoutDoc {
                        steps: vec![StepNode::Leaf(LeafStep::new(
                            Some("easy"),
                            Some(600),
                            None,
                            None,
                            None,
                            StepIntensity::Active,
                        ))],
                    }),
                ));
            }
        }
        let projection =
            build(&[], &events, today, start, &method, None, &[]).expect("a projection");
        let pattern = analytics::recent_run_pattern(&projection.activities, projection.as_of, &[])
            .expect("a pattern");

        assert!(!pattern.run_days.contains(&SUN));
        assert_eq!(3, pattern.runs_per_week);
    }

    #[test]
    fn projected_volumes_reuse_calendar_classifier_walk_and_pace_rules() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let bands = method.bands(40.0).expect("bands for VDOT 40");
        let with_walk = WorkoutDoc {
            steps: vec![
                StepNode::Leaf(LeafStep::new(
                    Some("easy"),
                    None,
                    Some(5.0 * METERS_PER_MILE),
                    Some(DistanceUnit::MI),
                    Some(bands.e),
                    StepIntensity::Active,
                )),
                StepNode::Leaf(LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(60),
                    Some(0.1 * METERS_PER_MILE),
                    Some(DistanceUnit::MI),
                    Some(bands.rest),
                    StepIntensity::Rest,
                )),
            ],
        };
        let mut events = Vec::new();
        for week in 0..4 {
            events.push(calendar_run(
                week,
                today + Duration::weeks(week) + Duration::days(2),
                5.0 * METERS_PER_MILE,
                Some(with_walk.clone()),
            ));
        }

        let projection =
            build(&[], &events, today, start, &method, Some(&bands), &[]).expect("a projection");
        let basis = analytics::volume_basis(
            &projection.activities,
            projection.as_of,
            VolumeUnit::DistanceM,
            &[],
            &[],
        );
        let workouts: Vec<PlanWorkout> = events
            .iter()
            .enumerate()
            .map(|(i, e)| PlanWorkout {
                id: e.id,
                folder_id: -3,
                day: (i * 7 + 2) as i32,
                name: e.name.clone(),
                description: e.description.clone(),
                doc: e.doc.clone(),
            })
            .collect();
        let expected_run_volume = workout_classifier::classify_calendar(
            &FolderSnapshot {
                id: -3,
                name: "Calendar".to_string(),
                start_date: Some(calendar_math::monday_on_or_before(today)),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            &workouts,
            &method,
            Some(&bands),
            DistanceUnit::MI,
            &BTreeSet::new(),
        )
        .workouts
        .first()
        .expect("a classified workout")
        .volume;

        assert!(
            (expected_run_volume - basis.recent_longest_run.expect("longest run")).abs() < 0.001
        );
        assert!(
            expected_run_volume > 5.0 * METERS_PER_MILE,
            "calendar schedule volume counts its walk-back distance"
        );
    }

    #[test]
    fn paired_completed_run_is_not_counted_twice_and_calendar_date_is_authoritative() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let event = calendar_run(41, today, 5.0 * METERS_PER_MILE, None);
        let completed = RunActivity {
            id: "done".to_string(),
            start_date_local: event.date.and_hms_opt(8, 0, 0).expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(5.0 * METERS_PER_MILE),
            moving_time_sec: Some(1800),
            elapsed_time_sec: Some(1800),
            race: false,
            paired_event_id: Some(event.id),
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let moved = calendar_run(42, today + Duration::days(2), 5.0 * METERS_PER_MILE, None);

        let projection = build(
            &[completed],
            &[event.clone(), moved.clone()],
            today,
            start,
            &method,
            None,
            &[],
        )
        .expect("a projection");

        assert_eq!(1, projection.planned_workouts.len());
        assert_eq!(2, projection.activities.len());
        assert!(projection
            .activities
            .iter()
            .any(|a| a.start_date_local.date() == moved.date));
        assert!(!is_future_start(today, today + Duration::days(3)));
        assert!(build(
            &[],
            &[event],
            today,
            today + Duration::days(2),
            &method,
            None,
            &[]
        )
        .is_none());
    }

    #[test]
    fn unpaired_run_logged_today_suppresses_the_same_day_planned_event() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let event = calendar_run(49, today, 5.0 * METERS_PER_MILE, None);
        let completed = RunActivity {
            id: "unpaired".to_string(),
            start_date_local: today.and_hms_opt(8, 0, 0).expect("a real time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(5.0 * METERS_PER_MILE),
            moving_time_sec: Some(1800),
            elapsed_time_sec: Some(1800),
            race: false,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };

        let projection = build(
            std::slice::from_ref(&completed),
            &[event],
            today,
            start,
            &method,
            None,
            &[],
        )
        .expect("a projection");

        assert!(projection.planned_workouts.is_empty());
        assert_eq!(vec![completed], projection.activities);
    }

    #[test]
    fn restricted_calendar_weeks_are_excluded_by_the_same_history_rules() {
        let today = today();
        let start = start();
        let method = method_for(MethodId::Daniels);
        let mut events = Vec::new();
        for week in 0..4 {
            events.push(calendar_run(
                week,
                today + Duration::weeks(week) + Duration::days(2),
                (10.0 * (week as f64 + 1.0)) * METERS_PER_MILE,
                None,
            ));
        }
        let restricted = d(2026, 1, 19);
        let spans = vec![CalendarSpan::new(
            90,
            SpanKind::Injured,
            restricted,
            restricted + Duration::days(6),
            "Injured",
            None,
            Availability::Unavailable,
        )];
        let projection =
            build(&[], &events, today, start, &method, None, &[]).expect("a projection");
        let basis = analytics::volume_basis(
            &projection.activities,
            projection.as_of,
            VolumeUnit::DistanceM,
            &[],
            &spans,
        );

        assert!(
            ((70.0 / 3.0) * METERS_PER_MILE - basis.current_volume.expect("current volume")).abs()
                < 0.001,
            "10, 20 and 40 mi weeks; the injured week is left out"
        );
        assert_eq!(
            3,
            analytics::recent_run_pattern(&projection.activities, projection.as_of, &spans)
                .expect("a pattern")
                .runs_per_week
        );
    }

    #[test]
    fn vdot_projection_needs_six_quality_weeks_and_a_real_anchor_and_never_adds_more_than_one_point(
    ) {
        let today = today();
        let anchor = AnchorCandidate {
            source: AnchorSource::Race,
            date: today,
            distance_m: FIVE_K_M,
            time_sec: vdot::race_time_sec(40.0, FIVE_K_M).expect("a 5K time"),
            activity_id: Some("race".to_string()),
        };
        let easy = AnchorCandidate {
            source: AnchorSource::EasyRuns,
            activity_id: None,
            ..anchor.clone()
        };

        assert!(projected_anchor(None, 12).is_none());
        assert!(projected_anchor(Some(&easy), 12).is_none());
        assert!(projected_anchor(Some(&anchor), 5).is_none());
        let projected = projected_anchor(Some(&anchor), 12).expect("a projection");

        assert_eq!(anchor.source, projected.source);
        assert!((41.0 - anchor_vdot(&projected)).abs() < 0.02);
        assert_eq!(anchor.date, projected.date);
        assert!(
            projected.activity_id.is_none(),
            "a projection is not the measured activity"
        );
    }

    #[test]
    fn six_distinct_planned_quality_weeks_are_recognized() {
        let today = today();
        let method = method_for(MethodId::Daniels);
        let quality = LeafStep::new(
            Some("T"),
            None,
            Some(3.0 * METERS_PER_MILE),
            Some(DistanceUnit::MI),
            None,
            StepIntensity::Active,
        );
        let mut events = Vec::new();
        for week in 0..6 {
            events.push(calendar_run(
                week,
                today + Duration::weeks(week) + Duration::days(2),
                3.0 * METERS_PER_MILE,
                Some(WorkoutDoc {
                    steps: vec![StepNode::Leaf(quality.clone())],
                }),
            ));
        }

        let projection =
            build(&[], &events, today, d(2026, 3, 2), &method, None, &[]).expect("a projection");

        assert_eq!(6, projection.quality_weeks);
    }
}
