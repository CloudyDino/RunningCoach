//! New-territory volume maths — NewTerritoryMath.kt.

use crate::progression_rule;

/// Most a new cycle's peak may rise over the last one's: 50% (Hudson, Run Faster).
pub const NEW_TERRITORY_CAP_FACTOR: f64 = 1.5;

/// The most new territory allows: `CAP_FACTOR` × `peak_week`, but never below `current_volume`.
pub fn new_territory_cap(peak_week: f64, current_volume: f64) -> f64 {
    (peak_week * NEW_TERRITORY_CAP_FACTOR).max(current_volume)
}

/// The first full week that rises before an above-peak level has been held long enough.
pub fn short_new_territory_hold_week(
    levels: &[f64],
    build_weeks: i32,
    ceiling: f64,
    peak_week: f64,
    tolerance: f64,
) -> Option<i32> {
    let targets: Vec<f64> = levels
        .iter()
        .take(build_weeks as usize)
        .map(|&it| it.min(ceiling))
        .collect();
    let mut held = 1;
    for w in 1..targets.len() {
        if targets[w] <= targets[w - 1] + tolerance {
            held += 1;
            continue;
        }
        if targets[w - 1] > peak_week && held < progression_rule::BUILD_HOLD_WEEKS {
            return Some((w + 1) as i32);
        }
        held = 1;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cap_never_lowers_current_volume() {
        assert_eq!(new_territory_cap(20.0, 25.0), 30.0);
        assert_eq!(new_territory_cap(20.0, 35.0), 35.0);
    }

    #[test]
    fn only_an_early_rise_above_prior_peak_is_flagged() {
        let levels = [15.0, 20.0, 20.0, 25.0, 25.0, 25.0, 25.0];
        assert_eq!(
            short_new_territory_hold_week(&levels, 7, 40.0, 15.0, 0.0),
            Some(4)
        );
        assert_eq!(
            short_new_territory_hold_week(&levels, 7, 20.0, 15.0, 0.0),
            None
        );
        assert_eq!(
            short_new_territory_hold_week(&levels, 3, 40.0, 15.0, 0.0),
            None
        );
    }
}
