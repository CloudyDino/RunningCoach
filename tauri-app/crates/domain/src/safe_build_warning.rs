//! Port of `SafeBuildWarning.kt`.

/// The plan builder's non-blocking notice for a `ceiling` above the safe-ramp `peak` (SPEC AC 60):
/// reaching it from `current_volume` in `build_weeks` weeks exceeds the safe build rate.
/// `longest_week1_run`, set when the per-run guard shortened a week-1 run, comes with the athlete's
/// `recent_longest_run` (AC 61). Volumes are in the method's unit; [`SafeBuildWarning::message`]
/// shows them in the user's.
#[derive(Debug, Clone, PartialEq)]
pub struct SafeBuildWarning {
    pub ceiling: f64,
    pub current_volume: f64,
    pub build_weeks: i32,
    pub peak: f64,
    pub longest_week1_run: Option<f64>,
    pub recent_longest_run: Option<f64>,
    pub built_peak: Option<f64>,
}

impl SafeBuildWarning {
    /// Kotlin's constructor: the six required fields, with `built_peak` at its Kotlin default (None).
    pub fn new(
        ceiling: f64,
        current_volume: f64,
        build_weeks: i32,
        peak: f64,
        longest_week1_run: Option<f64>,
        recent_longest_run: Option<f64>,
    ) -> SafeBuildWarning {
        SafeBuildWarning {
            ceiling,
            current_volume,
            build_weeks,
            peak,
            longest_week1_run,
            recent_longest_run,
            built_peak: None,
        }
    }

    /// The notice, each volume shown by `volume`; the peak it names is the plan's own peak week,
    /// `built_peak`, when known, so it reads as the preview's Peak week and the new-territory notice
    /// do (QA-26), else the safe-ramp `peak`.
    pub fn message(&self, volume: &dyn Fn(f64) -> String) -> String {
        let per_run = self
            .longest_week1_run
            .map(|longest| {
                let recent = self
                    .recent_longest_run
                    .map(|r| format!("your longest recent run is {}", volume(r)));
                format!(
                    " Your longest week-1 run is {}; {}.",
                    volume(longest),
                    recent.unwrap_or_else(|| "you have no recent run".to_string())
                )
            })
            .unwrap_or_default();
        format!(
            "Reaching {} from {} in {} weeks exceeds the safe build rate; the plan will peak at {}.",
            volume(self.ceiling),
            volume(self.current_volume),
            self.build_weeks,
            volume(self.built_peak.unwrap_or(self.peak))
        ) + &per_run
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::decimal_format::kotlin_double_to_string;

    /// The desktop tests show volumes with `"$it mi"`, Kotlin `Double` interpolation.
    fn volume(mi: f64) -> String {
        format!("{} mi", kotlin_double_to_string(mi))
    }

    #[test]
    fn message_includes_the_built_peak_and_missing_recent_run() {
        let warning = SafeBuildWarning {
            built_peak: Some(35.0),
            ..SafeBuildWarning::new(50.0, 20.0, 11, 40.0, Some(6.0), None)
        };
        assert_eq!(
            warning.message(&volume),
            "Reaching 50.0 mi from 20.0 mi in 11 weeks exceeds the safe build rate; \
             the plan will peak at 35.0 mi. Your longest week-1 run is 6.0 mi; you have no recent run."
        );
    }

    #[test]
    fn message_falls_back_to_safe_peak_and_includes_recent_run() {
        let warning = SafeBuildWarning::new(50.0, 20.0, 11, 40.0, Some(6.0), Some(5.0));
        assert_eq!(
            warning.message(&volume),
            "Reaching 50.0 mi from 20.0 mi in 11 weeks exceeds the safe build rate; \
             the plan will peak at 40.0 mi. Your longest week-1 run is 6.0 mi; your longest recent run is 5.0 mi."
        );
    }
}
