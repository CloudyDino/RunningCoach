//! A plan's progression levels — WeekLevels.kt.

/// A plan's progression level before full week 1 (`before_week1`) and of each full week (`weeks`), in its method's
/// unit. A revised plan whose lead-in is the rest of a calendar week the replaced plan held to a level stores that
/// level as `lead_in`, which its lead-in is held to whole, rising from `before_lead_in` (SPEC AC 219–221); without
/// one a lead-in is held to full week 1's level for the runs it has.
#[derive(Debug, Clone, PartialEq)]
pub struct WeekLevels {
    pub before_week1: f64,
    pub weeks: Vec<f64>,
    pub lead_in: Option<f64>,
    pub before_lead_in: Option<f64>,
}

impl WeekLevels {
    /// Kotlin's constructor defaults (`leadIn = null`, `beforeLeadIn = null`).
    pub fn new(before_week1: f64, weeks: Vec<f64>) -> WeekLevels {
        WeekLevels {
            before_week1,
            weeks,
            lead_in: None,
            before_lead_in: None,
        }
    }
}
