//! Maps intervals.icu DTOs and stored preference records to the plain domain types the rules,
//! classifier and verifier read — DtoMapping.kt.
//!
//! The Kotlin `object DtoMapping` is this module's public facade: every method delegates to the
//! private mapping module named after its Kotlin file. Kotlin overloads have no Rust counterpart,
//! so the two overloaded pairs split into distinct names — `athlete_run_sport_settings` /
//! `run_sport_settings` and `athlete_threshold_pace_sec_per_mi` / `threshold_pace_sec_per_mi`
//! (DECISIONS batch 38). Kotlin default arguments do not exist in Rust either, so `doc`'s
//! `single_paces` and `plan_record`'s `revised_from` are explicit parameters.

use std::collections::BTreeMap;

use runningcoach_data::dtos::{
    ActivityDetailDto, ActivityDto, AthleteDto, EventDto, FolderDto, SportSettingsDto, WellnessDto,
    WorkoutDocDto, WorkoutDto,
};
use runningcoach_data::preference_records::{
    AcceptedDeviationRecord, AwayPeriodRecord, DateRangeRecord, GoalBeforeLayoffRecord,
    InjuryReportRecord, ManualRaceRecord, PlanRecord, ProgressionBasisRecord, StretchRecord,
    WeekLevelsRecord,
};
use runningcoach_domain::accepted_deviation::AcceptedDeviation;
use runningcoach_domain::availability::{Availability, DayAvailability};
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::date_stretch::DateStretch;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::goal_before_layoff::{GoalBeforeLayoff, GoalUpdate};
use runningcoach_domain::injury_report::InjuryReport;
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::plan_generator::{DayNum, GeneratedPlan};
use runningcoach_domain::plan_intent::PlanIntent;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::run_activity::{ActivityInterval, RunActivity};
use runningcoach_domain::week_levels::WeekLevels;
use runningcoach_domain::wellness::WellnessRecord;
use runningcoach_domain::workout_model::WorkoutDoc;

use crate::{
    activity_mapping, athlete_mapping, away_period_mapping, calendar_mapping, deviation_mapping,
    generated_plan_record_mapping, plan_intent_mapping, workout_mapping, MappingError,
};

/// A single pace read back as a calendar workout widens into a band this far either side of it.
pub const SINGLE_PACE_SPREAD: f64 = workout_mapping::SINGLE_PACE_SPREAD;

/// [dto](ActivityDto) with the recorded intervals of [detail](ActivityDetailDto); an interval
/// without `elapsed_time` is dropped.
pub fn activity(
    dto: &ActivityDto,
    detail: Option<&ActivityDetailDto>,
) -> Result<RunActivity, MappingError> {
    activity_mapping::activity(dto, detail)
}

/// [detail](ActivityDetailDto)'s recorded intervals; an interval without `elapsed_time` is dropped.
pub fn intervals(detail: Option<&ActivityDetailDto>) -> Vec<ActivityInterval> {
    activity_mapping::intervals(detail)
}

/// One day of wellness data, dated by the record's `id`.
pub fn wellness(dto: &WellnessDto) -> Result<WellnessRecord, MappingError> {
    calendar_mapping::wellness(dto)
}

/// A calendar event dated by its `start_date_local` through its last covered day; a missing name is
/// empty.
pub fn event(dto: &EventDto) -> Result<CalendarEvent, MappingError> {
    calendar_mapping::event(dto)
}

/// The athlete's standing availability on each of the 7 weekdays, resolved as a span's is (AC 10,
/// 12, 13); a weekday the list leaves out, or a null list, is NORMAL. [log](the session's
/// diagnostic log) gets one line for any entries ignored for a missing or unknown weekday.
pub fn weekday_availability(
    athlete: &AthleteDto,
    log: &dyn Fn(&str),
) -> BTreeMap<DayNum, DayAvailability> {
    athlete_mapping::weekday_availability(athlete, log)
}

/// A plan folder; its start date is null when intervals.icu stores none.
pub fn folder(dto: &FolderDto) -> Result<FolderSnapshot, MappingError> {
    calendar_mapping::folder(dto)
}

/// A folder workout; [`WorkoutDto::folder_id`] is always set on workouts listed by folder.
pub fn workout(dto: &WorkoutDto) -> Result<PlanWorkout, MappingError> {
    workout_mapping::workout(dto)
}

/// The server-parsed steps of a workout; the doc's own `distance` total is not mapped, volume comes
/// from the steps. Kotlin defaults `single_paces` to false; Rust takes it explicitly.
pub fn doc(dto: Option<&WorkoutDocDto>, single_paces: bool) -> Option<WorkoutDoc> {
    workout_mapping::doc(dto, single_paces)
}

/// The athlete's first sport-settings record that covers `Run`: the one whose threshold pace is
/// theirs for running.
pub fn athlete_run_sport_settings(athlete: &AthleteDto) -> Option<&SportSettingsDto> {
    run_sport_settings(&athlete.sport_settings)
}

/// The first of [records] that covers `Run`, as `GET /sport-settings` or the athlete's profile
/// lists them.
pub fn run_sport_settings(records: &[SportSettingsDto]) -> Option<&SportSettingsDto> {
    athlete_mapping::run_sport_settings(records)
}

/// The athlete's running threshold pace in sec/mi, from [`athlete_run_sport_settings`].
pub fn athlete_threshold_pace_sec_per_mi(athlete: &AthleteDto) -> Option<f64> {
    athlete_run_sport_settings(athlete).and_then(threshold_pace_sec_per_mi)
}

/// [record]'s threshold pace in sec/mi; null when it has none.
pub fn threshold_pace_sec_per_mi(record: &SportSettingsDto) -> Option<f64> {
    athlete_mapping::threshold_pace_sec_per_mi(record)
}

/// The floor in bpm of the first of [record]'s heart-rate zones named for threshold (intervals.icu's
/// `SubThreshold` by default): one above the top of the zone below it. Null without zones, names or
/// such a zone above the lowest.
pub fn threshold_hr_floor(record: &SportSettingsDto) -> Option<f64> {
    athlete_mapping::threshold_hr_floor(record)
}

/// A race result the user entered, as stored in the preferences.
pub fn manual_race(r: &ManualRaceRecord) -> Result<ManualRaceResult, MappingError> {
    athlete_mapping::manual_race(r)
}

/// A plan's progression basis as its record stores it.
pub fn progression_basis(r: &ProgressionBasisRecord) -> ProgressionBasis {
    plan_intent_mapping::progression_basis(r)
}

/// The goal before the layoff the record stores; a record without `layoff_last` stands for its
/// first day only.
pub fn goal_before_layoff(r: &GoalBeforeLayoffRecord) -> Result<GoalBeforeLayoff, MappingError> {
    plan_intent_mapping::goal_before_layoff(r)
}

/// The goal as a record stores it.
pub fn goal_before_layoff_record(g: &GoalBeforeLayoff) -> GoalBeforeLayoffRecord {
    plan_intent_mapping::goal_before_layoff_record(g)
}

/// [basis] as a record stores it; null without a current volume, which rule 1 then takes from the
/// athlete's basis.
pub fn progression_basis_record(basis: &ProgressionBasis) -> Option<ProgressionBasisRecord> {
    plan_intent_mapping::progression_basis_record(basis)
}

/// An injury report as stored in the preferences; it is active while `resolved_on` is unset.
pub fn injury_report(r: &InjuryReportRecord) -> Result<InjuryReport, MappingError> {
    athlete_mapping::injury_report(r)
}

/// The record of [plan] written to folder [folder_id] for [athlete_id] under [owner_id] (SPEC AC
/// 131, 185): its spec's request values, basis, past-year peak and goal, and its intent. A Race plan
/// stores its goal race and a Post-race plan the race it recovers from, with its V_race; a Base or
/// Maintenance plan stores no race. [revised_from] names the folder a revised plan replaces. Kotlin
/// defaults it to null; Rust takes it explicitly.
pub fn plan_record(
    plan: &GeneratedPlan,
    folder_id: i64,
    owner_id: &str,
    athlete_id: &str,
    revised_from: Option<i64>,
) -> PlanRecord {
    generated_plan_record_mapping::plan_record(plan, folder_id, owner_id, athlete_id, revised_from)
}

/// This record storing [intent], [`plan_intent`]'s inverse (SPEC AC 185, 224): its plan type, taper
/// weeks, down weeks, the volumes and longest runs of the weeks they replaced, its away stretches
/// and the [limited_spans] its limited stretches are, each with its cap, its limited weekdays, run
/// caps, levels, realigned layoff and build day. The Kotlin extension `PlanRecord.withIntent` is a
/// free function taking the record first.
pub fn with_intent(
    record: &PlanRecord,
    intent: &PlanIntent,
    limited_spans: &[(DateStretch, Option<i32>)],
) -> PlanRecord {
    plan_intent_mapping::with_intent(record, intent, limited_spans)
}

/// This record with the goal [update] moves, its goal before the layoff the goal before the
/// stretches it moved for (SPEC AC 215, 148); without one, the goal it stores already. The Kotlin
/// extension `PlanRecord.withGoal` is a free function taking the record first.
pub fn with_goal(record: &PlanRecord, update: Option<&GoalUpdate>) -> PlanRecord {
    plan_intent_mapping::with_goal(record, update)
}

/// The intent [record] stores (SPEC AC 185–187): every field as [`plan_record`] wrote it, its
/// limited spans merged back into maximal limited stretches, and those with a cap into maximal
/// capped ones, and a Race plan's race week as its method plans it for the race distance. A record
/// from before intents were stored reads as a Race plan with down weeks Off and nothing else.
pub fn plan_intent(record: &PlanRecord) -> Result<PlanIntent, MappingError> {
    plan_intent_mapping::plan_intent(record)
}

/// The accepted deviations [record] stores (move SPEC AC 110), as the domain reads them; an entry
/// whose dates do not parse is left out rather than failing the record.
pub fn accepted_deviations(record: &PlanRecord) -> Vec<AcceptedDeviation> {
    deviation_mapping::accepted_deviations(record)
}

/// [deviation] as a record stores it.
pub fn accepted_deviation_record(deviation: &AcceptedDeviation) -> AcceptedDeviationRecord {
    deviation_mapping::accepted_deviation_record(deviation)
}

/// [dates] as a record stores a realigned plan's layoff.
pub fn date_range_record(dates: &DateStretch) -> DateRangeRecord {
    plan_intent_mapping::date_range_record(dates)
}

/// [levels] as a record stores them.
pub fn week_levels_record(levels: &WeekLevels) -> WeekLevelsRecord {
    plan_intent_mapping::week_levels_record(levels)
}

/// [dates] as a record stores a stretch with its [availability] and, for a limited one, its cap in
/// seconds. Kotlin's `internal`, as in the mapping module; unused until a tier-2 service writes a
/// stretch, as in Kotlin.
#[allow(dead_code)]
pub(crate) fn stretch_record(
    dates: &DateStretch,
    availability: Availability,
    cap_sec: Option<i32>,
) -> StretchRecord {
    plan_intent_mapping::stretch_record(dates, availability, cap_sec)
}

/// The days a stored stretch [r] covers. Kotlin's `internal`, as in the mapping module; unused
/// until a tier-2 service reads a stretch, as in Kotlin.
#[allow(dead_code)]
pub(crate) fn stretch(r: &StretchRecord) -> Result<DateStretch, MappingError> {
    plan_intent_mapping::stretch(r)
}

/// The athlete's away [periods] as AWAY spans, in stored order, each with a negative id, which no
/// intervals.icu event has, taken from the period's stable id, so it stays put through edits and
/// other periods' adds and deletes; a period's max minutes become its cap.
pub fn away_spans(periods: &[AwayPeriodRecord]) -> Result<Vec<CalendarSpan>, MappingError> {
    away_period_mapping::away_spans(periods)
}

/// What a pace in [units] is multiplied by to give seconds per mile: `secs/km` × 1.609, `secs/500m`
/// × 3.219; null for units that name no distance this reads (a percentage of threshold, say), whose
/// target is then reported unread.
pub fn seconds_per_mile_factor(units: &str) -> Option<f64> {
    workout_mapping::seconds_per_mile_factor(units)
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_data::dtos::{PaceTargetDto, StepDto};
    use runningcoach_domain::calendar_span::EventSpans;
    use runningcoach_domain::constants::METERS_PER_MILE;
    use runningcoach_domain::plan_generator;
    use runningcoach_domain::span_kind::SpanKind;
    use runningcoach_domain::vdot;
    use runningcoach_domain::workout_encoder as encoder;
    use runningcoach_domain::workout_model::{
        step_labels, DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode,
    };
    use std::cell::RefCell;
    use std::collections::{BTreeMap, BTreeSet};

    fn d(year: i32, month: u32, day: u32) -> chrono::NaiveDate {
        chrono::NaiveDate::from_ymd_opt(year, month, day).expect("a real date")
    }

    /// Kotlin's `List.single()`: the one item, or a failure.
    fn single<T: Clone>(items: Vec<T>) -> T {
        match items.as_slice() {
            [item] => item.clone(),
            _ => panic!("a single item"),
        }
    }

    fn single_leaf(doc: WorkoutDoc) -> LeafStep {
        match doc.steps.as_slice() {
            [StepNode::Leaf(leaf)] => leaf.clone(),
            _ => panic!("a single leaf step"),
        }
    }

    fn zones() -> vdot::PaceZones {
        vdot::zones(40.0)
    }

    fn written() -> Vec<StepNode> {
        let zones = zones();
        vec![
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::WARM_UP),
                None,
                Some(2.0 * METERS_PER_MILE),
                Some(DistanceUnit::MI),
                Some(zones.e),
                StepIntensity::Warmup,
            )),
            StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: vec![
                    LeafStep::new(
                        Some(step_labels::T),
                        None,
                        Some(1000.0),
                        Some(DistanceUnit::KM),
                        Some(zones.t),
                        StepIntensity::Interval,
                    ),
                    LeafStep::new(
                        Some(step_labels::WALK_BACK),
                        Some(90),
                        None,
                        None,
                        Some(zones.rest),
                        StepIntensity::Rest,
                    ),
                ],
            }),
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::EASY),
                Some(600),
                None,
                None,
                Some(zones.e),
                StepIntensity::Active,
            )),
            StepNode::Leaf(LeafStep::new(
                Some(step_labels::COOL_DOWN),
                None,
                Some(1.5 * METERS_PER_MILE),
                Some(DistanceUnit::MI),
                Some(zones.e),
                StepIntensity::Cooldown,
            )),
        ]
    }

    /// As intervals.icu parses a written step: the amount it was written with, a pace target, and no
    /// unit field.
    fn dto(leaf: &LeafStep) -> StepDto {
        StepDto {
            text: leaf.label.clone(),
            distance: leaf.distance_m,
            duration: leaf.duration_sec.map(|seconds| seconds as f64),
            intensity: Some(leaf.intensity.wire().to_string()),
            pace: leaf.pace.map(|pace| PaceTargetDto {
                start: Some(pace.fast_sec_per_mi),
                end: Some(pace.slow_sec_per_mi),
                units: Some("secs/mi".to_string()),
                value: None,
            }),
            reps: None,
            steps: None,
        }
    }

    fn dto_node(node: &StepNode) -> StepDto {
        match node {
            StepNode::Leaf(leaf) => dto(leaf),
            StepNode::Repeat(block) => StepDto {
                text: None,
                distance: None,
                duration: None,
                reps: Some(block.reps),
                steps: Some(block.steps.iter().map(dto).collect()),
                intensity: None,
                pace: None,
            },
        }
    }

    fn doc_dto(steps: Vec<StepDto>) -> WorkoutDocDto {
        WorkoutDocDto {
            distance: None,
            duration: None,
            steps,
        }
    }

    fn covered_days(end_date_local: Option<&str>) -> Vec<chrono::NaiveDate> {
        let event = event(&EventDto {
            id: 7,
            category: "SICK".to_string(),
            start_date_local: "2026-11-24T00:00:00".to_string(),
            name: Some("Cold".to_string()),
            plan_folder_id: None,
            plan_workout_id: None,
            end_date_local: end_date_local.map(str::to_string),
            description: None,
            training_availability: None,
            max_training_time: None,
            can_train_sports: None,
            r#type: None,
            distance: None,
            distance_target: None,
            external_id: None,
            workout_doc: None,
        })
        .expect("an event");
        let mut days = Vec::new();
        let mut day = event.date;
        while day <= event.last_date {
            days.push(day);
            day = day.succ_opt().expect("a next day");
        }
        days
    }

    fn events(json: &str) -> Vec<CalendarEvent> {
        serde_json::from_str::<Vec<EventDto>>(json)
            .expect("decodes")
            .iter()
            .map(|dto| event(dto).expect("an event"))
            .collect()
    }

    fn athlete(availability: &str) -> AthleteDto {
        serde_json::from_str(&format!(r#"{{"id":"i900041"{availability}}}"#)).expect("decodes")
    }

    /// [athlete]'s weekday availability with nothing to log; a log line fails the test.
    fn weekdays(athlete: &AthleteDto) -> BTreeMap<DayNum, DayAvailability> {
        weekday_availability(athlete, &|line: &str| panic!("unexpected log: {line}"))
    }

    /// Mirrors `DtoMappingTest.kt`'s `read-back distance steps stay distances within 1 m and time
    /// steps durations within 1 s (AC 7, 19)`.
    #[test]
    fn read_back_distance_steps_stay_distances_within_1_m_and_time_steps_durations_within_1_s() {
        let written = written();
        let mapped = doc(
            Some(&doc_dto(written.iter().map(dto_node).collect())),
            false,
        )
        .expect("a doc");

        assert_eq!(
            encoder::encode(&written, DistanceUnit::MI).expect("encodes"),
            encoder::encode(&mapped.steps, DistanceUnit::MI).expect("encodes")
        );
        let original_leaves = WorkoutDoc {
            steps: written.clone(),
        }
        .leaves();
        let read_leaves = mapped.leaves();
        for (original, read) in original_leaves.iter().zip(&read_leaves) {
            assert_eq!(original.distance_unit, read.distance_unit, "{read:?}");
            match original.distance_m {
                Some(distance) => {
                    assert!(
                        (distance - read.distance_m.expect("a distance")).abs() <= 1.0,
                        "{read:?}"
                    );
                    assert_eq!(read.duration_sec, None, "{read:?}");
                }
                None => {
                    assert!(
                        (original.duration_sec.expect("a duration")
                            - read.duration_sec.expect("a duration"))
                        .abs()
                            <= 1,
                        "{read:?}"
                    );
                    assert_eq!(read.distance_m, None, "{read:?}");
                }
            }
        }
    }

    /// Mirrors `DtoMappingTest.kt`'s `a read-back step with both a distance and a duration keeps both
    /// amounts and no unit, so it never becomes a distance (AC 19)`.
    #[test]
    fn a_read_back_step_with_both_a_distance_and_a_duration_keeps_both_amounts_and_no_unit_so_it_never_becomes_a_distance(
    ) {
        let both = StepDto {
            text: Some(step_labels::EASY.to_string()),
            distance: Some(2.0 * METERS_PER_MILE),
            duration: Some(1140.0),
            reps: None,
            steps: None,
            intensity: Some("active".to_string()),
            pace: None,
        };

        let leaf = single_leaf(doc(Some(&doc_dto(vec![both])), false).expect("a doc"));

        assert_eq!(leaf.distance_unit, None);
        assert_eq!(leaf.distance_m, Some(2.0 * METERS_PER_MILE));
        assert_eq!(leaf.duration_sec, Some(1140));
        assert_eq!(encoder::amount(&leaf).expect("an amount"), "19m");
    }

    /// Mirrors `DtoMappingTest.kt`'s `batch B COR-2 a pace target reads back from secs per any
    /// distance, and one in units it cannot read is named`.
    #[test]
    fn batch_b_cor_2_a_pace_target_reads_back_from_secs_per_any_distance_and_one_in_units_it_cannot_read_is_named(
    ) {
        let sec_per_mi = 540.0;
        let metres = [
            ("secs/mi", METERS_PER_MILE),
            ("secs/km", 1000.0),
            ("secs/100m", 100.0),
            ("secs/400m", 400.0),
            ("secs/500m", 500.0),
            ("secs/100y", 91.44),
            ("secs/m", 1.0),
        ];
        for (units, metres) in metres {
            let per_unit = sec_per_mi * metres / METERS_PER_MILE;
            let step = StepDto {
                text: Some(step_labels::EASY.to_string()),
                distance: Some(1000.0),
                duration: None,
                reps: None,
                steps: None,
                intensity: Some("active".to_string()),
                pace: Some(PaceTargetDto {
                    start: Some(per_unit),
                    end: Some(per_unit + 1.0),
                    units: Some(units.to_string()),
                    value: None,
                }),
            };
            let leaf = single_leaf(doc(Some(&doc_dto(vec![step])), false).expect("a doc"));
            assert!(
                (leaf.pace.expect(units).fast_sec_per_mi - sec_per_mi).abs() <= 1e-6,
                "{units}"
            );
            assert_eq!(leaf.unread_pace_units, None, "{units}");
        }
        let odd = StepDto {
            text: Some(step_labels::EASY.to_string()),
            distance: Some(1000.0),
            duration: None,
            reps: None,
            steps: None,
            intensity: Some("active".to_string()),
            pace: Some(PaceTargetDto {
                start: Some(95.0),
                end: Some(100.0),
                units: Some("%pace".to_string()),
                value: None,
            }),
        };
        let unread = single_leaf(doc(Some(&doc_dto(vec![odd])), false).expect("a doc"));
        assert_eq!(unread.pace, None);
        assert_eq!(unread.unread_pace_units.as_deref(), Some("%pace"));
    }

    /// Mirrors `DtoMappingTest.kt`'s `an exclusive midnight end covers each day up to the day before
    /// it (AC 21)`.
    #[test]
    fn an_exclusive_midnight_end_covers_each_day_up_to_the_day_before_it() {
        let days = covered_days(Some("2026-11-28T00:00:00"));

        assert_eq!(
            days,
            vec![
                d(2026, 11, 24),
                d(2026, 11, 25),
                d(2026, 11, 26),
                d(2026, 11, 27)
            ]
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `an exclusive end later in the day still covers that day`.
    #[test]
    fn an_exclusive_end_later_in_the_day_still_covers_that_day() {
        assert_eq!(
            covered_days(Some("2026-11-28T18:00:00")),
            vec![
                d(2026, 11, 24),
                d(2026, 11, 25),
                d(2026, 11, 26),
                d(2026, 11, 27),
                d(2026, 11, 28)
            ]
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `a WORKOUT event carries the steps intervals icu parsed from its
    /// description, and none without a workout_doc`.
    #[test]
    fn a_workout_event_carries_the_steps_intervals_icu_parsed_from_its_description_and_none_without_a_workout_doc(
    ) {
        let json = r#"{"id":9,"category":"WORKOUT","start_date_local":"2026-12-10T00:00:00","name":"Easy run","type":"Run","workout_doc":{"steps":[{"text":"Easy","distance":8000.0,"pace":{"start":330,"end":360,"units":"secs/km"}}]}}"#;

        let with_doc =
            event(&serde_json::from_str::<EventDto>(json).expect("decodes")).expect("an event");
        let bare = event(&EventDto {
            id: 10,
            category: "WORKOUT".to_string(),
            start_date_local: "2026-12-11T00:00:00".to_string(),
            name: Some("Tempo".to_string()),
            plan_folder_id: None,
            plan_workout_id: None,
            end_date_local: None,
            description: None,
            training_availability: None,
            max_training_time: None,
            can_train_sports: None,
            r#type: None,
            distance: None,
            distance_target: None,
            external_id: None,
            workout_doc: None,
        })
        .expect("an event");

        let leaves = with_doc.doc.as_ref().expect("a doc").leaves();
        let step = match leaves.as_slice() {
            [step] => step,
            _ => panic!("a single step"),
        };
        assert_eq!(step.label.as_deref(), Some("Easy"));
        assert_eq!(step.distance_m, Some(8000.0));
        assert_eq!(bare.doc, None);
    }

    /// Mirrors `DtoMappingTest.kt`'s `a calendar event's single pace target reads as a band one
    /// percent either side of it, a plan workout's as before`.
    #[test]
    fn a_calendar_events_single_pace_target_reads_as_a_band_one_percent_either_side_of_it_a_plan_workouts_as_before(
    ) {
        let single = StepDto {
            text: Some("Easy".to_string()),
            distance: Some(8000.0),
            duration: None,
            reps: None,
            steps: None,
            intensity: None,
            pace: Some(PaceTargetDto {
                start: None,
                end: None,
                units: Some("secs/km".to_string()),
                value: Some(300.0),
            }),
        };
        let zone = StepDto {
            text: Some("Easy".to_string()),
            distance: Some(8000.0),
            duration: None,
            reps: None,
            steps: None,
            intensity: None,
            pace: Some(PaceTargetDto {
                start: None,
                end: None,
                units: Some("pace_zone".to_string()),
                value: Some(2.0),
            }),
        };
        let parsed = doc_dto(vec![single, zone]);

        let event = doc(Some(&parsed), true).expect("a doc").leaves();
        let workout = doc(Some(&parsed), false).expect("a doc").leaves();

        let per_mi = 300.0 * METERS_PER_MILE / 1000.0;
        let pace = event[0].pace.as_ref().expect("a pace");
        assert!((pace.fast_sec_per_mi - per_mi * 0.99).abs() <= 1e-9);
        assert!((pace.slow_sec_per_mi - per_mi * 1.01).abs() <= 1e-9);
        assert!((event[0].stated_pace.expect("a stated pace") - per_mi).abs() <= 1e-9);
        assert_eq!(event[1].pace, None);
        assert_eq!(event[1].unread_pace_units.as_deref(), Some("pace_zone"));
        // A plan's folder workout reads a single value as no pace target, silently, as before (RR-3).
        let paces: Vec<Option<PaceBand>> = workout.iter().map(|it| it.pace).collect();
        assert_eq!(paces, vec![None, None]);
        let unread: Vec<Option<String>> = workout
            .iter()
            .map(|it| it.unread_pace_units.clone())
            .collect();
        assert_eq!(unread, vec![None, None]);
    }

    /// Mirrors `DtoMappingTest.kt`'s `an event carries its description as the span note`.
    #[test]
    fn an_event_carries_its_description_as_the_span_note() {
        let event = event(&EventDto {
            id: 8,
            category: "HOLIDAY".to_string(),
            start_date_local: "2026-12-21T00:00:00".to_string(),
            name: Some("Lisbon".to_string()),
            plan_folder_id: None,
            plan_workout_id: None,
            end_date_local: Some("2027-01-02T00:00:00".to_string()),
            description: Some("No running".to_string()),
            training_availability: None,
            max_training_time: None,
            can_train_sports: None,
            r#type: None,
            distance: None,
            distance_target: None,
            external_id: None,
            workout_doc: None,
        })
        .expect("an event");

        let span = single(EventSpans::spans(&[event]));

        assert_eq!(span.last, d(2027, 1, 1));
        assert_eq!(span.note.as_deref(), Some("No running"));
    }

    /// Mirrors `DtoMappingTest.kt`'s `a missing end, an end on the start or an end before it covers
    /// only the start (AC 22, 23)`.
    #[test]
    fn a_missing_end_an_end_on_the_start_or_an_end_before_it_covers_only_the_start() {
        for end in [
            None,
            Some("2026-11-24T00:00:00"),
            Some("2026-11-20T00:00:00"),
        ] {
            assert_eq!(covered_days(end), vec![d(2026, 11, 24)], "end {end:?}");
        }
    }

    /// Mirrors `DtoMappingTest.kt`'s `the Run sport settings are the first record covering Run,
    /// whatever comes before it, and its pace is in sec per mi`.
    #[test]
    fn the_run_sport_settings_are_the_first_record_covering_run_whatever_comes_before_it_and_its_pace_is_in_sec_per_mi(
    ) {
        let records = vec![
            SportSettingsDto {
                id: Some(1),
                types: vec!["Ride".to_string(), "VirtualRide".to_string()],
                threshold_pace: Some(9.5),
                hr_zones: None,
                hr_zone_names: None,
            },
            SportSettingsDto {
                id: Some(2),
                types: vec!["TrailRun".to_string(), "Run".to_string()],
                threshold_pace: Some(2.5),
                hr_zones: None,
                hr_zone_names: None,
            },
            SportSettingsDto {
                id: Some(3),
                types: vec!["Run".to_string()],
                threshold_pace: Some(3.0),
                hr_zones: None,
                hr_zone_names: None,
            },
        ];
        let athlete = AthleteDto {
            id: "i900041".to_string(),
            name: None,
            sport_settings: records.clone(),
            measurement_preference: None,
            form_as_percent: None,
            training_availability: None,
            timezone: None,
        };

        assert_eq!(run_sport_settings(&records).and_then(|it| it.id), Some(2));
        assert_eq!(
            athlete_run_sport_settings(&athlete).and_then(|it| it.id),
            Some(2)
        );
        assert!(
            (athlete_threshold_pace_sec_per_mi(&athlete).expect("a pace") - METERS_PER_MILE / 2.5)
                .abs()
                <= 1e-9
        );
        assert_eq!(run_sport_settings(&records[..1]), None);
        let partial = AthleteDto {
            sport_settings: records[..1].to_vec(),
            ..athlete
        };
        assert_eq!(athlete_threshold_pace_sec_per_mi(&partial), None);
        assert_eq!(
            threshold_pace_sec_per_mi(&SportSettingsDto {
                id: Some(2),
                types: vec!["Run".to_string()],
                threshold_pace: Some(0.0),
                hr_zones: None,
                hr_zone_names: None,
            }),
            None
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `the threshold heart-rate floor is one above the top of the zone
    /// below the first zone named for threshold`.
    #[test]
    fn the_threshold_heart_rate_floor_is_one_above_the_top_of_the_zone_below_the_first_zone_named_for_threshold(
    ) {
        let json = r#"{"id":2,"types":["Run"],"hr_zones":[140,152,160,170,176,182,195],"hr_zone_names":["Recovery","Aerobic","Tempo","SubThreshold","SuperThreshold","Aerobic Capacity","Anaerobic"]}"#;
        let record: SportSettingsDto = serde_json::from_str(json).expect("decodes");

        assert_eq!(threshold_hr_floor(&record), Some(161.0));
        let mut no_names = record.clone();
        no_names.hr_zone_names = None;
        assert_eq!(threshold_hr_floor(&no_names), None);
        let mut no_zones = record.clone();
        no_zones.hr_zones = None;
        assert_eq!(threshold_hr_floor(&no_zones), None);
        let mut unnamed = record.clone();
        unnamed.hr_zone_names = Some(
            ["Z1", "Z2", "Z3", "Z4", "Z5", "Z6", "Z7"]
                .iter()
                .map(|name| name.to_string())
                .collect(),
        );
        assert_eq!(threshold_hr_floor(&unnamed), None);
        let mut threshold_first = record.clone();
        threshold_first.hr_zone_names = Some(vec!["Threshold".to_string(), "Above".to_string()]);
        assert_eq!(threshold_hr_floor(&threshold_first), None);
    }

    /// Mirrors `DtoMappingTest.kt`'s `the goal before a layoff keeps the layoff's last day, and a
    /// record without one stands for its first day`.
    #[test]
    fn the_goal_before_a_layoff_keeps_the_layoffs_last_day_and_a_record_without_one_stands_for_its_first_day(
    ) {
        let moved = GoalBeforeLayoff {
            layoff_start: d(2027, 3, 4),
            goal_sec: 3120,
            layoff_last: d(2027, 3, 13),
        };

        assert_eq!(
            goal_before_layoff_record(&moved),
            GoalBeforeLayoffRecord {
                layoff_start: "2027-03-04".to_string(),
                goal_time_sec: 3120,
                layoff_last: Some("2027-03-13".to_string()),
            }
        );
        let record = goal_before_layoff_record(&moved);
        assert_eq!(goal_before_layoff(&record).expect("a goal"), moved);
        let legacy = goal_before_layoff(&GoalBeforeLayoffRecord {
            layoff_start: "2027-03-04".to_string(),
            goal_time_sec: 3120,
            layoff_last: None,
        })
        .expect("a goal");
        assert_eq!(legacy.layoff_last, d(2027, 3, 4));
        assert!(legacy.overlaps(d(2027, 3, 1), d(2027, 3, 4)));
        assert!(!legacy.overlaps(d(2027, 3, 5), d(2027, 3, 20)));
    }

    /// Mirrors `DtoMappingTest.kt`'s `an event's training availability, cap and sports map onto the
    /// event and its span (AC 8)`.
    #[test]
    fn an_events_training_availability_cap_and_sports_map_onto_the_event_and_its_span() {
        let event = single(events(
            r#"[{"id":9,"category":"INJURED","start_date_local":"2027-03-01T00:00:00","end_date_local":"2027-03-05T00:00:00","name":"Calf","training_availability":"LIMITED","max_training_time":2700,"can_train_sports":["Run","Ride"],"type":"Run","distance":5000.0,"distance_target":10000.0}]"#,
        ));

        assert_eq!(event.training_availability.as_deref(), Some("LIMITED"));
        assert_eq!(event.max_training_time_sec, Some(2700));
        assert_eq!(
            event.can_train_sports,
            Some(vec!["Run".to_string(), "Ride".to_string()])
        );
        assert_eq!(event.r#type.as_deref(), Some("Run"));
        assert_eq!(event.distance_m, Some(5000.0));
        assert_eq!(event.distance_target_m, Some(10000.0));
        let span = single(EventSpans::spans(&[event]));
        assert_eq!(span.availability, Availability::Limited);
        assert_eq!(span.cap_sec, Some(2700));
        assert_eq!(
            span.can_train_sports,
            Some(vec!["Run".to_string(), "Ride".to_string()])
        );
        assert_eq!(span.last, d(2027, 3, 4));
    }

    /// Mirrors `DtoMappingTest.kt`'s `a SICK, INJURED or HOLIDAY event without availability, or with
    /// an unknown one, is UNAVAILABLE (AC 9)`.
    #[test]
    fn a_sick_injured_or_holiday_event_without_availability_or_with_an_unknown_one_is_unavailable()
    {
        let spans = EventSpans::spans(&events(
            r#"[{"id":1,"category":"HOLIDAY","start_date_local":"2027-03-01T00:00:00"},{"id":2,"category":"SICK","start_date_local":"2027-03-01T00:00:00","training_availability":"MAYBE"},{"id":3,"category":"INJURED","start_date_local":"2027-03-01T00:00:00","training_availability":"NORMAL"}]"#,
        ));

        assert_eq!(
            spans.iter().map(|it| it.availability).collect::<Vec<_>>(),
            vec![
                Availability::Unavailable,
                Availability::Unavailable,
                Availability::Normal
            ]
        );
        assert!(spans
            .iter()
            .all(|it| it.cap_sec.is_none() && it.can_train_sports.is_none()));
    }

    /// Mirrors `DtoMappingTest.kt`'s `no intervals icu event category maps to an away span`.
    #[test]
    fn no_intervals_icu_event_category_maps_to_an_away_span() {
        let away =
            events(r#"[{"id":1,"category":"AWAY","start_date_local":"2027-03-01T00:00:00"}]"#);

        assert!(EventSpans::spans(&away).is_empty());
    }

    /// Mirrors `DtoMappingTest.kt`'s `the athlete's weekday availability maps listed days and leaves
    /// the rest NORMAL (AC 10)`.
    #[test]
    fn the_athletes_weekday_availability_maps_listed_days_and_leaves_the_rest_normal() {
        // ISO day numbers: 2 is Tuesday, 4 is Thursday, 5 is Friday.
        let athlete = athlete(
            r#","training_availability":[{"day_of_week":2,"training_availability":"UNAVAILABLE","max_training_time":600},{"day_of_week":4,"training_availability":"LIMITED","max_training_time":2700},{"day_of_week":5,"training_availability":"LIMITED","max_training_time":1800,"can_train_sports":["Ride"]}]"#,
        );

        let weekdays = weekdays(&athlete);

        let all_days: BTreeSet<DayNum> = (plan_generator::MON..=plan_generator::SUN).collect();
        assert_eq!(weekdays.keys().copied().collect::<BTreeSet<_>>(), all_days);
        // A cap belongs only to a LIMITED day.
        assert_eq!(
            weekdays[&plan_generator::TUE],
            DayAvailability {
                availability: Availability::Unavailable,
                cap_sec: None
            }
        );
        assert_eq!(
            weekdays[&plan_generator::THU],
            DayAvailability {
                availability: Availability::Limited,
                cap_sec: Some(45 * 60)
            }
        );
        // A LIMITED weekday with no running sport is unavailable, as on a span (AC 12).
        assert_eq!(
            weekdays[&plan_generator::FRI],
            DayAvailability {
                availability: Availability::Unavailable,
                cap_sec: None
            }
        );
        let others: BTreeSet<DayNum> = all_days
            .difference(&BTreeSet::from([
                plan_generator::TUE,
                plan_generator::THU,
                plan_generator::FRI,
            ]))
            .copied()
            .collect();
        for day in others {
            assert_eq!(weekdays[&day], DayAvailability::NORMAL, "{weekdays:?}");
        }
    }

    /// Mirrors `DtoMappingTest.kt`'s `a missing, null or empty weekday availability list leaves every
    /// weekday NORMAL (AC 10)`.
    #[test]
    fn a_missing_null_or_empty_weekday_availability_list_leaves_every_weekday_normal() {
        let all_normal: BTreeMap<DayNum, DayAvailability> = (plan_generator::MON
            ..=plan_generator::SUN)
            .map(|day| (day, DayAvailability::NORMAL))
            .collect();

        assert_eq!(weekdays(&athlete("")), all_normal);
        assert_eq!(
            weekdays(&athlete(r#","training_availability":null"#)),
            all_normal
        );
        assert_eq!(
            weekdays(&athlete(r#","training_availability":[]"#)),
            all_normal
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `explicit nulls in the athlete's and an event's availability
    /// fields decode as missing`.
    #[test]
    fn explicit_nulls_in_the_athletes_and_an_events_availability_fields_decode_as_missing() {
        let athlete = athlete(
            r#","name":null,"training_availability":[{"day_of_week":3,"training_availability":null,"max_training_time":null,"can_train_sports":null}]"#,
        );
        let event = single(events(
            r#"[{"id":1,"category":"SICK","start_date_local":"2027-03-01T00:00:00","training_availability":null,"max_training_time":null,"can_train_sports":null,"type":null,"distance":null,"distance_target":null}]"#,
        ));

        // A listed day without an availability is UNAVAILABLE, as an event without one is (AC 9).
        assert_eq!(
            weekdays(&athlete)[&plan_generator::WED],
            DayAvailability {
                availability: Availability::Unavailable,
                cap_sec: None
            }
        );
        assert_eq!(
            single(EventSpans::spans(&[event])),
            CalendarSpan::new(
                1,
                SpanKind::Sick,
                d(2027, 3, 1),
                d(2027, 3, 1),
                "",
                None,
                Availability::Unavailable
            )
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `day_of_week 0 is Sunday as well as 7, and any other day is
    /// ignored with one log line`.
    #[test]
    fn day_of_week_0_is_sunday_as_well_as_7_and_any_other_day_is_ignored_with_one_log_line() {
        let logged = RefCell::new(Vec::new());
        let with_bad_days = athlete(
            r#","training_availability":[{"day_of_week":0,"training_availability":"UNAVAILABLE"},{"day_of_week":8,"training_availability":"UNAVAILABLE"},{"day_of_week":-1,"training_availability":"LIMITED"},{"training_availability":"UNAVAILABLE"}]"#,
        );

        let listed = weekday_availability(&with_bad_days, &|line: &str| {
            logged.borrow_mut().push(line.to_string())
        });

        assert_eq!(
            listed[&plan_generator::SUN],
            DayAvailability {
                availability: Availability::Unavailable,
                cap_sec: None
            }
        );
        for day in
            (plan_generator::MON..=plan_generator::SUN).filter(|day| *day != plan_generator::SUN)
        {
            assert_eq!(listed[&day], DayAvailability::NORMAL, "{listed:?}");
        }
        {
            let logged = logged.borrow();
            assert_eq!(logged.len(), 1, "{logged:?}");
            assert!(
                ["8", "-1", "null"].iter().all(|it| logged[0].contains(it)),
                "{}",
                logged[0]
            );
        }
        let sunday = weekdays(&athlete(
            r#","training_availability":[{"day_of_week":7,"training_availability":"LIMITED","max_training_time":1800}]"#,
        ));
        assert_eq!(
            sunday[&plan_generator::SUN],
            DayAvailability {
                availability: Availability::Limited,
                cap_sec: Some(1800)
            }
        );
    }

    /// Mirrors `DtoMappingTest.kt`'s `away periods become AWAY spans in stored order, with negative
    /// ids from their stable ids and minutes as a cap`.
    #[test]
    fn away_periods_become_away_spans_in_stored_order_with_negative_ids_from_their_stable_ids_and_minutes_as_a_cap(
    ) {
        let periods = vec![
            AwayPeriodRecord {
                first: "2027-04-05".to_string(),
                last: "2027-04-09".to_string(),
                availability: "LIMITED".to_string(),
                max_minutes: Some(30),
                note: Some("Course".to_string()),
                id: None,
            },
            AwayPeriodRecord {
                first: "2027-03-10".to_string(),
                last: "2027-03-12".to_string(),
                availability: "UNAVAILABLE".to_string(),
                max_minutes: None,
                note: None,
                id: None,
            },
            AwayPeriodRecord {
                first: "2027-03-10".to_string(),
                last: "2027-03-11".to_string(),
                availability: "NORMAL".to_string(),
                max_minutes: None,
                note: None,
                id: None,
            },
        ];

        let spans = away_spans(&periods).expect("spans");

        assert!(spans.iter().all(|it| it.event_id < 0));
        assert_eq!(
            spans
                .iter()
                .map(|it| it.event_id)
                .collect::<BTreeSet<_>>()
                .len(),
            3
        );
        assert!(spans
            .iter()
            .all(|it| it.kind == SpanKind::Away && it.name.is_empty()));
        assert_eq!(
            spans.iter().map(|it| it.availability).collect::<Vec<_>>(),
            vec![
                Availability::Limited,
                Availability::Unavailable,
                Availability::Normal
            ]
        );
        assert_eq!(
            spans.iter().map(|it| it.last).collect::<Vec<_>>(),
            vec![d(2027, 4, 9), d(2027, 3, 12), d(2027, 3, 11)]
        );
        assert_eq!(
            spans.iter().map(|it| it.cap_sec).collect::<Vec<_>>(),
            vec![Some(1800), None, None]
        );
        assert_eq!(spans[0].note.as_deref(), Some("Course"));
        // A period added before the others in time keeps every existing span's id.
        let mut extended = periods.clone();
        extended.push(AwayPeriodRecord {
            first: "2027-01-01".to_string(),
            last: "2027-01-02".to_string(),
            availability: "UNAVAILABLE".to_string(),
            max_minutes: None,
            note: None,
            id: None,
        });
        let extended_spans = away_spans(&extended).expect("spans");
        assert_eq!(
            spans.as_slice(),
            &extended_spans[..extended_spans.len() - 1]
        );
        // Once stored with ids, deleting a period keeps every other span's id.
        let stored: Vec<AwayPeriodRecord> = periods
            .iter()
            .enumerate()
            .map(|(index, period)| {
                let mut stored = period.clone();
                stored.id = Some(period.stable_id(index as i32));
                stored
            })
            .collect();
        assert_eq!(
            &spans[1..],
            away_spans(&stored[1..]).expect("spans").as_slice()
        );
        assert_eq!(
            single(away_spans(&[stored[2].clone()]).expect("spans")).event_id,
            spans[2].event_id
        );
    }
}
