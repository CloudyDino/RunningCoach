//! Where a fitness anchor comes from — Anchor.kt and ManualRaceResult.kt.
//!
//! Kotlin's `AnchorSelector` object becomes this module's free functions (`anchor::candidates`, `anchor::strip_recoveries`,
//! …); the name mappings are one-to-one. The name-hint regexes are compiled once via `LazyLock`.

use crate::num::KotlinSum;
use chrono::{Duration, NaiveDate};
use std::cmp::Ordering;
use std::sync::LazyLock;

use crate::constants::{
    FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, LOOKBACK_WEEKS, MARATHON_M, METERS_PER_MILE, RUN_TYPES,
    TEN_K_M,
};
use crate::run_activity::RunActivity;
use crate::vdot::{self, ZonePoint};

/// A race result the user entered by hand.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ManualRaceResult {
    pub date: NaiveDate,
    pub distance_m: f64,
    pub time_sec: f64,
}

/// Where a fitness anchor comes from: a race, a run marked as a hard effort, a result entered by hand, or, with
/// none of those, an estimate from the athlete's recent easy running (`EASY_RUNS`, `easy_run_estimate`; QA-1).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum AnchorSource {
    Race,
    HardEffort,
    Manual,
    EasyRuns,
}

impl AnchorSource {
    /// How an anchor's source is shown, and names an anchor that has no activity name of its own.
    pub fn label(self) -> &'static str {
        match self {
            AnchorSource::Race => "Race",
            AnchorSource::HardEffort => "Hard effort",
            AnchorSource::Manual => "Entered by hand",
            AnchorSource::EasyRuns => "Estimated from your easy runs",
        }
    }
}

/// A race-quality effort that can set the athlete's VDOT; `activity_id` is None for a manual result.
#[derive(Debug, Clone, PartialEq)]
pub struct AnchorCandidate {
    pub source: AnchorSource,
    pub date: NaiveDate,
    pub distance_m: f64,
    pub time_sec: f64,
    pub activity_id: Option<String>,
}

/// The standard race distance a race of any length is read as, the one key every per-distance table uses.
pub const STANDARD_DISTANCES_M: [f64; 6] = [
    METERS_PER_MILE,
    FIVE_K_M,
    TEN_K_M,
    FIFTEEN_K_M,
    HALF_MARATHON_M,
    MARATHON_M,
];

const RECOVERY_INTERVAL_TYPE: &str = "RECOVERY";
const NORMALISE_TOLERANCE: f64 = 0.05;

/// Weeks back from today in which `default_anchor` looks first.
pub const RECENT_ANCHOR_WEEKS: i32 = 12;

/// Weeks back, from today, whose easy runs set the typical easy pace (`typical_easy_pace`).
pub const EASY_PACE_WEEKS: i64 = 8;

// App defaults (no book source): the fewest easy runs a typical pace is read from, and the shortest run that counts.
const EASY_PACE_MIN_RUNS: usize = 3;
const EASY_RUN_MIN_SEC: i32 = 600;

// App default (no book source): how near the athlete's typical easy pace a ticked effort's moving pace marks it
// as an easy run (QA-1, batch A COR-2): 30 s/mi, about 19 s/km.
const EASY_LOOKALIKE_SEC_PER_MI: f64 = 30.0;

/// The warning beside an anchor that `looks_easy` (QA-1).
pub const LOOKS_EASY_WARNING: &str =
    "This run looks like an easy run; paces from it may be too slow.";

// Name hints that suggest a race or workout, case-insensitive whole words: app default (no book source).
static RACE_NAME: LazyLock<fancy_regex::Regex> =
    LazyLock::new(|| fancy_regex::Regex::new(r"(?i)\brace\b").unwrap());

static WORKOUT_NAME_HINTS: LazyLock<Vec<fancy_regex::Regex>> = LazyLock::new(|| {
    [
        r"(?i)\b(parkrun|tt|time trial|attempt|tempo|threshold|intervals?|reps?|fartlek|track|sub-t|vo2\w*|progression)\b",
        r"(?i)\b\d+\s?x(?=\d|\b)",
        r"(?i)\bhill\s+(repeats?|sprints?|workout)\b",
        r"(?i)\b\d+\s?x\b.*\bhills?\b",
        r"(?i)^hills$",
    ]
    .iter()
    .map(|p| fancy_regex::Regex::new(p).unwrap())
    .collect()
});

// Name words that mark a run as easy: app default (no book source).
static EASY_NAME: LazyLock<fancy_regex::Regex> = LazyLock::new(|| {
    fancy_regex::Regex::new(r"(?i)\b(easy|recovery|long\s+run|shake-?out|walk)\b").unwrap()
});

/// The static name-hint patterns are fixed and simple; a match-time error is not possible.
fn is_match(re: &fancy_regex::Regex, text: &str) -> bool {
    re.is_match(text).expect("static name-hint pattern")
}

/// Running candidates dated within the `LOOKBACK_WEEKS` window ending `today`, newest first.
pub fn candidates(
    activities: &[RunActivity],
    hard_effort_ids: &std::collections::HashSet<String>,
    manual: &[ManualRaceResult],
    today: NaiveDate,
) -> Vec<AnchorCandidate> {
    let oldest = today - Duration::weeks(LOOKBACK_WEEKS as i64);
    // A race-flagged ride or swim says nothing about running fitness.
    let from_activities: Vec<AnchorCandidate> = activities
        .iter()
        .filter(|it| {
            it.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
                && is_effort(it, hard_effort_ids)
        })
        .filter_map(strip_recoveries)
        .collect();
    let from_manual: Vec<AnchorCandidate> = manual
        .iter()
        .map(|it| AnchorCandidate {
            source: AnchorSource::Manual,
            date: it.date,
            distance_m: it.distance_m,
            time_sec: it.time_sec,
            activity_id: None,
        })
        .collect();
    let mut all = from_activities;
    all.extend(from_manual);
    all.retain(|it| it.date >= oldest && it.date <= today);
    all.sort_by_key(|candidate| std::cmp::Reverse(candidate.date));
    all
}

/// Whether `run` can be an anchor: a race, or a run the athlete marked hard (`hard_effort_ids`).
pub fn is_effort(run: &RunActivity, hard_effort_ids: &std::collections::HashSet<String>) -> bool {
    run.race || hard_effort_ids.contains(&run.id)
}

/// Whether `run` is likely a race or workout, so the plan builder's collapsed hard-efforts list offers it as an
/// anchor (SPEC AC 113, DOMAIN "Pace: Anchor normalisation"): an `is_effort`, or a name that hints at a workout;
/// else, unless it is an easy-sounding name, an average pace at or faster than the slow edge of `anchor`'s M band,
/// or an average heart rate at or above `threshold_hr_floor`. Numeric effort evidence overrides easy names and short
/// runs. Without an anchor or a floor that check is left out.
pub fn likely_effort(
    run: &RunActivity,
    hard_effort_ids: &std::collections::HashSet<String>,
    anchor: Option<&AnchorCandidate>,
    threshold_hr_floor: Option<f64>,
) -> bool {
    if is_effort(run, hard_effort_ids) {
        return true;
    }
    let name = run.name.as_deref().unwrap_or("");
    let easy_name = is_match(&EASY_NAME, name);
    if !easy_name && is_match(&RACE_NAME, name) {
        return true;
    }
    if WORKOUT_NAME_HINTS.iter().any(|re| is_match(re, name)) {
        return true;
    }
    let pace = run.pace_sec_per_mi();
    let marathon_slowest = anchor.map(|a| vdot::zones(anchor_vdot(a)).m.slow_sec_per_mi);
    if let (Some(pace), Some(marathon_slowest)) = (pace, marathon_slowest) {
        if pace <= marathon_slowest {
            return true;
        }
    }
    let heart_rate = run.average_heartrate;
    if let (Some(heart_rate), Some(floor)) = (heart_rate, threshold_hr_floor) {
        if heart_rate >= floor {
            return true;
        }
    }
    // All other runs, including short or easy-named ones, need one of the positive cues above.
    false
}

/// The best recent effort (user decision 2026-12-02): the candidate with the highest VDOT (`anchor_vdot`) dated
/// within `RECENT_ANCHOR_WEEKS` weeks of `today`, or, with none there, within `LOOKBACK_WEEKS`; on equal VDOT the
/// newer one. A newer effort run below race effort (a progressive 10K, say) thus never displaces a faster recent
/// race. None without a candidate in the lookback window.
///
/// Kotlin's `maxWithOrNull(compareBy(...))` keeps the *first* maximum; this folds with a strict comparison to match.
pub fn default_anchor(candidates: &[AnchorCandidate], today: NaiveDate) -> Option<AnchorCandidate> {
    let oldest = today - Duration::weeks(LOOKBACK_WEEKS as i64);
    let recent_oldest = today - Duration::weeks(RECENT_ANCHOR_WEEKS as i64);
    let in_window: Vec<&AnchorCandidate> = candidates
        .iter()
        .filter(|it| it.date >= oldest && it.date <= today)
        .collect();
    let recent: Vec<&AnchorCandidate> = in_window
        .iter()
        .filter(|it| it.date >= recent_oldest)
        .copied()
        .collect();
    let pool: Vec<&AnchorCandidate> = if recent.is_empty() { in_window } else { recent };
    let mut best: Option<&AnchorCandidate> = None;
    for candidate in pool {
        match best {
            None => best = Some(candidate),
            Some(current) => {
                let ord = anchor_vdot(candidate)
                    .partial_cmp(&anchor_vdot(current))
                    .expect("finite vdot")
                    .then(candidate.date.cmp(&current.date));
                if ord == Ordering::Greater {
                    best = Some(candidate);
                }
            }
        }
    }
    best.cloned()
}

/// The effort with embedded recoveries removed: a standing recovery inside an activity is not race time. Recovery
/// intervals carry only elapsed time, so they come off the activity's elapsed time (like from like); taking them
/// off moving time, which already excludes standing, would remove a standing recovery twice and inflate VDOT.
/// Intervals that are all recoveries mark no rest inside the effort: intervals.icu types intervals by intensity
/// against the athlete's threshold setting, so a steady effort slower than that setting can come back as nothing
/// but recoveries, and the whole activity is then the effort. None when the activity lacks a distance or elapsed
/// time (redacted or manual entries) or when nothing positive remains once recoveries are removed, so no candidate
/// yields a non-finite VDOT.
pub fn strip_recoveries(activity: &RunActivity) -> Option<AnchorCandidate> {
    let distance_m = activity.distance_m?;
    let elapsed_sec = activity.elapsed_time_sec?;
    let recoveries: Vec<_> = activity
        .intervals
        .iter()
        .filter(|it| it.r#type == RECOVERY_INTERVAL_TYPE)
        .collect();
    // takeIf { it.size < activity.intervals.size }.orEmpty(): all-recoveries means no rest inside the effort.
    let recoveries: Vec<_> = if recoveries.len() < activity.intervals.len() {
        recoveries
    } else {
        Vec::new()
    };
    let effort_distance_m = distance_m - recoveries.iter().map(|it| it.distance_m).kotlin_sum();
    let effort_sec = elapsed_sec as f64
        - recoveries
            .iter()
            .map(|it| it.elapsed_time_sec as f64)
            .kotlin_sum();
    if effort_distance_m <= 0.0 || effort_sec <= 0.0 {
        return None;
    }
    Some(AnchorCandidate {
        source: if activity.race {
            AnchorSource::Race
        } else {
            AnchorSource::HardEffort
        },
        date: activity.start_date_local.date(),
        distance_m: effort_distance_m,
        time_sec: effort_sec,
        activity_id: Some(activity.id.clone()),
    })
}

/// The athlete's typical recent easy pace in sec/mi: the median moving pace of the runs of the last
/// `EASY_PACE_WEEKS` weeks before `today` that are not likely efforts (races, marked hard efforts, workout names,
/// or an average heart rate at or above `threshold_hr_floor`; `likely_effort` with no anchor, batch A COR-3), each
/// at least a mile and 10 minutes long; None with fewer than 3 of them.
pub fn typical_easy_pace(
    runs: &[RunActivity],
    hard_effort_ids: &std::collections::HashSet<String>,
    today: NaiveDate,
    threshold_hr_floor: Option<f64>,
) -> Option<f64> {
    let from = today - Duration::weeks(EASY_PACE_WEEKS);
    let mut paces: Vec<f64> = runs
        .iter()
        .filter(|it| {
            it.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t))
                && it.start_date_local.date() >= from
                && it.start_date_local.date() < today
        })
        .filter(|it| !likely_effort(it, hard_effort_ids, None, threshold_hr_floor))
        .filter(|it| {
            it.distance_m.unwrap_or(0.0) >= METERS_PER_MILE
                && it.moving_time_sec.unwrap_or(0) >= EASY_RUN_MIN_SEC
        })
        .filter_map(|it| it.pace_sec_per_mi())
        .collect();
    paces.sort_by(|a, b| a.partial_cmp(b).expect("finite paces"));
    if paces.len() < EASY_PACE_MIN_RUNS {
        return None;
    }
    let mid = paces.len() / 2;
    Some(if paces.len() % 2 == 1 {
        paces[mid]
    } else {
        (paces[mid - 1] + paces[mid]) / 2.0
    })
}

/// The anchor estimated from the athlete's easy running when no race, hard effort or result is there (QA-1): the
/// VDOT whose easy band holds their `typical_easy_pace`, taken on the conservative side, the lowest such VDOT,
/// whose band's fast edge is that pace. Expressed as the 5K that VDOT predicts, dated `today`, so every VDOT
/// reading of an anchor reads it alike; None without a typical easy pace. Runs at or above `threshold_hr_floor`
/// are left out of the easy runs.
pub fn easy_run_estimate(
    runs: &[RunActivity],
    hard_effort_ids: &std::collections::HashSet<String>,
    today: NaiveDate,
    threshold_hr_floor: Option<f64>,
) -> Option<AnchorCandidate> {
    let pace = typical_easy_pace(runs, hard_effort_ids, today, threshold_hr_floor)?;
    let vdot = vdot::from_pace(pace, ZonePoint::EFast);
    let time = vdot::race_time_sec_or_null(vdot, FIVE_K_M)?;
    Some(AnchorCandidate {
        source: AnchorSource::EasyRuns,
        date: today,
        distance_m: FIVE_K_M,
        time_sec: time,
        activity_id: None,
    })
}

/// Whether `candidate`, a run the athlete ticked as a hard effort, looks like an easy run (QA-1): its moving pace
/// is within `EASY_LOOKALIKE_SEC_PER_MI` of the athlete's moving `easy_pace`, or slower, so paces set from it would
/// be slower than their own easy running. Never a race (race-flagged or entered by hand): a novice's race can be run
/// near their easy pace (batch A COR-2). The effort's moving pace is `run`'s when the candidate is the whole
/// activity, like the easy pace's, else the candidate's own once recoveries are taken off.
pub fn looks_easy(
    candidate: &AnchorCandidate,
    easy_pace: Option<f64>,
    run: Option<&RunActivity>,
) -> bool {
    let easy_pace = match easy_pace {
        Some(pace) => pace,
        None => return false,
    };
    if candidate.activity_id.is_none() || candidate.source != AnchorSource::HardEffort {
        return false;
    }
    let whole = run.and_then(|r| {
        (r.id == candidate.activity_id.as_deref().unwrap_or("")
            && r.distance_m == Some(candidate.distance_m))
        .then_some(r)
    });
    let effort_pace = whole
        .and_then(|r| r.pace_sec_per_mi())
        .unwrap_or_else(|| candidate.time_sec / (candidate.distance_m / METERS_PER_MILE));
    effort_pace >= easy_pace - EASY_LOOKALIKE_SEC_PER_MI
}

/// The standard race distance within 5% of `distance_m`, or None when none is (SPEC AC 151).
pub fn standard_distance(distance_m: f64) -> Option<f64> {
    STANDARD_DISTANCES_M
        .iter()
        .find(|&&standard| (distance_m - standard).abs() <= NORMALISE_TOLERANCE * standard)
        .copied()
}

/// Rescales an effort within 5% of a standard race distance to that distance
/// (`t_norm = t_raw × standard / actual`).
pub fn normalise(c: &AnchorCandidate) -> AnchorCandidate {
    let standard = match standard_distance(c.distance_m) {
        Some(standard) => standard,
        None => return c.clone(),
    };
    AnchorCandidate {
        source: c.source,
        date: c.date,
        distance_m: standard,
        time_sec: c.time_sec * standard / c.distance_m,
        activity_id: c.activity_id.clone(),
    }
}

pub fn anchor_vdot(c: &AnchorCandidate) -> f64 {
    let n = normalise(c);
    vdot::vdot(n.distance_m, n.time_sec)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::run_activity::ActivityInterval;
    use chrono::NaiveDate;
    use std::collections::HashSet;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).unwrap()
    }

    #[allow(clippy::too_many_arguments)]
    fn activity(
        id: &str,
        date: NaiveDate,
        r#type: Option<&str>,
        distance_m: Option<f64>,
        moving: Option<i32>,
        elapsed: Option<i32>,
        race: bool,
        name: Option<&str>,
        heart: Option<f64>,
        intervals: Vec<ActivityInterval>,
    ) -> RunActivity {
        RunActivity {
            id: id.to_string(),
            start_date_local: date.and_hms_opt(7, 0, 0).unwrap(),
            r#type: r#type.map(str::to_string),
            distance_m,
            moving_time_sec: moving,
            elapsed_time_sec: elapsed,
            race,
            paired_event_id: None,
            intervals,
            name: name.map(str::to_string),
            average_heartrate: heart,
            icu_training_load: None,
        }
    }

    #[test]
    fn candidates_window_and_order() {
        let today = d(2026, 11, 20);
        let activities = vec![
            activity(
                "a1",
                d(2026, 11, 19),
                Some("Run"),
                Some(5000.0),
                Some(1500),
                Some(1500),
                true,
                None,
                None,
                vec![],
            ),
            activity(
                "a2",
                d(2026, 5, 1),
                Some("Run"),
                Some(5000.0),
                Some(1500),
                Some(1500),
                true,
                None,
                None,
                vec![],
            ), // outside 26w
            activity(
                "a3",
                d(2026, 11, 10),
                Some("Ride"),
                Some(20000.0),
                Some(3000),
                Some(3000),
                true,
                None,
                None,
                vec![],
            ), // not running
        ];
        let manual = vec![ManualRaceResult {
            date: d(2026, 10, 1),
            distance_m: 10000.0,
            time_sec: 3000.0,
        }];
        let result = candidates(&activities, &HashSet::new(), &manual, today);
        // Newest first; the May race is outside the window; the ride is not running.
        assert_eq!(result.len(), 2);
        assert_eq!(result[0].activity_id.as_deref(), Some("a1"));
        assert_eq!(result[1].activity_id, None); // the manual result
        assert_eq!(result[1].source, AnchorSource::Manual);
    }

    #[test]
    fn strip_recoveries_removes_standing_time() {
        let intervals = vec![
            ActivityInterval {
                r#type: "WORK".to_string(),
                elapsed_time_sec: 1200,
                distance_m: 4000.0,
            },
            ActivityInterval {
                r#type: "RECOVERY".to_string(),
                elapsed_time_sec: 300,
                distance_m: 1000.0,
            },
        ];
        let run = activity(
            "a1",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1200),
            Some(1500),
            true,
            None,
            None,
            intervals,
        );
        let c = strip_recoveries(&run).unwrap();
        assert_eq!(c.distance_m, 4000.0);
        assert_eq!(c.time_sec, 1200.0);
        assert_eq!(c.source, AnchorSource::Race);
        // All recoveries: no rest inside the effort, the whole activity is the effort.
        let all_recovery = activity(
            "a2",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1200),
            Some(1500),
            false,
            None,
            None,
            vec![ActivityInterval {
                r#type: "RECOVERY".to_string(),
                elapsed_time_sec: 300,
                distance_m: 1000.0,
            }],
        );
        let c2 = strip_recoveries(&all_recovery).unwrap();
        assert_eq!(c2.distance_m, 5000.0);
        assert_eq!(c2.time_sec, 1500.0);
        assert_eq!(c2.source, AnchorSource::HardEffort);
        // Missing distance or elapsed: None.
        let no_elapsed = activity(
            "a3",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1200),
            None,
            false,
            None,
            None,
            vec![],
        );
        assert!(strip_recoveries(&no_elapsed).is_none());
    }

    #[test]
    fn likely_effort_name_hints() {
        let ids = HashSet::new();
        let race = activity(
            "a1",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1500),
            Some(1500),
            true,
            None,
            None,
            vec![],
        );
        assert!(likely_effort(&race, &ids, None, None));
        let tempo = activity(
            "a2",
            d(2026, 11, 19),
            Some("Run"),
            Some(8000.0),
            Some(2400),
            Some(2400),
            false,
            Some("Tempo run"),
            None,
            vec![],
        );
        assert!(likely_effort(&tempo, &ids, None, None));
        let easy = activity(
            "a3",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1800),
            Some(1800),
            false,
            Some("Easy run"),
            None,
            vec![],
        );
        assert!(!likely_effort(&easy, &ids, None, None));
        // An easy name does not override a numeric cue: a fast pace with an easy name is still an effort.
        let fast_easy = activity(
            "a4",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1200),
            Some(1200),
            false,
            Some("Easy 5K"),
            None,
            vec![],
        );
        let anchor = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2026, 10, 1),
            distance_m: 10000.0,
            time_sec: 3000.0,
            activity_id: None,
        };
        // M band slow edge at the anchor's VDOT: the 4:00/km-ish pace of a 20:00 5K is at or faster than it.
        assert!(likely_effort(&fast_easy, &ids, Some(&anchor), None));
        // Heart rate cue.
        let hr_run = activity(
            "a5",
            d(2026, 11, 19),
            Some("Run"),
            Some(5000.0),
            Some(1800),
            Some(1800),
            false,
            None,
            Some(175.0),
            vec![],
        );
        assert!(likely_effort(&hr_run, &ids, None, Some(170.0)));
        assert!(!likely_effort(&hr_run, &ids, None, None));
        // Workout hints: "6x800", "hill sprints", "Hills".
        for name in [
            "6x800 intervals",
            "hill sprints",
            "Hills",
            "parkrun",
            "5k time trial",
        ] {
            let run = activity(
                "a6",
                d(2026, 11, 19),
                Some("Run"),
                Some(5000.0),
                Some(1500),
                Some(1500),
                false,
                Some(name),
                None,
                vec![],
            );
            assert!(likely_effort(&run, &ids, None, None), "name={name}");
        }
    }

    #[test]
    fn default_anchor_prefers_recent_and_faster() {
        let today = d(2026, 11, 20);
        let recent_slow = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2026, 11, 10),
            distance_m: 5000.0,
            time_sec: 1500.0,
            activity_id: Some("a1".into()),
        };
        // Both inside the 12-week recent window (from Aug 29): the faster one wins on VDOT.
        let older_fast = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2026, 9, 20),
            distance_m: 5000.0,
            time_sec: 1200.0,
            activity_id: Some("a2".into()),
        };
        let best = default_anchor(&[recent_slow.clone(), older_fast.clone()], today).unwrap();
        assert_eq!(best.activity_id.as_deref(), Some("a2"));
        // A faster race outside the recent window loses to a slower recent one (the recent window is searched first).
        let june_fast = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2026, 6, 1),
            distance_m: 5000.0,
            time_sec: 1200.0,
            activity_id: Some("a3".into()),
        };
        let best2 = default_anchor(&[recent_slow.clone(), june_fast.clone()], today).unwrap();
        assert_eq!(best2.activity_id.as_deref(), Some("a1"));
        // Outside the window: None.
        let stale = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2025, 1, 1),
            distance_m: 5000.0,
            time_sec: 1500.0,
            activity_id: None,
        };
        assert!(default_anchor(&[stale], today).is_none());
    }

    #[test]
    fn standard_distance_and_normalise() {
        assert_eq!(standard_distance(5000.0), Some(5000.0));
        assert_eq!(standard_distance(5100.0), Some(5000.0)); // within 5%
        assert_eq!(standard_distance(5400.0), None); // over 5%
        assert_eq!(standard_distance(1609.344), Some(1609.344));
        let c = AnchorCandidate {
            source: AnchorSource::Race,
            date: d(2026, 11, 1),
            distance_m: 5100.0,
            time_sec: 1530.0,
            activity_id: None,
        };
        let n = normalise(&c);
        assert_eq!(n.distance_m, 5000.0);
        assert!((n.time_sec - 1530.0 * 5000.0 / 5100.0).abs() < 1e-9);
        // anchor_vdot reads the normalised effort.
        let v = anchor_vdot(&c);
        let direct = vdot::vdot(5000.0, 1530.0 * 5000.0 / 5100.0);
        assert!((v - direct).abs() < 1e-9);
    }

    #[test]
    fn looks_easy_matches_kotlin() {
        let candidate = AnchorCandidate {
            source: AnchorSource::HardEffort,
            date: d(2026, 11, 10),
            distance_m: 5000.0,
            time_sec: 1800.0,
            activity_id: Some("a1".into()),
        };
        // The candidate's effort pace is 1800/(5000/1609.344) = 579.4 s/mi.
        // No easy pace: never easy.
        assert!(!looks_easy(&candidate, None, None));
        // A race or manual candidate is never "easy".
        let race = AnchorCandidate {
            source: AnchorSource::Race,
            ..candidate.clone()
        };
        assert!(!looks_easy(&race, Some(600.0), None));
        // Effort 579.4 >= easy 600 - 30 = 570: within 30 s/mi (slower than their easy running) -> easy.
        assert!(looks_easy(&candidate, Some(600.0), None));
        // Effort 579.4 < easy 650 - 30 = 620: the effort is well faster than their easy pace -> not easy.
        assert!(!looks_easy(&candidate, Some(650.0), None));
        // No activity id: never easy.
        let manual = AnchorCandidate {
            activity_id: None,
            ..candidate.clone()
        };
        assert!(!looks_easy(&manual, Some(620.0), None));
    }

    #[test]
    fn typical_easy_pace_median() {
        let today = d(2026, 11, 20);
        let ids = HashSet::new();
        let runs: Vec<RunActivity> = (0..3)
            .map(|i| {
                activity(
                    &format!("e{i}"),
                    d(2026, 11, 10 + i as u32),
                    Some("Run"),
                    Some(5000.0),
                    Some(1800),
                    Some(1800),
                    false,
                    None,
                    None,
                    vec![],
                )
            })
            .collect();
        // 1800 s over 5000 m = 579.4 s/mi each; median of 3.
        let pace = typical_easy_pace(&runs, &ids, today, None).unwrap();
        assert!((pace - 1800.0 / (5000.0 / 1609.344)).abs() < 1e-9);
        // Fewer than 3: None.
        assert!(typical_easy_pace(&runs[..2], &ids, today, None).is_none());
    }

    #[test]
    fn easy_run_estimate_is_a_5k_dated_today() {
        let today = d(2026, 11, 20);
        let ids = HashSet::new();
        let runs: Vec<RunActivity> = (0..3)
            .map(|i| {
                activity(
                    &format!("e{i}"),
                    d(2026, 11, 10 + i as u32),
                    Some("Run"),
                    Some(5000.0),
                    Some(1800),
                    Some(1800),
                    false,
                    None,
                    None,
                    vec![],
                )
            })
            .collect();
        let estimate = easy_run_estimate(&runs, &ids, today, None).unwrap();
        assert_eq!(estimate.source, AnchorSource::EasyRuns);
        assert_eq!(estimate.date, today);
        assert_eq!(estimate.distance_m, 5000.0);
        assert!(estimate.time_sec > 0.0);
    }
}
