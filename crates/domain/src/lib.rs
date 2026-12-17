//! Pure-Rust port of the RunningCoach Kotlin domain layer (GitHub issue #22).
//!
//! Every module mirrors one Kotlin file under `app/src/commonMain/kotlin/com/runningcoach/domain/`,
//! with `#[cfg(test)]` tests mirroring the Kotlin `commonTest` cases. The Kotlin app stays the
//! behavioural oracle; this crate must not drift from it. No I/O, no UI, stdlib + chrono + ryu + regex only.

pub mod anchor;
pub mod availability;
pub mod availability_rules;
pub mod calendar_math;
pub mod constants;
pub mod daniels_bands;
pub mod daniels_plan_builder;
pub mod date_stretch;
pub mod decimal_format;
pub mod display_date_parse;
pub mod distance_band;
pub mod down_week_math;
pub mod down_weeks;
pub mod english_date_format;
pub mod folder_snapshot;
pub mod goal_move;
pub mod goal_prediction;
pub mod graded_return;
pub mod hard_days;
pub mod held_days;
pub mod later_race_date;
pub mod later_race_note;
pub mod num;
pub mod new_territory;
pub mod new_territory_math;
pub mod plan_generator;
pub mod plan_goal;
pub mod plan_intent;
pub mod plan_readiness;
pub mod plan_request;
pub mod plan_request_validator;
pub mod plan_spec;
pub mod plan_availability;
pub mod plan_type;
pub mod plan_workout;
pub mod planned_week;
pub mod planned_workout;
pub mod post_race;
pub mod progression_rule;
pub mod race_plan_fit;
pub mod race_readiness;
pub mod recent_run_pattern;
pub mod run_activity;
pub mod run_spike_guard;
pub mod safe_build_warning;
pub mod singles_plan_builder;
pub mod taper_shape;
pub mod time_format;
pub mod title_deriver;
pub mod training_method;
pub mod vdot;
pub mod volume_format;
pub mod volume_math;
pub mod week_levels;
pub mod week_volume;
pub mod workout_encodability;
pub mod workout_encoder;
pub mod workout_model;