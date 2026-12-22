//! Compare a realigned plan with the applied one week by week — RealignDiff.kt.

use crate::num::KotlinSum;
use chrono::{Duration, NaiveDate};

use crate::calendar_math::monday_on_or_before;
use crate::english_date_format::format_english_day_month;
use crate::suggestion_diff::PlanDiffLine;

/// A workout as a realignment comparison reads it.
#[derive(Debug, Clone, PartialEq)]
pub struct DiffWorkout {
    pub date: NaiveDate,
    pub title: String,
    pub volume: f64,
}

/// Compare each calendar week through the last workout in either plan.
pub fn realign_diff(
    current: &[DiffWorkout],
    proposed: &[DiffWorkout],
    from: NaiveDate,
    format_volume: &dyn Fn(f64) -> String,
) -> Vec<PlanDiffLine> {
    let first = monday_on_or_before(from);
    // (current + proposed).maxOfOrNull { it.date } ?: first — Kotlin's maxOfOrNull keeps the first.
    let last = {
        let mut best: Option<NaiveDate> = None;
        for w in current.iter().chain(proposed.iter()) {
            let better = match best {
                None => true,
                Some(m) => w.date > m,
            };
            if better {
                best = Some(w.date);
            }
        }
        monday_on_or_before(best.unwrap_or(first))
    };
    let week = |workouts: &[DiffWorkout], monday: NaiveDate| -> String {
        let in_week: Vec<&DiffWorkout> = workouts
            .iter()
            .filter(|w| monday_on_or_before(w.date) == monday)
            .collect();
        let volume: f64 = in_week.iter().map(|w| w.volume).kotlin_sum();
        let volume = format_volume(volume);
        if in_week.is_empty() {
            "No workouts".to_string()
        } else {
            let titles: Vec<&str> = in_week.iter().map(|w| w.title.as_str()).collect();
            format!("{volume} · {}", titles.join(", "))
        }
    };
    let mut out: Vec<PlanDiffLine> = Vec::new();
    let mut monday = first;
    while monday <= last {
        out.push(PlanDiffLine {
            label: format_english_day_month(monday),
            now: week(current, monday),
            proposed: Some(week(proposed, monday)),
        });
        monday += Duration::weeks(1);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    /// Mirrors `RealignDiffTest.kt`.
    #[test]
    fn compares_weeks_in_order_across_a_year_boundary_including_empty_weeks() {
        let current = vec![DiffWorkout {
            date: d(2026, 12, 31),
            title: "Easy".to_string(),
            volume: 3.0,
        }];
        let proposed = vec![DiffWorkout {
            date: d(2027, 1, 11),
            title: "Long".to_string(),
            volume: 5.0,
        }];
        assert_eq!(
            vec![
                PlanDiffLine {
                    label: "28 Dec".to_string(),
                    now: "3 · Easy".to_string(),
                    proposed: Some("No workouts".to_string()),
                },
                PlanDiffLine {
                    label: "4 Jan".to_string(),
                    now: "No workouts".to_string(),
                    proposed: Some("No workouts".to_string()),
                },
                PlanDiffLine {
                    label: "11 Jan".to_string(),
                    now: "No workouts".to_string(),
                    proposed: Some("5 · Long".to_string()),
                },
            ],
            realign_diff(&current, &proposed, d(2026, 12, 30), &|v| (v as i64)
                .to_string())
        );
    }

    #[test]
    fn empty_plans_show_one_empty_week() {
        assert_eq!(
            vec![PlanDiffLine {
                label: "28 Dec".to_string(),
                now: "No workouts".to_string(),
                proposed: Some("No workouts".to_string()),
            }],
            realign_diff(&[], &[], d(2026, 12, 31), &|v| v.to_string())
        );
    }
}
