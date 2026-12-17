//! What the threshold card rests on — ThresholdBasis.kt.

use chrono::NaiveDate;

use crate::workout_model::PaceBand;

/// What the threshold card rests on: the anchor `anchor_name` on `anchor_date` over `distance_m` in
/// `time_sec`, both normalised, its `vdot` and that VDOT's T pace `t_pace_sec_per_mi`; the analysed
/// plan's own T band `plan_t_pace` and the athlete's Run threshold setting `setting_sec_per_mi`, each
/// None when there is none. Display only; it is not itself a write.
#[derive(Debug, Clone, PartialEq)]
pub struct ThresholdBasis {
    pub anchor_name: String,
    pub anchor_date: NaiveDate,
    pub distance_m: f64,
    pub time_sec: i32,
    pub vdot: f64,
    pub t_pace_sec_per_mi: f64,
    pub plan_t_pace: Option<PaceBand>,
    pub setting_sec_per_mi: Option<f64>,
}
