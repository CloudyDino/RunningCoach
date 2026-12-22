//! Mirrors `PlanRequestValidatorTest.kt`.

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate, Weekday};

use crate::anchor::{anchor_vdot, AnchorCandidate};
use crate::constants::{
    FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, MARATHON_M, METERS_PER_MILE, SECONDS_PER_MINUTE,
    TEN_K_M,
};
use crate::date_format::format_display_date;
use crate::decimal_format::format_one_decimal;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures::{self, five_k_anchor, today, GENEROUS_CEILING};
use crate::plan_generator::{self, DayNum, GeneratedPlan};
use crate::plan_goal::PlanGoalInput;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self as validator, PlanValidation, ValidationError};
use crate::plan_spec::PlanSpec;
use crate::plan_type::PlanType;
use crate::progression_rule::{self, ProgressionBasis};
use crate::safe_build_warning::SafeBuildWarning;
use crate::training_method::{DanielsMethod, SinglesMethod, TrainingMethod};
use crate::vdot;
use crate::workout_model::{DistanceUnit, VolumeUnit};

fn daniels() -> TrainingMethod {
    TrainingMethod::Daniels(DanielsMethod::default())
}

fn singles() -> TrainingMethod {
    TrainingMethod::Singles(SinglesMethod::default())
}

fn date(y: i32, m: u32, d: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(y, m, d).expect("a real date")
}

/// `PlanFixtures.request` with its Kotlin named defaults, set per field as the Kotlin calls name them.
struct Req {
    method: TrainingMethod,
    weeks: i32,
    runs_per_week: i32,
    unavailable_days: Vec<Weekday>,
    long_run_day: Weekday,
    race_distance_m: f64,
    ceiling: Option<f64>,
    anchor: Option<AnchorCandidate>,
    current_volume: Option<f64>,
}

fn req(method: TrainingMethod) -> Req {
    Req {
        method,
        weeks: 12,
        runs_per_week: 5,
        unavailable_days: vec![],
        long_run_day: Weekday::Sun,
        race_distance_m: TEN_K_M,
        ceiling: Some(GENEROUS_CEILING),
        anchor: Some(five_k_anchor()),
        current_volume: Some(GENEROUS_CEILING),
    }
}

impl Req {
    fn weeks(self, weeks: i32) -> Self {
        Req { weeks, ..self }
    }
    fn runs(self, runs_per_week: i32) -> Self {
        Req {
            runs_per_week,
            ..self
        }
    }
    fn unavailable(self, days: &[Weekday]) -> Self {
        Req {
            unavailable_days: days.to_vec(),
            ..self
        }
    }
    fn long_run_day(self, long_run_day: Weekday) -> Self {
        Req {
            long_run_day,
            ..self
        }
    }
    fn distance(self, race_distance_m: f64) -> Self {
        Req {
            race_distance_m,
            ..self
        }
    }
    fn ceiling(self, ceiling: Option<f64>) -> Self {
        Req { ceiling, ..self }
    }
    fn anchor(self, anchor: Option<AnchorCandidate>) -> Self {
        Req { anchor, ..self }
    }
    fn current(self, current_volume: Option<f64>) -> Self {
        Req {
            current_volume,
            ..self
        }
    }
    fn build(self) -> PlanRequest {
        // `chrono::Weekday` is not `Ord`, so the fixture takes no non-empty weekday set: the
        // request's `DayNum` set is filled in after, as the fixture itself maps it.
        let request = plan_fixtures::request(
            &self.method,
            self.weeks,
            self.runs_per_week,
            &BTreeSet::new(),
            self.long_run_day,
            self.race_distance_m,
            Weekday::Sat,
            self.ceiling,
            self.anchor,
            self.current_volume,
            None,
            None,
            &PlanAvailability::none(),
            &BTreeMap::new(),
            PlanType::Race,
            None,
            None,
            None,
        );
        PlanRequest {
            unavailable_days: self
                .unavailable_days
                .iter()
                .map(|day| day.num_days_from_monday() as DayNum)
                .collect(),
            ..request
        }
    }
}

fn with_ceiling(request: &PlanRequest, ceiling: f64) -> PlanRequest {
    PlanRequest {
        volume_ceiling: Some(ceiling),
        ..request.clone()
    }
}

fn errors(request: &PlanRequest) -> Vec<ValidationError> {
    match validator::validate(request) {
        PlanValidation::Invalid { errors } => errors,
        other => panic!("expected Invalid, got {other:?}"),
    }
}

fn fields(request: &PlanRequest) -> Vec<String> {
    errors(request).into_iter().map(|e| e.field).collect()
}

fn ok_spec(request: &PlanRequest) -> PlanSpec {
    match validator::validate(request) {
        PlanValidation::Ok { spec } => spec,
        other => panic!("expected Ok, got {other:?}"),
    }
}

fn assert_ok(request: &PlanRequest, context: &str) {
    let result = validator::validate(request);
    assert!(
        matches!(result, PlanValidation::Ok { .. }),
        "{context}: {result:?}"
    );
}

fn blocked(message: &str) -> PlanValidation {
    PlanValidation::Blocked {
        message: message.to_string(),
    }
}

fn anchor_at(time_sec: f64) -> AnchorCandidate {
    AnchorCandidate {
        time_sec,
        ..five_k_anchor()
    }
}

fn single(errors: &[ValidationError]) -> &ValidationError {
    assert_eq!(errors.len(), 1, "{errors:?}");
    &errors[0]
}

#[test]
fn no_anchor_blocks_generation_and_asks_for_a_hard_effort_or_race_result_ac_43() {
    let result = validator::validate(&req(daniels()).anchor(None).build());

    let PlanValidation::Blocked { message } = result else {
        panic!("expected Blocked, got {result:?}");
    };
    assert!(
        message.contains("hard effort") && message.contains("race result"),
        "{message}"
    );
}

#[test]
fn runs_per_week_outside_3_to_7_is_rejected_on_runs_per_week_ac_52() {
    for runs in [2, 8] {
        assert_eq!(
            fields(&req(daniels()).runs(runs).build()),
            vec![validator::FIELD_RUNS_PER_WEEK],
            "{runs} runs"
        );
    }
}

#[test]
fn a_plan_length_outside_6_to_30_weeks_is_rejected_on_race_date_ac_53() {
    for weeks in [5, 31] {
        assert_eq!(
            fields(&req(daniels()).weeks(weeks).build()),
            vec![validator::FIELD_RACE_DATE],
            "{weeks} weeks"
        );
    }
}

#[test]
fn plan_lengths_of_6_and_30_weeks_are_accepted_ac_53() {
    for weeks in [6, 30] {
        let spec = ok_spec(&req(daniels()).weeks(weeks).build());

        assert_eq!(spec.weeks, weeks);
    }
}

#[test]
fn plan_length_counts_weeks_from_the_start_monday_through_the_race_week() {
    let monday = date(2027, 3, 8);

    assert_eq!(validator::plan_weeks(monday, monday + Duration::days(6)), 1);
    assert_eq!(validator::plan_weeks(monday, monday + Duration::days(7)), 2);
}

#[test]
fn more_runs_than_available_weekdays_names_both_numbers_ac_54() {
    let errors = errors(
        &req(daniels())
            .runs(6)
            .unavailable(&[Weekday::Mon, Weekday::Fri])
            .build(),
    );

    let error = single(&errors);
    assert_eq!(error.field, validator::FIELD_RUNS_PER_WEEK);
    assert!(
        error.message.contains('6') && error.message.contains('5'),
        "{}",
        error.message
    );
}

#[test]
fn the_default_start_is_the_first_monday_strictly_after_today_ac_152() {
    let wednesday = date(2027, 3, 3);
    let monday = date(2027, 3, 8);

    assert_eq!(validator::default_start_date(wednesday), monday);
    assert_eq!(
        validator::default_start_date(monday),
        monday + Duration::weeks(1)
    );
    let spec = ok_spec(&req(daniels()).build());
    assert_eq!(spec.start_date, validator::default_start_date(today()));
}

#[test]
fn a_chosen_monday_not_before_today_is_accepted_ac_152() {
    let monday = date(2027, 3, 8);
    let request = PlanRequest {
        start_date: Some(monday),
        today: monday,
        ..req(daniels()).build()
    };

    let spec = ok_spec(&request);

    assert_eq!(spec.start_date, monday);
}

#[test]
fn a_past_start_is_rejected_on_start_date_ac_152() {
    let past = PlanRequest {
        start_date: Some(date(2027, 3, 1)),
        ..req(daniels()).build()
    };

    assert_eq!(fields(&past), vec![validator::FIELD_START_DATE]);
}

#[test]
fn a_wednesday_start_validates_and_keeps_its_date_its_weeks_counted_from_the_monday_before_it_ac_139(
) {
    let monday = date(2027, 3, 8);
    let wednesday = monday + Duration::days(2);
    let request = req(daniels()).build();

    let spec = ok_spec(&PlanRequest {
        start_date: Some(wednesday),
        ..request.clone()
    });

    assert_eq!(spec.start_date, wednesday);
    assert_eq!(spec.folder_start(), monday);
    let PlanGoalInput::Race {
        date: race_date, ..
    } = &request.goal
    else {
        panic!("a race goal");
    };
    assert_eq!(
        spec.weeks,
        validator::plan_weeks(monday, race_date.expect("a race date"))
    );
}

#[test]
fn an_unavailable_long_run_day_is_rejected_naming_that_weekday_ac_153() {
    let errors = errors(
        &req(daniels())
            .unavailable(&[Weekday::Sun])
            .long_run_day(Weekday::Sun)
            .build(),
    );

    let error = single(&errors);
    assert_eq!(error.field, validator::FIELD_LONG_RUN_DAY);
    assert!(error.message.contains("Sunday"), "{}", error.message);
}

#[test]
fn a_null_zero_or_negative_ceiling_blocks_and_asks_for_a_ceiling_ac_154() {
    for ceiling in [None, Some(0.0), Some(-1.0)] {
        let result = validator::validate(&req(daniels()).ceiling(ceiling).build());

        assert_eq!(
            result,
            blocked(validator::NO_CEILING_MESSAGE),
            "ceiling {ceiling:?}"
        );
    }
    assert!(validator::NO_CEILING_MESSAGE.contains("weekly volume ceiling"));
}

#[test]
fn the_anchor_is_checked_before_the_ceiling() {
    let result = validator::validate(&req(daniels()).anchor(None).ceiling(None).build());

    assert_eq!(result, blocked(validator::NO_ANCHOR_MESSAGE));
}

#[test]
fn no_starting_weekly_volume_blocks_and_asks_for_one() {
    let result = validator::validate(&req(daniels()).current(None).build());

    assert_eq!(result, blocked(validator::NO_CURRENT_VOLUME_MESSAGE));
}

#[test]
fn a_missing_ceiling_does_not_hide_an_invalid_field() {
    let request = req(daniels()).runs(9).ceiling(None).build();

    assert_eq!(fields(&request), vec![validator::FIELD_RUNS_PER_WEEK]);
}

#[test]
fn the_default_ceiling_is_the_safe_ramp_peak_and_absent_while_the_plan_cannot_be_built_ac_59() {
    let request = req(daniels())
        .ceiling(None)
        .current(Some(20.0 * METERS_PER_MILE))
        .build();
    let spec = ok_spec(&with_ceiling(&request, 50.0 * METERS_PER_MILE));

    assert_eq!(
        validator::default_ceiling(&request),
        Some(plan_generator::safe_ramp_peak(&spec))
    );
    assert_eq!(
        validator::default_ceiling(&PlanRequest {
            anchor: None,
            ..request.clone()
        }),
        None
    );
    assert_eq!(
        validator::default_ceiling(&plan_fixtures::request_with_basis(&request, |basis| {
            ProgressionBasis {
                current_volume: None,
                ..basis.clone()
            }
        })),
        None
    );
    assert_eq!(
        validator::default_ceiling(&PlanRequest {
            runs_per_week: 9,
            ..request.clone()
        }),
        None
    );
}

/// A 16-week Daniels spec for a 20 mi/week athlete, at a ceiling far above any safe ramp.
fn steep_spec() -> PlanSpec {
    plan_fixtures::ramp_spec(
        20.0 * METERS_PER_MILE,
        Some(8.0 * METERS_PER_MILE),
        5,
        GENEROUS_CEILING,
        16,
        &daniels(),
        false,
    )
}

fn generate(spec: &PlanSpec) -> GeneratedPlan {
    plan_generator::generate(spec).expect("the spec generates")
}

/// `spec`'s safe-build warning, against its safe-ramp peak as the plan builder passes it.
fn warning(spec: &PlanSpec) -> Option<SafeBuildWarning> {
    validator::safe_build_warning(&generate(spec), plan_generator::safe_ramp_peak(spec))
}

fn miles(volume: f64) -> String {
    format!("{} mi", format_one_decimal(volume / METERS_PER_MILE))
}

fn with_spec_ceiling(spec: &PlanSpec, volume_ceiling: f64) -> PlanSpec {
    PlanSpec {
        volume_ceiling,
        ..spec.clone()
    }
}

#[test]
fn batch_a_cor_6_the_plan_length_and_past_start_errors_state_their_dates_as_the_date_fields_do_never_iso(
) {
    assert_eq!(
        validator::plan_weeks_message(Some(date(2027, 12, 4)), Some(53)),
        format!(
            "The race date Sat 4 Dec 2027 makes a 53-week plan; plans run {} to {} weeks.",
            validator::plan_weeks_range().start(),
            validator::plan_weeks_range().end()
        )
    );
    let request = req(daniels()).weeks(12).runs(5).build();
    let today = request.today;
    let past = PlanRequest {
        start_date: Some(today - Duration::days(1)),
        ..request.clone()
    };
    let errors = errors(&past);
    let starts: Vec<&ValidationError> = errors
        .iter()
        .filter(|e| e.field == validator::FIELD_START_DATE)
        .collect();
    assert_eq!(starts.len(), 1, "{errors:?}");
    assert_eq!(
        starts[0].message,
        format!(
            "The start date {} is before today ({}).",
            format_display_date(today - Duration::days(1)),
            format_display_date(today)
        )
    );
}

#[test]
fn qa_26_the_safe_build_warning_names_the_plans_own_peak_week_as_the_previews_figure_and_the_cap_notice_do(
) {
    let spec = steep_spec();
    let plan = generate(&spec);
    let warning = validator::safe_build_warning(&plan, plan_generator::safe_ramp_peak(&spec))
        .expect("a warning");
    let built = plan
        .weeks
        .iter()
        .map(|w| w.volume)
        .fold(f64::NEG_INFINITY, f64::max);
    let message = warning.message(&miles);
    assert!(
        message.contains(&format!("the plan will peak at {}.", miles(built))),
        "{message}"
    );
}

#[test]
fn no_safe_build_warning_at_the_safe_ramp_peak_nor_within_the_rounding_tolerance_above_it_ac_62() {
    let spec = steep_spec();
    let peak = plan_generator::safe_ramp_peak(&spec);
    let tolerance = progression_rule::rounding_tolerance(VolumeUnit::DistanceM);

    assert!(warning(&with_spec_ceiling(&spec, peak)).is_none());
    assert!(warning(&with_spec_ceiling(&spec, peak + 1.0)).is_none());
    assert!(warning(&with_spec_ceiling(&spec, peak + tolerance)).is_none());
    // One per-session step above the peak is a real gap, never inside the tolerance.
    assert!(warning(&with_spec_ceiling(
        &spec,
        peak + progression_rule::per_session_step(VolumeUnit::DistanceM, None)
    ))
    .is_some());
}

#[test]
fn every_invalid_field_is_reported_at_once() {
    let request = PlanRequest {
        start_date: Some(date(2027, 3, 1)),
        ..req(daniels()).runs(9).unavailable(&[Weekday::Sun]).build()
    };

    assert_eq!(
        fields(&request),
        vec![
            validator::FIELD_RUNS_PER_WEEK,
            validator::FIELD_START_DATE,
            validator::FIELD_LONG_RUN_DAY,
        ]
    );
}

/// Kotlin's `Regex("""at least (\d+\.\d) mi""").find(message)?.groupValues?.get(1)?.toDouble()`.
fn at_least_miles(message: &str) -> Option<f64> {
    let pattern = fancy_regex::Regex::new(r"at least (\d+\.\d) mi").expect("a valid pattern");
    let captures = pattern.captures(message).expect("a regex match")?;
    captures.get(1)?.as_str().parse().ok()
}

#[test]
fn a_marathon_on_a_low_ceiling_is_rejected_on_volume_ceiling_naming_the_minimum() {
    let twenty_miles = 20.0 * METERS_PER_MILE;
    let request = req(daniels())
        .distance(MARATHON_M)
        .ceiling(Some(twenty_miles))
        .build();

    let errors = errors(&request);
    let error = single(&errors);

    assert_eq!(error.field, validator::FIELD_VOLUME_CEILING);
    let minimum_miles = at_least_miles(&error.message);
    assert!(minimum_miles.is_some_and(|m| m > 20.0), "{}", error.message);
    assert_ok(
        &with_ceiling(
            &request,
            minimum_miles.expect("checked above") * METERS_PER_MILE,
        ),
        "the named minimum",
    );
}

/// `Math.IEEEremainder`: `x - n·y` for `n` the integer nearest `x / y`, ties to even.
fn ieee_remainder(x: f64, y: f64) -> f64 {
    x - (x / y).round_ties_even() * y
}

#[test]
fn a_ceiling_one_grid_step_under_the_minimum_is_rejected_and_the_minimum_itself_accepted_ac_12() {
    for method in [daniels(), singles()] {
        let request = req(method.clone()).build();
        let minimum = plan_fixtures::minimum_ceiling(&request);
        let step = progression_rule::volume_step(method.volume_unit());

        assert!(
            (0.0 - ieee_remainder(minimum, step)).abs() <= 1e-6,
            "{:?} minimum {minimum} on the grid",
            method.id()
        );
        assert_eq!(
            fields(&with_ceiling(&request, minimum - step)),
            vec![validator::FIELD_VOLUME_CEILING],
            "{:?}",
            method.id()
        );
        assert_ok(
            &with_ceiling(&request, minimum),
            &format!("{:?}", method.id()),
        );
    }
}

#[test]
fn sessions_shrink_before_a_week_fails_so_a_plan_fits_at_every_grid_value_from_its_minimum_to_the_peak_ac_12(
) {
    let singles = singles();
    let minute = progression_rule::volume_step(singles.volume_unit());
    // 116 and 129 min are ceilings this plan's sessions once failed at between fitting ones.
    let request = req(singles)
        .runs(3)
        .ceiling(Some(129.0 * minute))
        .current(Some(200.0 * minute))
        .build();
    let spec = ok_spec(&request);
    let minimum = validator::minimum_ceiling(&spec).expect("a minimum ceiling");

    assert!(minimum < 116.0 * minute, "minimum {} min", minimum / minute);
    assert!(!plan_generator::fits_at(&spec, minimum - minute));
    let peak = plan_generator::safe_ramp_peak(&spec);
    // Kotlin's `generateSequence(minimum) { it + minute }` accumulates the sum.
    let mut value = minimum;
    while value < peak {
        assert!(
            plan_generator::fits_at(&spec, value),
            "{} min",
            value / minute
        );
        value += minute;
    }
}

#[test]
fn a_ceiling_that_does_not_fit_names_the_minimum_it_fits_at_below_it_or_should_one_ever_fail_above_it_maint_2(
) {
    let mile = METERS_PER_MILE;
    let minute = SECONDS_PER_MINUTE as f64;

    assert_eq!(
        validator::ceiling_message(
            20.0 * mile,
            20.95 * mile,
            5,
            VolumeUnit::DistanceM,
            DistanceUnit::MI
        ),
        "The weekly volume ceiling must be at least 21.0 mi for 5 runs a week and this race."
    );
    assert_eq!(
        validator::ceiling_message(30.0 * mile, 21.0 * mile, 4, VolumeUnit::DistanceM, DistanceUnit::MI),
        "This plan does not fit a weekly volume ceiling of 30.0 mi for 4 runs a week and this race; it fits at 21.0 mi."
    );
    assert_eq!(
        validator::ceiling_message(
            100.0 * minute,
            115.5 * minute,
            3,
            VolumeUnit::TimeSec,
            DistanceUnit::MI
        ),
        "The weekly volume ceiling must be at least 116 min for 3 runs a week and this race."
    );
}

#[test]
fn when_only_the_safe_ramp_peak_fits_it_is_the_minimum_and_the_plan_validates_at_it_ac_12() {
    let mile = progression_rule::volume_step(daniels().volume_unit());
    // A 6-week marathon from 26.4 mi over 3 runs peaks just above the marathon, which counts toward
    // the ceiling as it is no longer than the athlete's week: no grid value under the peak holds
    // race week.
    let request = req(daniels())
        .weeks(6)
        .runs(3)
        .distance(MARATHON_M)
        .current(Some(26.4 * mile))
        .build();
    let spec = ok_spec(&request);
    let peak = plan_generator::safe_ramp_peak(&spec);
    // The case this guards: the peak is off the grid and no grid value below it fits, one step
    // under it included.
    assert!((0.0 - peak % mile).abs() > 1e-6, "{}", peak % mile);
    assert!(!plan_generator::fits_at(&spec, peak - mile));

    assert_eq!(validator::minimum_ceiling(&spec), Some(peak));
    assert_ok(&with_ceiling(&request, peak), "at the peak");
}

#[test]
fn a_plan_that_does_not_fit_at_the_safe_ramp_peak_is_blocked_without_throwing_ac_13() {
    // 1 mi a week cannot hold a full week's long run and easy run at the method minimum, at any
    // ceiling.
    let request = req(daniels()).current(Some(METERS_PER_MILE)).build();

    let result = validator::validate(&request);

    assert_eq!(result, blocked(validator::NO_FITTING_CEILING_MESSAGE));
}

#[test]
fn a_race_distance_that_is_not_a_mile_to_a_marathon_is_rejected_on_race_distance_m_without_throwing_cor_4(
) {
    for distance_m in [f64::NAN, f64::INFINITY, 0.0, -5000.0, 800.0, 50000.0] {
        for method in [daniels(), singles()] {
            assert_eq!(
                fields(&req(method.clone()).distance(distance_m).build()),
                vec![validator::FIELD_RACE_DISTANCE],
                "{distance_m} m {:?}",
                method.id()
            );
        }
    }
}

#[test]
fn race_distances_from_a_mile_to_a_marathon_are_accepted() {
    for distance_m in [1609.344, 5000.0, 42195.0] {
        for method in [daniels(), singles()] {
            assert_ok(
                &req(method.clone()).distance(distance_m).build(),
                &format!("{distance_m} m {:?}", method.id()),
            );
        }
    }
}

#[test]
fn an_anchor_that_predicts_no_race_time_over_the_distance_is_rejected_on_race_distance_m() {
    // A 5 km in 15 s is far past any VDOT the race-time solver brackets.
    let absurd = anchor_at(15.0);

    let request = req(daniels())
        .anchor(Some(absurd))
        .distance(MARATHON_M)
        .build();

    assert_eq!(fields(&request), vec![validator::FIELD_RACE_DISTANCE]);
}

#[test]
fn absurd_anchors_are_rejected_for_both_methods_before_any_generation_ac_11() {
    // An 8:00 5 km predicts a mile under the solver's floor; a 5 km taking 60 000 s predicts no race
    // time at all.
    let too_fast = (anchor_at(480.0), METERS_PER_MILE);
    let too_slow = (anchor_at(60000.0), TEN_K_M);

    for method in [daniels(), singles()] {
        for (anchor, race_distance_m) in [too_fast.clone(), too_slow.clone()] {
            let time_sec = anchor.time_sec;
            let request = req(method.clone())
                .anchor(Some(anchor))
                .distance(race_distance_m)
                .build();

            assert_eq!(
                fields(&request),
                vec![validator::FIELD_RACE_DISTANCE],
                "{:?} {time_sec} s",
                method.id()
            );
        }
    }
}

#[test]
fn an_anchor_that_resolves_the_race_but_not_30k_is_rejected_on_anchor_for_singles_ac_11() {
    // A 5 km taking 20 000 s still predicts a 10K, but its 30K falls past the solver's ceiling.
    let slow = anchor_at(20000.0);

    let errors = errors(
        &req(singles())
            .anchor(Some(slow.clone()))
            .distance(TEN_K_M)
            .build(),
    );

    let fields: Vec<&str> = errors.iter().map(|e| e.field.as_str()).collect();
    assert_eq!(fields, vec![validator::FIELD_ANCHOR]);
    assert!(
        single(&errors).message.contains("VDOT"),
        "{}",
        single(&errors).message
    );
    assert!(vdot::race_time_sec_or_null(anchor_vdot(&slow), TEN_K_M).is_some());
}

#[test]
fn an_anchor_that_resolves_a_marathon_but_is_too_fast_for_15k_is_rejected_on_anchor_for_singles_ac_11(
) {
    // A 5 km in 60 s predicts a marathon above the solver's floor but a 15K below it.
    let fast = anchor_at(60.0);
    let vdot = anchor_vdot(&fast);
    assert!(vdot::race_time_sec_or_null(vdot, MARATHON_M).is_some());
    assert!(vdot::race_time_sec_or_null(vdot, FIFTEEN_K_M).is_none());

    let request = req(singles())
        .anchor(Some(fast))
        .distance(MARATHON_M)
        .build();

    assert_eq!(fields(&request), vec![validator::FIELD_ANCHOR]);
}

#[test]
fn daniels_checks_only_the_race_distance_so_an_anchor_that_cannot_pace_30k_is_refused_for_a_10k_only_as_no_runners_ac_11(
) {
    // The 5 km in 20 000 s Singles refuses for its 30K band (above) still predicts a 10K, and
    // Daniels paces no band distance, so Daniels never tries the 30K: its VDOT of -2.3, under 10, is
    // refused as no runner's fitness (user decision 2026-12-14), not as a distance the method cannot
    // pace.
    let slow = anchor_at(20000.0);
    assert_eq!(daniels().band_race_distances_m(), Vec::<f64>::new());
    assert!(vdot::race_time_sec_or_null(anchor_vdot(&slow), TEN_K_M).is_some());

    let errors = errors(&req(daniels()).anchor(Some(slow)).distance(TEN_K_M).build());

    let fields: Vec<&str> = errors.iter().map(|e| e.field.as_str()).collect();
    assert_eq!(fields, vec![validator::FIELD_ANCHOR]);
    let message = &single(&errors).message;
    assert!(message.contains("VDOT 10–100"), "{message}");
    assert!(!message.contains("this method can pace"), "{message}");
}

#[test]
fn an_anchor_under_vdot_10_is_refused_on_anchor_and_one_at_vdot_10_is_not() {
    // A 5K in 71:24 is VDOT 9.9; in 70:55, just over VDOT 10.
    let under = anchor_at(4284.0);
    let at = anchor_at(4255.0);
    assert!(
        (9.9 - anchor_vdot(&under)).abs() <= 0.01,
        "{}",
        anchor_vdot(&under)
    );
    assert!(anchor_vdot(&at) >= vdot::MIN_PLAUSIBLE_VDOT);

    for method in [daniels(), singles()] {
        let refused = errors(
            &req(method.clone())
                .anchor(Some(under.clone()))
                .distance(FIVE_K_M)
                .build(),
        );
        let refused_fields: Vec<&str> = refused.iter().map(|e| e.field.as_str()).collect();
        assert_eq!(
            refused_fields,
            vec![validator::FIELD_ANCHOR],
            "{:?}",
            method.id()
        );
        assert!(
            single(&refused).message.contains("VDOT 10–100"),
            "{}",
            single(&refused).message
        );
        let accepted = validator::validate(
            &req(method.clone())
                .anchor(Some(at.clone()))
                .distance(FIVE_K_M)
                .build(),
        );
        let anchor_errors: Vec<ValidationError> = match accepted {
            PlanValidation::Invalid { errors } => errors
                .into_iter()
                .filter(|e| e.field == validator::FIELD_ANCHOR)
                .collect(),
            _ => vec![],
        };
        assert_eq!(anchor_errors, vec![], "{:?}", method.id());
    }
}

#[test]
fn a_slow_runner_below_daniels_table_gets_a_plan_from_either_method() {
    // A 33:20 5K is about VDOT 27: a real runner, paced however slow, not an anchor to refuse.
    let slow = anchor_at(2000.0);
    assert!(
        (27.0 - anchor_vdot(&slow)).abs() <= 0.5,
        "{}",
        anchor_vdot(&slow)
    );

    for (method, distance_m) in [(daniels(), HALF_MARATHON_M), (singles(), TEN_K_M)] {
        let request = req(method.clone())
            .weeks(16)
            .distance(distance_m)
            .anchor(Some(slow.clone()))
            .current(Some(15.0 * METERS_PER_MILE))
            .build();

        assert_ok(&request, &format!("{:?}", method.id()));
        plan_fixtures::assert_intent_holds(&plan_fixtures::generate(&request));
    }
}

#[test]
fn an_anchor_faster_than_any_runner_is_rejected_on_anchor_though_the_solver_could_pace_it() {
    // A 10:30 5K is about VDOT 105, past the fastest plausible VDOT 100.
    let fast = anchor_at(630.0);
    assert!(vdot::race_time_sec_or_null(anchor_vdot(&fast), TEN_K_M).is_some());

    for method in [daniels(), singles()] {
        let errors = errors(
            &req(method.clone())
                .anchor(Some(fast.clone()))
                .distance(TEN_K_M)
                .build(),
        );

        let fields: Vec<&str> = errors.iter().map(|e| e.field.as_str()).collect();
        assert_eq!(fields, vec![validator::FIELD_ANCHOR], "{:?}", method.id());
        assert!(
            single(&errors).message.contains("VDOT"),
            "{}",
            single(&errors).message
        );
    }
}

#[test]
fn a_ceiling_above_the_largest_buildable_one_is_rejected_on_volume_ceiling() {
    let request = req(daniels())
        .ceiling(Some(plan_generator::LARGEST_CEILING * 2.0))
        .build();

    assert_eq!(fields(&request), vec![validator::FIELD_VOLUME_CEILING]);
}

#[test]
fn realistic_absolute_ceilings_are_accepted_and_the_minimums_stay_well_under_them_test_8() {
    // Synthetic weeks: a 25 mi 10 km block, a 45 mi marathon block, five hours of Singles.
    let realistic = [
        req(daniels())
            .runs(5)
            .distance(TEN_K_M)
            .ceiling(Some(25.0 * METERS_PER_MILE))
            .build(),
        req(daniels())
            .runs(5)
            .distance(MARATHON_M)
            .ceiling(Some(45.0 * METERS_PER_MILE))
            .build(),
        req(daniels())
            .runs(4)
            .distance(TEN_K_M)
            .ceiling(Some(20.0 * METERS_PER_MILE))
            .build(),
        req(singles())
            .runs(5)
            .distance(TEN_K_M)
            .ceiling(Some(300.0 * 60.0))
            .build(),
        req(singles())
            .runs(4)
            .distance(HALF_MARATHON_M)
            .ceiling(Some(240.0 * 60.0))
            .build(),
    ];
    for request in &realistic {
        assert_ok(
            request,
            &format!("{:?} {:?}", request.method.id(), request.volume_ceiling),
        );
    }
    assert!(
        plan_fixtures::minimum_ceiling(&realistic[0]) <= 18.0 * METERS_PER_MILE,
        "Daniels 10 km minimum"
    );
    assert!(
        plan_fixtures::minimum_ceiling(&realistic[1]) <= 42.0 * METERS_PER_MILE,
        "Daniels marathon minimum"
    );
    assert!(
        plan_fixtures::minimum_ceiling(&realistic[3]) <= 270.0 * 60.0,
        "Singles 10 km minimum"
    );
}
