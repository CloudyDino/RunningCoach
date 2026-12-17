//! The domain's float tolerances and whole-unit rounding — VolumeMath.kt.
//!
//! `UNIT_SLACK` is measured in rounding units (a quotient such as volume ÷ a tenth of a mile);
//! `VOLUME_EPSILON` in the method's volume unit, metres or seconds.

/// How near, in units, a quotient may sit to a whole number and still count as it: float error, never volume.
pub const UNIT_SLACK: f64 = 1e-6;

/// Float tolerance on volume comparisons, in metres or seconds, so a run built exactly at a limit is not over it.
pub const VOLUME_EPSILON: f64 = 1e-6;

/// Whole `unit`s strictly inside `value`, landing a hair under the exact quotient so a total summed from floored
/// parts never exceeds its budget by float error: an exact multiple gives one unit fewer.
pub fn floor_units(value: f64, unit: f64) -> i32 {
    (value / unit - UNIT_SLACK).floor() as i32
}

/// Whole `unit`s in `value`, an exact multiple kept whole despite float error (2.8 mi is 28 tenths).
pub fn whole_units(value: f64, unit: f64) -> i32 {
    (value / unit + UNIT_SLACK).floor() as i32
}

/// Whole `unit`s that cover `value`, an exact multiple not rounded up by float error.
pub fn ceil_units(value: f64, unit: f64) -> i32 {
    (value / unit - UNIT_SLACK).ceil() as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_multiples_stay_whole() {
        // 2.8 mi is 28 tenths of a mile.
        assert_eq!(whole_units(2.8 * 1609.344, 1609.344 / 10.0), 28);
        assert_eq!(ceil_units(2.8 * 1609.344, 1609.344 / 10.0), 28);
        // Floor of an exact multiple lands one unit under.
        assert_eq!(floor_units(2.8 * 1609.344, 1609.344 / 10.0), 27);
    }

    #[test]
    fn ordinary_values() {
        assert_eq!(whole_units(4.2 * 1609.344, 1609.344), 4);
        assert_eq!(ceil_units(4.2 * 1609.344, 1609.344), 5);
        assert_eq!(floor_units(4.2 * 1609.344, 1609.344), 4);
        assert_eq!(whole_units(3600.0, 600.0), 6);
        assert_eq!(ceil_units(3600.0, 600.0), 6);
        assert_eq!(floor_units(3600.0, 600.0), 5);
    }
}
