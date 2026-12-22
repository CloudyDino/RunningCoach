//! Pure-Rust port of the RunningCoach Kotlin domain layer (GitHub issue #22).
//!
//! Every module mirrors one Kotlin file under `app/src/commonMain/kotlin/com/runningcoach/domain/`,
//! with `#[cfg(test)]` tests mirroring the Kotlin `commonTest` cases. The Kotlin app stays the
//! behavioural oracle; this crate must not drift from it. No I/O, no UI, stdlib + chrono + ryu + regex only.

pub mod accepted_deviation;
pub mod analysed_plan;
pub mod analysis_input;
pub mod analytics;
pub mod anchor;
pub mod availabilities;
pub mod availability;
pub mod availability_rules;
pub mod away_rule;
pub mod calendar_event;
pub mod calendar_event_ranges;
pub mod calendar_math;
pub mod calendar_plan_notes;
pub mod calendar_rules;
pub mod calendar_span;
pub mod calendar_workout_edits;
pub mod calendar_workouts;
pub mod changeable_day;
pub mod changed_longest_runs;
pub mod classified_workout;
pub mod constants;
pub mod daniels_bands;
pub mod daniels_plan_builder;
pub mod date_format;
pub mod date_stretch;
pub mod decimal_format;
pub mod delete_check;
pub mod deviation_acknowledgement;
pub mod deviation_carry;
pub mod display_date_parse;
pub mod distance_band;
pub mod down_week_math;
pub mod down_weeks;
pub mod english_date_format;
pub mod event_status;
pub mod fingerprint;
pub mod folder_calendar;
pub mod folder_snapshot;
pub mod folder_workout;
pub mod goal_before_layoff;
pub mod goal_move;
pub mod goal_prediction;
pub mod graded_return;
pub mod hard_days;
pub mod hard_days_spacing;
pub mod held_days;
pub mod injury_report;
pub mod injury_rules;
pub mod later_race_date;
pub mod later_race_note;
pub mod layoff_rule;
pub mod limited_rule;
pub mod manual_race_result;
pub mod move_check;
pub mod move_labels;
pub mod move_violation_line;
pub mod new_territory;
pub mod new_territory_math;
pub mod num;
pub mod plan_availability;
pub mod plan_deviations;
pub mod plan_generator;
pub mod plan_goal;
pub mod plan_intent;
pub mod plan_levels;
pub mod plan_levels_core;
pub mod plan_notes;
pub mod plan_readiness;
pub mod plan_request;
pub mod plan_request_validator;
pub mod plan_revision;
pub mod plan_spec;
pub mod plan_type;
pub mod plan_verifier;
pub mod plan_workout;
pub mod planned_week;
pub mod planned_workout;
pub mod post_race;
pub mod progression_rule;
pub mod projected_history;
pub mod quality_rules;
pub mod race_evaluation;
pub mod race_plan_fit;
pub mod race_readiness;
pub mod realign_diff;
pub mod realign_input;
pub mod realign_proposal;
pub mod realign_rule;
pub mod realigner;
pub mod rebase_levels;
pub mod recent_run_pattern;
pub mod return_shares;
pub mod revisable;
pub mod revision_names;
pub mod revision_op;
pub mod rule;
pub mod rule_draft;
pub mod rule_ids;
pub mod rule_table;
pub mod rules_engine;
pub mod run_activity;
pub mod run_spike_guard;
pub mod safe_build_warning;
pub mod singles_plan_builder;
pub mod span_kind;
pub mod suggestion;
pub mod suggestion_action;
pub mod suggestion_diff;
pub mod taper_shape;
pub mod threshold_basis;
pub mod time_format;
pub mod title_deriver;
pub mod training_load;
pub mod training_method;
pub mod upcoming_race;
pub mod vdot;
pub mod verification_report;
pub mod volume_format;
pub mod volume_history;
pub mod volume_math;
pub mod volume_rules;
pub mod week_edit;
pub mod week_levels;
pub mod week_spread;
pub mod week_volume;
pub mod wellness;
pub mod wellness_readiness;
pub mod workout_classifier;
pub mod workout_encodability;
pub mod workout_encoder;
pub mod workout_kind_classifier;
pub mod workout_model;
pub mod workout_text_editor;
pub mod workout_zones;

// Test-only fixtures, as in the Kotlin: `RuleFixtures` lives in the test source set inside
// `RulesEngineTest.kt`, `WeekCards.kt` is a test helper file, and `PlanFixtures` lives in
// `src/test/kotlin/com/runningcoach/testing/`.
#[cfg(test)]
mod away_checks;
#[cfg(test)]
mod kotlin_suites;
#[cfg(test)]
mod plan_fixtures;
#[cfg(test)]
mod plan_grid;
#[cfg(test)]
mod rule_fixtures;
#[cfg(test)]
mod week_cards;
