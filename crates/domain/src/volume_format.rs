//! Volume presentation for reason lines — VolumeFormat.kt.

use crate::decimal_format::format_one_decimal;
use crate::time_format::format_minutes;
use crate::training_method::TrainingMethod;
use crate::workout_model::{DistanceUnit, VolumeUnit};

/// `volume` in `method`'s unit for a reason line, a distance in the plan's `unit`: `4.2 mi`, `6.8 km` or `35 min`.
pub fn format_volume(method: &TrainingMethod, volume: f64, unit: DistanceUnit) -> String {
    match method.volume_unit() {
        VolumeUnit::DistanceM => {
            format!(
                "{} {}",
                format_one_decimal(volume / unit.metres()),
                unit.label()
            )
        }
        VolumeUnit::TimeSec => format_minutes(volume),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::training_method::{method_for, MethodId};

    #[test]
    fn distance_methods_format_miles_or_km() {
        let daniels = method_for(MethodId::Daniels);
        assert_eq!(
            format_volume(&daniels, 4.2 * 1609.344, DistanceUnit::MI),
            "4.2 mi"
        );
        assert_eq!(
            format_volume(&daniels, 6.8 * 1000.0, DistanceUnit::KM),
            "6.8 km"
        );
        assert_eq!(
            format_volume(&daniels, 1609.344, DistanceUnit::MI),
            "1.0 mi"
        );
    }

    #[test]
    fn time_methods_format_minutes() {
        let singles = method_for(MethodId::Singles);
        assert_eq!(format_volume(&singles, 2100.0, DistanceUnit::MI), "35 min");
        assert_eq!(format_volume(&singles, 2700.0, DistanceUnit::KM), "45 min");
    }
}
