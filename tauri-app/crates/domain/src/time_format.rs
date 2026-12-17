//! Duration, pace and goal-time presentation — TimeFormat.kt.

use crate::constants::{METERS_PER_MILE, SECONDS_PER_HOUR, SECONDS_PER_MINUTE};
use crate::num::kotlin_round;
use crate::workout_model::{DistanceUnit, PaceBand};

/// A whole number of seconds as a duration: `h:mm:ss` from an hour up (`1:27:40`), else `m:ss` (`59:59`).
pub fn format_duration(total_sec: i64) -> String {
    if total_sec < SECONDS_PER_HOUR as i64 {
        format!(
            "{}:{:02}",
            total_sec / SECONDS_PER_MINUTE as i64,
            total_sec % SECONDS_PER_MINUTE as i64
        )
    } else {
        let mss = format_duration(total_sec % SECONDS_PER_HOUR as i64);
        format!("{}:{:0>5}", total_sec / SECONDS_PER_HOUR as i64, mss)
    }
}

/// The longest goal time a plan takes: a day.
pub const MAX_GOAL_TIME_SEC: i32 = 24 * SECONDS_PER_HOUR;

/// A step's time as titles and step lists write it: whole minutes as `65 min`, under a minute as `20 s`,
/// otherwise `4:30 min` under an hour and `1:05:30` from one up.
pub fn step_duration_text(seconds: i32) -> String {
    if seconds % SECONDS_PER_MINUTE == 0 {
        format!("{} min", seconds / SECONDS_PER_MINUTE)
    } else if seconds < SECONDS_PER_MINUTE {
        format!("{seconds} s")
    } else if seconds < SECONDS_PER_HOUR {
        format!("{} min", format_duration(seconds as i64))
    } else {
        format_duration(seconds as i64)
    }
}

/// Whole seconds in a race or goal time typed as `h:mm:ss` or `m:ss` (the inverse of `format_duration`), or None
/// when `text` is neither, has minutes or seconds of 60 or more, is not positive or does not fit an Int.
pub fn parse_race_time(text: &str) -> Option<i32> {
    let parts: Vec<i32> = text
        .trim()
        .split(':')
        .map(|p| p.parse::<i32>().ok())
        .collect::<Option<Vec<i32>>>()?;
    if parts.len() < 2 || parts.len() > 3 {
        return None;
    }
    if parts.iter().any(|&p| p < 0) {
        return None;
    }
    if parts[1..].iter().any(|&p| p >= SECONDS_PER_MINUTE) {
        return None;
    }
    let mut seconds: i64 = 0;
    for part in &parts {
        seconds = seconds * SECONDS_PER_MINUTE as i64 + *part as i64;
    }
    if (1..=i32::MAX as i64).contains(&seconds) {
        Some(seconds as i32)
    } else {
        None
    }
}

/// A race goal typed as for `parse_race_time`, or None when it is not one or is longer than `MAX_GOAL_TIME_SEC`.
pub fn parse_goal_time(text: &str) -> Option<i32> {
    parse_race_time(text).filter(|&s| s <= MAX_GOAL_TIME_SEC)
}

/// `total_sec` in whole minutes, rounded half-up (ties toward positive infinity).
pub fn whole_minutes(total_sec: f64) -> i32 {
    kotlin_round(total_sec / SECONDS_PER_MINUTE as f64) as i32
}

/// `n` `unit`s, or `1 unit`: "1 week", "3 weeks", "0 runs".
pub fn count_of(n: i64, unit: &str) -> String {
    if n == 1 {
        format!("1 {unit}")
    } else {
        format!("{n} {unit}s")
    }
}

/// `total_sec` as whole minutes, for example `45 min`.
pub fn format_minutes(total_sec: f64) -> String {
    format!("{} min", whole_minutes(total_sec))
}

/// `m:ss` for a pace in seconds per mile, rounded half-up to whole seconds.
pub fn format_pace(sec_per_mi: f64) -> String {
    format_duration(kotlin_round(sec_per_mi) as i64)
}

impl PaceBand {
    /// intervals.icu pace-target text `<fast>/mi-<slow>/mi`, or `<fast>/km-<slow>/km` in `unit` km. The smaller
    /// value is written first whichever field holds it, because intervals.icu reads the first value as the fast end.
    pub fn wire_text(&self, unit: DistanceUnit) -> String {
        let per_unit = unit.metres() / METERS_PER_MILE;
        let fast = self.fast_sec_per_mi.min(self.slow_sec_per_mi) * per_unit;
        let slow = self.fast_sec_per_mi.max(self.slow_sec_per_mi) * per_unit;
        format!(
            "{}/{}-{}/{}",
            format_pace(fast),
            unit.label(),
            format_pace(slow),
            unit.label()
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn format_duration_matches_kotlin() {
        assert_eq!(format_duration(0), "0:00");
        assert_eq!(format_duration(65), "1:05");
        assert_eq!(format_duration(3599), "59:59");
        assert_eq!(format_duration(3600), "1:00:00");
        assert_eq!(format_duration(3665), "1:01:05");
        assert_eq!(format_duration(5975), "1:39:35");
    }

    #[test]
    fn step_duration_text_matches_kotlin() {
        assert_eq!(step_duration_text(3900), "65 min");
        assert_eq!(step_duration_text(20), "20 s");
        assert_eq!(step_duration_text(270), "4:30 min");
        assert_eq!(step_duration_text(3930), "1:05:30");
        assert_eq!(step_duration_text(60), "1 min");
    }

    #[test]
    fn parse_race_time_matches_kotlin() {
        assert_eq!(parse_race_time("25:27"), Some(1527));
        assert_eq!(parse_race_time("1:27:40"), Some(5260));
        assert_eq!(parse_race_time(" 0:45 "), Some(45));
        assert_eq!(parse_race_time("25"), None);
        assert_eq!(parse_race_time("1:2:3:4"), None);
        assert_eq!(parse_race_time("0:60"), None);
        assert_eq!(parse_race_time("60:00"), Some(3600)); // only the seconds part must be < 60
        assert_eq!(parse_race_time("-1:00"), None);
        assert_eq!(parse_race_time("0:00"), None);
        assert_eq!(parse_race_time("abc"), None);
        assert_eq!(parse_race_time(""), None);
        assert_eq!(parse_race_time("1:05"), Some(65));
    }

    #[test]
    fn parse_goal_time_caps_at_a_day() {
        assert_eq!(parse_goal_time("25:27"), Some(1527));
        assert_eq!(parse_goal_time("24:00:00"), Some(86400));
        assert_eq!(parse_goal_time("24:00:01"), None);
    }

    #[test]
    fn whole_minutes_and_format_minutes() {
        assert_eq!(whole_minutes(2700.0), 45);
        assert_eq!(whole_minutes(2729.0), 45); // 45.48 -> 45
        assert_eq!(whole_minutes(2731.0), 46); // 45.52 -> 46
        assert_eq!(whole_minutes(2730.0), 46); // tie 45.5 -> 46 (toward +inf)
        assert_eq!(format_minutes(2700.0), "45 min");
    }

    #[test]
    fn count_of_matches_kotlin() {
        assert_eq!(count_of(1, "week"), "1 week");
        assert_eq!(count_of(3, "week"), "3 weeks");
        assert_eq!(count_of(0, "run"), "0 runs");
    }

    #[test]
    fn format_pace_rounds_half_up() {
        assert_eq!(format_pace(543.2), "9:03");
        assert_eq!(format_pace(543.5), "9:04"); // tie 543.5 -> 544 (toward +inf)
        assert_eq!(format_pace(542.5), "9:03"); // tie 542.5 -> 543 (toward +inf)
    }

    #[test]
    fn wire_text_writes_fast_first() {
        let band = PaceBand::new(560.0, 540.0); // fast field holds the larger number on purpose
        assert_eq!(band.wire_text(DistanceUnit::MI), "9:00/mi-9:20/mi");
        let km_band = PaceBand::new(350.0, 360.0);
        // per km: 350 * 1000/1609.344 = 217.48 -> 3:37; 360 * ... = 223.7 -> 3:44
        assert_eq!(km_band.wire_text(DistanceUnit::KM), "3:37/km-3:44/km");
    }
}
