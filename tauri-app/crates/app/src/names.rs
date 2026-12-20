//! The enum↔wire-name conversions the stored records need (a Rust-only support module).
//!
//! Kotlin's enums spell themselves with `.name` and read back with `valueOf`, so the mappings call
//! them inline; the ported domain enums (`PlanType`, `MethodId`, `AnchorSource`, `DistanceUnit`,
//! `Availability`) carry no such methods and the verified domain is not modified to grow them, so
//! the conversions live here, `pub(crate)` to the modules that write or read a record. The stored
//! names are the Kotlin enum constants' own SCREAMING_SNAKE names, matched exactly and
//! case-sensitively, as `valueOf` does.
//!
//! The weekday names are not restated: [`weekday_name`] answers from `folder_calendar::weekday_name`,
//! the one place the seven names live, and [`weekday_from_name`] scans it, mirroring
//! `DayOfWeek.valueOf`'s exact match.

use runningcoach_domain::anchor::AnchorSource;
use runningcoach_domain::availability::Availability;
use runningcoach_domain::folder_calendar;
use runningcoach_domain::plan_generator::{self, DayNum};
use runningcoach_domain::plan_type::PlanType;
use runningcoach_domain::training_method::MethodId;
use runningcoach_domain::workout_model::DistanceUnit;

use crate::MappingError;

/// `PlanType` as [`PlanRecord.plan_type`](runningcoach_data::preference_records::PlanRecord) stores
/// it: the Kotlin enum constant's name.
pub(crate) fn plan_type_name(plan_type: PlanType) -> &'static str {
    match plan_type {
        PlanType::Race => "RACE",
        PlanType::Base => "BASE",
        PlanType::Maintenance => "MAINTENANCE",
        PlanType::PostRace => "POST_RACE",
    }
}

/// `PlanType.valueOf`: the exact stored name, or [`MappingError::InvalidPlanType`].
pub(crate) fn plan_type_from_name(name: &str) -> Result<PlanType, MappingError> {
    match name {
        "RACE" => Ok(PlanType::Race),
        "BASE" => Ok(PlanType::Base),
        "MAINTENANCE" => Ok(PlanType::Maintenance),
        "POST_RACE" => Ok(PlanType::PostRace),
        _ => Err(MappingError::InvalidPlanType(name.to_string())),
    }
}

/// `MethodId` as the record stores it (`DanielsMethod.id.name`).
pub(crate) fn method_id_name(method: MethodId) -> &'static str {
    match method {
        MethodId::Daniels => "DANIELS",
        MethodId::Singles => "SINGLES",
    }
}

/// `MethodId.entries.firstOrNull { it.name == name }`: the stored method, or None when the record
/// names one this build does not have (a plan's method is read leniently, unlike its plan type).
pub(crate) fn method_id_from_name(name: &str) -> Option<MethodId> {
    match name {
        "DANIELS" => Some(MethodId::Daniels),
        "SINGLES" => Some(MethodId::Singles),
        _ => None,
    }
}

/// `AnchorSource` as [`FitnessAnchorRecord.source`](runningcoach_data::preference_records::FitnessAnchorRecord)
/// stores it.
pub(crate) fn anchor_source_name(source: AnchorSource) -> &'static str {
    match source {
        AnchorSource::Race => "RACE",
        AnchorSource::HardEffort => "HARD_EFFORT",
        AnchorSource::Manual => "MANUAL",
        AnchorSource::EasyRuns => "EASY_RUNS",
    }
}

/// `AnchorSource.entries.firstOrNull { it.name == name }`: the stored anchor source, or None when
/// the record names one this build does not have. A stored anchor is read leniently, like a plan's
/// method: an unknown source keeps the plan on its device-local selection path.
pub(crate) fn anchor_source_from_name(name: &str) -> Option<AnchorSource> {
    match name {
        "RACE" => Some(AnchorSource::Race),
        "HARD_EFFORT" => Some(AnchorSource::HardEffort),
        "MANUAL" => Some(AnchorSource::Manual),
        "EASY_RUNS" => Some(AnchorSource::EasyRuns),
        _ => None,
    }
}

/// `DistanceUnit` as [`PlanRecord.distance_unit`](runningcoach_data::preference_records::PlanRecord)
/// stores it — the enum constant's name (`MI`/`KM`), not the `mi`/`km` its [`DistanceUnit::label`]
/// writes into workout text.
pub(crate) fn distance_unit_name(unit: DistanceUnit) -> &'static str {
    match unit {
        DistanceUnit::MI => "MI",
        DistanceUnit::KM => "KM",
    }
}

/// `DistanceUnit.entries.firstOrNull { it.name == name }`: the stored unit, or None when the record
/// names one this build does not have. A plan's unit is read leniently (QA-6): an unknown or absent
/// unit falls back to miles.
pub(crate) fn distance_unit_from_name(name: &str) -> Option<DistanceUnit> {
    match name {
        "MI" => Some(DistanceUnit::MI),
        "KM" => Some(DistanceUnit::KM),
        _ => None,
    }
}

/// `Availability` as [`StretchRecord.availability`](runningcoach_data::preference_records::StretchRecord)
/// and an away period store it.
pub(crate) fn availability_name(availability: Availability) -> &'static str {
    match availability {
        Availability::Normal => "NORMAL",
        Availability::Limited => "LIMITED",
        Availability::Unavailable => "UNAVAILABLE",
    }
}

/// A weekday number (`DayNum`, Mon=0..Sun=6) as the record's `limitedWeekdays`, `runDays` and
/// `longRunDay` store it: the Kotlin `DayOfWeek` constant's name.
pub(crate) fn weekday_name(day: DayNum) -> &'static str {
    // DayNum is Mon=0..Sun=6 by construction (plan_generator), the same order chrono's Weekday
    // uses, so folder_calendar::weekday_name — the one place the seven names live — answers.
    debug_assert!((plan_generator::MON..=plan_generator::SUN).contains(&day));
    let weekday = chrono::Weekday::try_from(day as u8).expect("DayNum is Mon=0..Sun=6");
    folder_calendar::weekday_name(weekday)
}

/// `DayOfWeek.valueOf`: the exact stored weekday name as a [`DayNum`], or
/// [`MappingError::InvalidWeekday`].
pub(crate) fn weekday_from_name(name: &str) -> Result<DayNum, MappingError> {
    (plan_generator::MON..=plan_generator::SUN)
        .find(|&day| weekday_name(day) == name)
        .ok_or_else(|| MappingError::InvalidWeekday(name.to_string()))
}
