//! Structured workout model — WorkoutModel.kt and WorkoutVolume.kt.

use crate::constants::{METERS_PER_KM, METERS_PER_MILE};
use crate::decimal_format::{format_decimal, DecimalError};
use crate::num::kotlin_round;

/// Unit a distance step is written in; as a plan's unit, the one its titles, distance steps and paces are written in
/// (QA-6): a plan is written in the athlete's display unit at the time, and a plan stored without one is in miles.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DistanceUnit {
    MI,
    KM,
}

impl DistanceUnit {
    /// Metres in one of this unit.
    pub fn metres(self) -> f64 {
        match self {
            DistanceUnit::MI => METERS_PER_MILE,
            DistanceUnit::KM => METERS_PER_KM,
        }
    }

    /// The unit as workout text and titles write it: `mi` or `km`.
    pub fn label(self) -> &'static str {
        match self {
            DistanceUnit::MI => "mi",
            DistanceUnit::KM => "km",
        }
    }
}

/// A pace target in seconds per mile; `fast_sec_per_mi` is the smaller number.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PaceBand {
    pub fast_sec_per_mi: f64,
    pub slow_sec_per_mi: f64,
}

impl PaceBand {
    pub fn new(fast_sec_per_mi: f64, slow_sec_per_mi: f64) -> PaceBand {
        PaceBand {
            fast_sec_per_mi,
            slow_sec_per_mi,
        }
    }

    /// The band's middle, the pace a step's missing distance or time is estimated at.
    pub fn mid_sec_per_mi(&self) -> f64 {
        (self.fast_sec_per_mi + self.slow_sec_per_mi) / 2.0
    }
}

/// Training zone a step belongs to; STRIDE and HILL are untimed neuromuscular work, REST is recovery.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Zone {
    E,
    M,
    T,
    I,
    R,
    SubT,
    Stride,
    Hill,
    Rest,
}

/// Step intensity as intervals.icu spells it after `intensity=`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StepIntensity {
    Warmup,
    Active,
    Interval,
    Rest,
    Cooldown,
}

impl StepIntensity {
    pub fn wire(self) -> &'static str {
        match self {
            StepIntensity::Warmup => "warmup",
            StepIntensity::Active => "active",
            StepIntensity::Interval => "interval",
            StepIntensity::Rest => "rest",
            StepIntensity::Cooldown => "cooldown",
        }
    }
}

/// Unit a method budgets weekly volume in: metres for Daniels, seconds for Singles.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VolumeUnit {
    DistanceM,
    TimeSec,
}

/// A single workout step; a distance step carries `distance_unit`, a time step only `duration_sec`.
/// `unread_pace_units` is the unit of a pace target intervals.icu returned that could not be read
/// (None: none, or read into `pace`), so verification names it instead of a target silently gone.
#[derive(Debug, Clone, PartialEq)]
pub struct LeafStep {
    pub label: Option<String>,
    pub duration_sec: Option<i32>,
    pub distance_m: Option<f64>,
    pub distance_unit: Option<DistanceUnit>,
    pub pace: Option<PaceBand>,
    pub intensity: StepIntensity,
    pub unread_pace_units: Option<String>,
    /// The one pace in sec/mi a calendar workout's step states when its target is a single value, not a range:
    /// `pace` is then a band either side of it, and the pace check judges and quotes this.
    pub stated_pace: Option<f64>,
}

impl LeafStep {
    /// A step as the Kotlin positional constructor writes it: label, time, distance, distance unit, pace band and
    /// intensity; `unread_pace_units` and `stated_pace` are None, as a generated or freshly parsed step has them.
    pub fn new(
        label: Option<&str>,
        duration_sec: Option<i32>,
        distance_m: Option<f64>,
        distance_unit: Option<DistanceUnit>,
        pace: Option<PaceBand>,
        intensity: StepIntensity,
    ) -> LeafStep {
        LeafStep {
            label: label.map(|l| l.to_string()),
            duration_sec,
            distance_m,
            distance_unit,
            pace,
            intensity,
            unread_pace_units: None,
            stated_pace: None,
        }
    }

    /// What this step is written in: its distance when it is a distance step (it names a unit, or has no time),
    /// else its time; None with neither.
    pub fn stated_amount(&self) -> Option<StepAmount> {
        let distance = self.distance_m;
        let duration = self.duration_sec;
        match distance {
            Some(d) if self.distance_unit.is_some() || duration.is_none() => {
                Some(StepAmount::Distance {
                    meters: d,
                    unit: self.distance_unit,
                })
            }
            _ => duration.map(|s| StepAmount::Time { seconds: s }),
        }
    }

    /// Whether this step's label is `label`, ignoring surrounding whitespace and letter case.
    pub fn has_label(&self, label: &str) -> bool {
        self.label
            .as_deref()
            .is_some_and(|l| l.trim().eq_ignore_ascii_case(label))
    }

    /// Whether this step is a walk, by its label: a walk back or a walk, which is no running distance (QA-24).
    pub fn is_walk(&self) -> bool {
        self.label.as_deref().is_some_and(|l| {
            let t = l.trim().to_ascii_lowercase();
            t == "walk back" || t == "walk"
        })
    }

    /// The step's volume in `unit`: its own distance or duration when it has one, else the other converted at
    /// its band's midpoint; 0.0 with nothing to convert. A walk's distance counts none unless `walks_counted`.
    pub fn volume(&self, unit: VolumeUnit, walks_counted: bool) -> f64 {
        if unit == VolumeUnit::DistanceM && self.is_walk() && !walks_counted {
            return 0.0;
        }
        let pace = self.pace.as_ref().map(PaceBand::mid_sec_per_mi);
        let distance = self.distance_m;
        let duration = self.duration_sec;
        match unit {
            VolumeUnit::DistanceM => match distance {
                Some(d) => d,
                None => match (duration, pace) {
                    (Some(dur), Some(p)) => dur as f64 / p * METERS_PER_MILE,
                    _ => 0.0,
                },
            },
            VolumeUnit::TimeSec => match duration {
                Some(dur) => dur as f64,
                None => match (distance, pace) {
                    (Some(d), Some(p)) => d / METERS_PER_MILE * p,
                    _ => 0.0,
                },
            },
        }
    }
}

/// What a step is measured in: a distance, in the unit it was written in when it names one, or a time.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum StepAmount {
    Distance {
        meters: f64,
        unit: Option<DistanceUnit>,
    },
    Time {
        seconds: i32,
    },
}

/// `metres` as every title and step line shows a metric distance: whole metres below 1 km (`400 m`), else
/// kilometres to at most two decimals (`1 km`, `1.2 km`), never `1000 m`.
pub fn metric_distance_text(metres: f64) -> Result<String, DecimalError> {
    let whole = kotlin_round(metres) as i64;
    if whole < METERS_PER_KM as i64 {
        Ok(format!("{whole} m"))
    } else {
        Ok(format!("{} km", format_decimal(metres / METERS_PER_KM)?))
    }
}

/// Step labels the generator writes and the title deriver, classifier and rules read back.
/// Compare with `has_label`, never by letter case.
pub mod step_labels {
    pub const EASY: &str = "easy";
    pub const LONG: &str = "long";
    pub const RACE: &str = "race";
    pub const WARM_UP: &str = "warm up";
    pub const COOL_DOWN: &str = "cool down";
    pub const STRIDES: &str = "strides";
    pub const JOG: &str = "jog";
    pub const WALK: &str = "walk";
    pub const WALK_BACK: &str = "walk back";
    pub const T: &str = "T";
    pub const I: &str = "I";
    pub const R: &str = "R";
    pub const SUB_T: &str = "sub-T";

    // Spellings read back from hand-written workouts; the generator writes none of these.
    pub const STRIDE: &str = "stride";
    pub const HILL_SPRINT: &str = "hill sprint";
    pub const HILL_SPRINTS: &str = "hill sprints";
}

/// `[steps]` performed `reps` times in order.
#[derive(Debug, Clone, PartialEq)]
pub struct RepeatBlock {
    pub reps: i32,
    pub steps: Vec<LeafStep>,
}

impl RepeatBlock {
    /// The block's work step: its first INTERVAL step, else its first step that is not a recovery, else its
    /// first step; None for an empty block. Titles and step lists name a repeat by it.
    pub fn work(&self) -> Option<&LeafStep> {
        self.steps
            .iter()
            .find(|s| s.intensity == StepIntensity::Interval)
            .or_else(|| {
                self.steps
                    .iter()
                    .find(|s| s.intensity != StepIntensity::Rest)
            })
            .or_else(|| self.steps.first())
    }
}

/// One node of a workout: a single step or a repeat block.
#[derive(Debug, Clone, PartialEq)]
pub enum StepNode {
    Leaf(LeafStep),
    Repeat(RepeatBlock),
}

/// A structured workout.
#[derive(Debug, Clone, PartialEq)]
pub struct WorkoutDoc {
    pub steps: Vec<StepNode>,
}

impl WorkoutDoc {
    /// Every step in execution order, each repeat block's steps expanded `reps` times.
    pub fn leaves(&self) -> Vec<LeafStep> {
        let mut out = Vec::new();
        for node in &self.steps {
            match node {
                StepNode::Leaf(step) => out.push(step.clone()),
                StepNode::Repeat(block) => {
                    for _ in 0..block.reps {
                        out.extend(block.steps.iter().cloned());
                    }
                }
            }
        }
        out
    }
}

/// How a method's workout titles state their volume: miles (Daniels) or minutes (Singles).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TitleStyle {
    Distance,
    Minutes,
}

#[cfg(test)]
mod tests {
    use super::*;

    fn step(label: Option<&str>, duration_sec: Option<i32>, distance_m: Option<f64>) -> LeafStep {
        LeafStep {
            label: label.map(str::to_string),
            duration_sec,
            distance_m,
            distance_unit: None,
            pace: None,
            intensity: StepIntensity::Active,
            unread_pace_units: None,
            stated_pace: None,
        }
    }

    #[test]
    fn stated_amount_prefers_a_distance_step() {
        let s = step(Some("easy"), Some(600), Some(1609.344));
        // Distance with no unit and a duration: time step (intervals.icu reads a paced time step back with a
        // derived distance and no unit, so that step stays a time step).
        assert_eq!(s.stated_amount(), Some(StepAmount::Time { seconds: 600 }));
        let s2 = LeafStep {
            distance_unit: Some(DistanceUnit::MI),
            ..s.clone()
        };
        assert_eq!(
            s2.stated_amount(),
            Some(StepAmount::Distance {
                meters: 1609.344,
                unit: Some(DistanceUnit::MI)
            })
        );
        let s3 = step(None, None, Some(1609.344));
        assert_eq!(
            s3.stated_amount(),
            Some(StepAmount::Distance {
                meters: 1609.344,
                unit: None
            })
        );
        let s4 = step(None, None, None);
        assert_eq!(s4.stated_amount(), None);
    }

    #[test]
    fn walk_detection_and_volume() {
        let walk = step(Some(" Walk Back "), None, None);
        assert!(walk.is_walk());
        assert!(walk.has_label("walk back"));
        let jog = step(Some("jog"), None, None);
        assert!(!jog.is_walk());
        // A walk's distance counts none unless walks_counted.
        let wd = LeafStep {
            distance_m: Some(800.0),
            ..walk.clone()
        };
        assert_eq!(wd.volume(VolumeUnit::DistanceM, false), 0.0);
        assert_eq!(wd.volume(VolumeUnit::DistanceM, true), 800.0);
        // Time volume counts the walk.
        let wt = LeafStep {
            duration_sec: Some(300),
            ..walk
        };
        assert_eq!(wt.volume(VolumeUnit::TimeSec, false), 300.0);
    }

    #[test]
    fn volume_converts_through_pace_midpoint() {
        let s = LeafStep {
            duration_sec: Some(600),
            pace: Some(PaceBand::new(540.0, 540.0)),
            ..step(None, None, None)
        };
        // 600 s at 9:00/mi -> 600/540 mi = 1788.16 m.
        assert!(
            (s.volume(VolumeUnit::DistanceM, false) - 600.0 / 540.0 * METERS_PER_MILE).abs() < 1e-9
        );
        let t = LeafStep {
            distance_m: Some(METERS_PER_MILE),
            pace: Some(PaceBand::new(540.0, 540.0)),
            ..step(None, None, None)
        };
        // 1 mi at 9:00/mi -> 540 s.
        assert!((t.volume(VolumeUnit::TimeSec, false) - 540.0).abs() < 1e-9);
        // Nothing to convert.
        let empty = step(None, None, None);
        assert_eq!(empty.volume(VolumeUnit::DistanceM, false), 0.0);
        assert_eq!(empty.volume(VolumeUnit::TimeSec, false), 0.0);
    }

    #[test]
    fn metric_distance_text_matches_kotlin() {
        assert_eq!(metric_distance_text(400.0).unwrap(), "400 m");
        assert_eq!(metric_distance_text(999.0).unwrap(), "999 m");
        assert_eq!(metric_distance_text(1000.0).unwrap(), "1 km");
        assert_eq!(metric_distance_text(1200.0).unwrap(), "1.2 km");
        assert_eq!(metric_distance_text(1250.0).unwrap(), "1.25 km"); // two decimals, not distance_figure's one
    }

    #[test]
    fn leaves_expands_repeats() {
        let doc = WorkoutDoc {
            steps: vec![
                StepNode::Leaf(step(Some("warm up"), Some(600), None)),
                StepNode::Repeat(RepeatBlock {
                    reps: 3,
                    steps: vec![
                        step(Some("I"), Some(180), None),
                        step(Some("walk back"), Some(90), None),
                    ],
                }),
                StepNode::Leaf(step(Some("cool down"), Some(600), None)),
            ],
        };
        let leaves = doc.leaves();
        assert_eq!(leaves.len(), 8);
        assert_eq!(leaves[1].label.as_deref(), Some("I"));
        assert_eq!(leaves[6].label.as_deref(), Some("walk back"));
    }

    #[test]
    fn work_picks_interval_then_non_rest_then_first() {
        let interval = LeafStep {
            intensity: StepIntensity::Interval,
            ..step(Some("I"), Some(180), None)
        };
        let block = RepeatBlock {
            reps: 4,
            steps: vec![step(Some("walk back"), Some(90), None), interval],
        };
        // INTERVAL comes first even though the walk is listed first.
        assert_eq!(block.work().unwrap().label.as_deref(), Some("I"));
        let block2 = RepeatBlock {
            reps: 1,
            steps: vec![step(Some("walk back"), Some(90), None)],
        };
        assert_eq!(block2.work().unwrap().label.as_deref(), Some("walk back"));
        let block3 = RepeatBlock {
            reps: 1,
            steps: vec![],
        };
        assert!(block3.work().is_none());
    }

    #[test]
    fn intensity_wire_strings() {
        assert_eq!(StepIntensity::Warmup.wire(), "warmup");
        assert_eq!(StepIntensity::Interval.wire(), "interval");
        assert_eq!(StepIntensity::Cooldown.wire(), "cooldown");
    }

    #[test]
    fn pace_band_mid() {
        let band = PaceBand::new(540.0, 560.0);
        assert_eq!(band.mid_sec_per_mi(), 550.0);
    }

    #[test]
    fn distance_unit_metres_and_labels() {
        assert_eq!(DistanceUnit::MI.metres(), METERS_PER_MILE);
        assert_eq!(DistanceUnit::KM.metres(), 1000.0);
        assert_eq!(DistanceUnit::MI.label(), "mi");
        assert_eq!(DistanceUnit::KM.label(), "km");
    }
}
