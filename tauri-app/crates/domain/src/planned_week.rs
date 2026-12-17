//! Where a week sits on the plan's volume curve (SPEC AC 144), ported from `PlannedWeek.kt`.

/// The phase a plan week belongs to.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum PlanPhaseName {
    Base,
    Build,
    Peak,
    Taper,
}

/// One plan week: `index` is its offset in weeks from the folder start, `full_week` its full-week number (week 1
/// is the first; None with a None `phase` for the partial lead-in week), `volume` its total in the method's unit,
/// race included. `down_week` marks a placed down week (SPEC AC 100).
#[derive(Debug, Clone, PartialEq)]
pub struct PlannedWeek {
    pub index: i32,
    pub full_week: Option<i32>,
    pub phase: Option<PlanPhaseName>,
    pub down_week: bool,
    pub volume: f64,
}
