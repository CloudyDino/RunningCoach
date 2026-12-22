//! Mirrors of the Kotlin JVM/common test suites that guard the write paths (review batch 2), one
//! module per Kotlin suite, each case named after its Kotlin test and holding the same inputs and
//! expected values. A mismatch is a porting bug fixed in the Rust, never a loosened expectation.

mod realigner_test;
mod move_check_test;
mod plan_verifier_test;
mod shared_plan_verifier_test;
mod too_hard_plan_test;
mod too_hard_singles_plan_test;
mod plan_request_validator_test;
mod calendar_workouts_test;
mod away_rule_test;
mod away_plan_test;
mod return_limited_plan_test;
mod non_race_plan_test;
mod post_race_plan_test;
mod build_rise_cap_test;
mod down_weeks_test;
mod new_territory_test;
mod run_spike_rules_test;
mod run_spike_examples_test;
mod plan_generator_properties_test;
