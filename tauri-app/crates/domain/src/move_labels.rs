//! Move violations whose accepted deviations also answer for plan checks — MoveLabels.kt.

/// Move violations whose accepted deviations also answer for plan checks.
pub struct MoveLabels;

impl MoveLabels {
    pub const UNAVAILABLE_DAY: &'static str = "Unavailable day";
    pub const LIMITED_DAY: &'static str = "Limited day";
    pub const RACE_TAPER: &'static str = "Race taper";
}
