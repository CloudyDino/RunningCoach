//! Shared numeric constants — WorkoutModel.kt and CalendarConstants.kt.

/// International mile in metres; every sec/mi pace and `mi` amount converts through this.
pub const METERS_PER_MILE: f64 = 1609.344;

pub const SECONDS_PER_MINUTE: i32 = 60;

pub const SECONDS_PER_HOUR: i32 = 3600;

// Standard race distances in metres: the anchor normalisation targets and the race distances plans name.
pub const FIVE_K_M: f64 = 5000.0;
pub const TEN_K_M: f64 = 10000.0;
pub const FIFTEEN_K_M: f64 = 15000.0;
pub const HALF_MARATHON_M: f64 = 21097.5;
pub const MARATHON_M: f64 = 42195.0;

/// Metres in a kilometre.
pub const METERS_PER_KM: f64 = 1000.0;

/// Weeks of history behind the anchor and the default volume ceiling.
pub const LOOKBACK_WEEKS: i32 = 26;

/// Days in a Monday-to-Sunday week.
pub const DAYS_PER_WEEK: i64 = 7;

/// Activity types that count as running, for anchors here and for volume in analytics.
pub const RUN_TYPES: &[&str] = &["Run", "TrailRun", "VirtualRun"];
