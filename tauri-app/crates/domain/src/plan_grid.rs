//! A mirror of the `PlanGrid` object's plan-request half in `PlanGrid.kt` (test-only, as in the
//! Kotlin: the object lives in the test source set).
//!
//! The corpus-generator half — the full grid, fingerprints, pinned lines, week pins, T days, shape
//! hashes — stays JVM-side: it generates the TSV corpus for `plan_parity.rs` and is untouched
//! here. Only what `RacePlanFitTest` reads is mirrored: [`MILE_M`], [`Ceiling`], [`Case`],
//! [`mile`], [`anchor`], [`request`], [`Outcome`] and [`outcome`].

use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, Weekday};

use crate::anchor::{AnchorCandidate, AnchorSource};
use crate::constants::FIVE_K_M;
use crate::plan_availability::PlanAvailability;
use crate::plan_fixtures;
use crate::plan_generator::{self, GeneratedPlan};
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_type::PlanType;
use crate::progression_rule::{self, ProgressionBasis};
use crate::training_method::TrainingMethod;
use crate::vdot;
use crate::workout_model::DistanceUnit;

/// The mile in metres, as the Kotlin `MILE_M`.
pub const MILE_M: f64 = 1609.344;

/// The ceiling a case types, as the Kotlin `Ceiling`. The `RacePlanFitTest` mirrors only construct
/// [`Ceiling::Blank`]; the other two stay for the faithful enum shape, and the JVM-side grid
/// corpus — which stays in Kotlin — is the only thing that types them.
#[allow(dead_code)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Ceiling {
    Blank,
    Times13,
    Sixty,
}

/// One point of the grid, as the Kotlin `Case`. Its `key` stays JVM-side: only the pinned lines
/// read it.
#[derive(Debug, Clone)]
pub struct Case {
    pub method: TrainingMethod,
    pub distance_m: f64,
    pub runs: i32,
    pub weeks: i32,
    pub miles: f64,
    pub ceiling: Ceiling,
    pub vdot: f64,
    pub unit: DistanceUnit,
    pub down_weeks: bool,
    pub past_peak: bool,
    pub longest_miles: Option<f64>,
}

/// One step of `method`'s volume: a mile, or, for a time method, a mile at the anchor's easy
/// pace, as the Kotlin `mile`.
pub fn mile(method: &TrainingMethod, vdot: f64) -> f64 {
    progression_rule::per_session_step(
        method.volume_unit(),
        Some(
            method
                .bands(vdot)
                .expect("the case's VDOT derives bands")
                .e
                .fast_sec_per_mi,
        ),
    )
}

/// A hand-entered 5K at `vdot`, as the Kotlin `anchor`.
pub fn anchor(vdot: f64) -> AnchorCandidate {
    AnchorCandidate {
        source: AnchorSource::Manual,
        date: plan_fixtures::today() - Duration::days(10),
        distance_m: FIVE_K_M,
        time_sec: vdot::race_time_sec(vdot, FIVE_K_M).expect("a 5K time"),
        activity_id: None,
    }
}

/// `case`'s request, its ceiling still blank (`None`) for [`Ceiling::Blank`], as the Kotlin
/// `request`.
pub fn request(case: &Case) -> PlanRequest {
    let mile = mile(&case.method, case.vdot);
    let current = case.miles * mile;
    let longest = (case.longest_miles.unwrap_or(case.miles * 0.3)) * mile;
    let ceiling = match case.ceiling {
        Ceiling::Blank => None,
        Ceiling::Times13 => Some(1.3 * current),
        Ceiling::Sixty => Some(60.0 * mile),
    };
    let request = plan_fixtures::request(
        &case.method,
        case.weeks,
        case.runs,
        &BTreeSet::new(),
        Weekday::Sun,
        case.distance_m,
        Weekday::Sat,
        ceiling,
        Some(anchor(case.vdot)),
        Some(current),
        Some(longest),
        if case.down_weeks { Some(4) } else { None },
        &PlanAvailability::none(),
        &BTreeMap::new(),
        PlanType::Race,
        None,
        None,
        None,
    );
    let request = plan_fixtures::request_with_basis(&request, |basis| ProgressionBasis {
        peak_week: if case.past_peak {
            Some(current * 1.1)
        } else {
            None
        },
        ..basis.clone()
    });
    PlanRequest {
        distance_unit: case.unit,
        ..request
    }
}

/// What `case` builds to, as the Kotlin `Outcome`. The mirrors only read [`Outcome::Plan`]'s
/// `plan`; `default` and `validation` stay for the faithful shape, read only by the JVM-side
/// corpus tooling that stays in Kotlin.
#[derive(Debug)]
pub enum Outcome {
    Plan {
        // Boxed as the JVM holds the plan by reference; the variant would otherwise dwarf `NotOk`.
        plan: Box<GeneratedPlan>,
        #[allow(dead_code)]
        default: Option<f64>,
    },
    NotOk {
        #[allow(dead_code)]
        validation: String,
    },
}

/// `case`'s outcome, as the plan builder builds it: a blank ceiling at its default. The Kotlin
/// `NotOk` message is the validation's `toString`; no mirror reads it, so the Rust `Debug`
/// rendering stands in.
pub fn outcome(case: &Case) -> Outcome {
    let request = request(case);
    let default = if request.volume_ceiling.is_none() {
        plan_request_validator::default_ceiling(&request)
    } else {
        None
    };
    let validation = plan_request_validator::validate(&PlanRequest {
        volume_ceiling: request.volume_ceiling.or(default),
        ..request.clone()
    });
    match validation {
        PlanValidation::Ok { spec } => Outcome::Plan {
            plan: Box::new(
                plan_generator::generate(&spec).expect("a validated case generates a plan"),
            ),
            default,
        },
        other => Outcome::NotOk {
            validation: format!("{other:?}"),
        },
    }
}
