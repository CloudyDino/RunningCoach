//! One training method's caps and bands — TrainingMethod.kt.
//!
//! Kotlin's `TrainingMethod` interface has exactly two implementations (`DanielsMethod`, `SinglesMethod`); in Rust
//! they are the variants of one closed enum, so a method is a value, not a trait object.

use crate::num::KotlinSum;
use std::collections::HashMap;

use crate::constants::{
    FIFTEEN_K_M, FIVE_K_M, HALF_MARATHON_M, METERS_PER_MILE, SECONDS_PER_HOUR, SECONDS_PER_MINUTE,
};
use crate::num::kotlin_round;
use crate::taper_shape::{RaceWeekShape, Sharpener, TaperShape};
use crate::vdot::{self, VdotError, ZonePoint};
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_model::{PaceBand, TitleStyle, VolumeUnit, Zone};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum MethodId {
    Daniels,
    Singles,
}

/// The pace bands a method derives from one VDOT; a band the method never prescribes is None. Generator, rules
/// engine and verifier all read bands from here so a plan's paces have one source.
#[derive(Debug, Clone, PartialEq)]
pub struct MethodBands {
    pub e: PaceBand,
    pub m: Option<PaceBand>,
    pub t: Option<PaceBand>,
    pub i: Option<PaceBand>,
    pub r: Option<PaceBand>,
    pub sub_t3: Option<PaceBand>,
    pub sub_t6: Option<PaceBand>,
    pub sub_t10: Option<PaceBand>,
    pub rest: PaceBand,
}

impl MethodBands {
    /// Every band this method prescribes, in order, duplicates collapsed (Kotlin's `setOfNotNull`).
    pub fn all(&self) -> Vec<PaceBand> {
        let mut out: Vec<PaceBand> = Vec::new();
        for band in [
            Some(self.e),
            self.m,
            self.t,
            self.i,
            self.r,
            self.sub_t3,
            self.sub_t6,
            self.sub_t10,
            Some(self.rest),
        ]
        .into_iter()
        .flatten()
        {
            if !out.contains(&band) {
                out.push(band);
            }
        }
        out
    }

    /// Each prescribed training band with its zone, in order E, M, T, I, R, then the 3, 6 and 10 minute sub-T
    /// bands, so SUB_T appears once per sub-T band; the recovery band is left out.
    pub fn by_zone(&self) -> Vec<(Zone, PaceBand)> {
        let mut out = Vec::new();
        for (zone, band) in [
            (Zone::E, Some(self.e)),
            (Zone::M, self.m),
            (Zone::T, self.t),
            (Zone::I, self.i),
            (Zone::R, self.r),
            (Zone::SubT, self.sub_t3),
            (Zone::SubT, self.sub_t6),
            (Zone::SubT, self.sub_t10),
        ] {
            if let Some(band) = band {
                out.push((zone, band));
            }
        }
        out
    }
}

// Shared by both methods (`R/AGENTS.md` §6 rules 2 and 3): 35% long run with two exceptions, 30 min at threshold.
const LONG_RUN_MAX_SHARE: f64 = 0.35;
const LONG_RUN_EXCEPTION_ALLOWANCE: i32 = 2;
const THRESHOLD_MAX_MINUTES: i32 = 30;

// The race-taper windows (`R/AGENTS.md` §6 rule 5; `R/docs/BOOK_FINDINGS.md` §5.7's ~5-day taper): no long run in
// the 6 days before the race for either method.
const LONG_RUN_MIN_DAYS_BEFORE_RACE: i64 = 6;

/// Share of the predicted race pace a race band spans either side of it.
const RACE_PACE_SPREAD: f64 = 0.01;

/// One training method's caps and bands: the single definition the generator, rules engine and verifier read, so a
/// cap is never restated elsewhere.
#[derive(Debug, Clone, PartialEq)]
pub enum TrainingMethod {
    Daniels(DanielsMethod),
    Singles(SinglesMethod),
}

impl TrainingMethod {
    pub fn id(&self) -> MethodId {
        match self {
            TrainingMethod::Daniels(_) => MethodId::Daniels,
            TrainingMethod::Singles(_) => MethodId::Singles,
        }
    }

    pub fn volume_unit(&self) -> VolumeUnit {
        match self {
            TrainingMethod::Daniels(_) => VolumeUnit::DistanceM,
            TrainingMethod::Singles(_) => VolumeUnit::TimeSec,
        }
    }

    pub fn title_style(&self) -> TitleStyle {
        match self {
            TrainingMethod::Daniels(_) => TitleStyle::Distance,
            TrainingMethod::Singles(_) => TitleStyle::Minutes,
        }
    }

    /// The book this method's rules come from.
    pub fn citation(&self) -> &'static str {
        match self {
            TrainingMethod::Daniels(_) => "Daniels' Running Formula",
            TrainingMethod::Singles(_) => "Copeland, The Norwegian Singles Method",
        }
    }

    /// Largest long-run share of its week's volume.
    pub fn long_run_max_share(&self) -> f64 {
        match self {
            TrainingMethod::Daniels(m) => m.long_run_max_share,
            TrainingMethod::Singles(m) => m.long_run_max_share,
        }
    }

    /// Non-consecutive weeks allowed above `long_run_max_share`.
    pub fn long_run_exception_allowance(&self) -> i32 {
        match self {
            TrainingMethod::Daniels(m) => m.long_run_exception_allowance,
            TrainingMethod::Singles(m) => m.long_run_exception_allowance,
        }
    }

    /// Whether a week of `runs` runs is held to `long_run_max_share`: fewer runs cannot all stay under it.
    pub fn long_run_share_binds(&self, runs: i32) -> bool {
        runs as f64 * self.long_run_max_share() >= 1.0
    }

    /// Whether a run of `run` keeps the long-run share of its week, `week_runs` being every workout's volume in
    /// that week, the run's own included, `capped_runs` of them held to a limited day's or a return window's cap:
    /// at most `long_run_max_share` of the week, or, in a week of too few uncapped runs to be held to the share,
    /// no longer than another of its runs, as the generator splits a week of too few runs evenly. A capped run
    /// counts as a run fewer, so a 3-run week with one capped run is judged as a 2-run week (not an exception).
    pub fn long_run_passes_share(&self, run: f64, week_runs: &[f64], capped_runs: i32) -> bool {
        let total: f64 = week_runs.iter().kotlin_sum();
        run <= self.long_run_max_share() * total + VOLUME_EPSILON
            || (!self.long_run_share_binds(week_runs.len() as i32 - capped_runs)
                && week_runs
                    .iter()
                    .filter(|v| **v >= run - VOLUME_EPSILON)
                    .count()
                    > 1)
    }

    /// Per-session zone volume cap as a share of the week's volume, by zone.
    pub fn session_zone_caps(&self) -> &HashMap<Zone, f64> {
        match self {
            TrainingMethod::Daniels(m) => &m.session_zone_caps,
            TrainingMethod::Singles(m) => &m.session_zone_caps,
        }
    }

    /// The zone whose time per session `threshold_max_sec_per_session` caps.
    pub fn threshold_zone(&self) -> Zone {
        match self {
            TrainingMethod::Daniels(_) => Zone::T,
            TrainingMethod::Singles(_) => Zone::SubT,
        }
    }

    pub fn threshold_max_sec_per_session(&self) -> i32 {
        match self {
            TrainingMethod::Daniels(m) => m.threshold_max_sec_per_session,
            TrainingMethod::Singles(m) => m.threshold_max_sec_per_session,
        }
    }

    pub fn max_quality_sessions_per_week(&self, runs_per_week: i32) -> i32 {
        match self {
            TrainingMethod::Daniels(_) => 1,
            TrainingMethod::Singles(_) => {
                if runs_per_week <= TWO_SESSION_MAX_RUNS {
                    2
                } else {
                    3
                }
            }
        }
    }

    /// How much an injury shortens the long run, in `volume_unit`.
    pub fn injury_long_run_cut(&self) -> f64 {
        match self {
            TrainingMethod::Daniels(m) => m.injury_long_run_cut,
            TrainingMethod::Singles(m) => m.injury_long_run_cut,
        }
    }

    /// Shortest easy run, in `volume_unit`.
    pub fn easy_run_minimum(&self) -> f64 {
        match self {
            TrainingMethod::Daniels(m) => m.easy_run_minimum,
            TrainingMethod::Singles(m) => m.easy_run_minimum,
        }
    }

    /// A long run fewer days than this before the race becomes a shakeout, unless race week keeps it
    /// (`HardDays.longRunWindow`).
    pub fn long_run_min_days_before_race(&self) -> i64 {
        LONG_RUN_MIN_DAYS_BEFORE_RACE
    }

    /// A quality session fewer days than this before the race becomes a shakeout.
    pub fn quality_min_days_before_race(&self) -> i64 {
        match self {
            TrainingMethod::Daniels(_) => 4,
            TrainingMethod::Singles(_) => 2,
        }
    }

    /// The down-week interval N the plan builder offers first (SPEC AC 84), or None for Off (AC 87).
    pub fn default_down_week_every(&self) -> Option<i32> {
        // Neither method schedules periodic down weeks.
        None
    }

    /// The taper of a race plan to a `race_distance_m` race tapering from a peak week of `weekly_volume`, in
    /// `volume_unit` (docs/DOMAIN.md "Taper by race distance").
    pub fn taper_shape(&self, race_distance_m: f64, weekly_volume: f64) -> TaperShape {
        match self {
            TrainingMethod::Daniels(m) => m.taper_shape(race_distance_m, weekly_volume),
            TrainingMethod::Singles(m) => m.taper_shape(race_distance_m, weekly_volume),
        }
    }

    /// What race week runs before a `race_distance_m` race (`TaperShape.raceWeek`), whatever the load the taper
    /// weeks follow.
    pub fn race_week(&self, race_distance_m: f64) -> RaceWeekShape {
        match self {
            TrainingMethod::Daniels(m) => m.race_week(race_distance_m),
            TrainingMethod::Singles(m) => m.race_week(race_distance_m),
        }
    }

    /// Whether `taper_shape` for a `race_distance_m` race follows the weekly volume, so a plan sizes it from the
    /// peak it builds (`PlanSpec.taper`).
    pub fn taper_follows_load(&self, race_distance_m: f64) -> bool {
        match self {
            TrainingMethod::Daniels(_) => false,
            TrainingMethod::Singles(m) => m.taper_follows_load(race_distance_m),
        }
    }

    /// The pace bands one VDOT implies under this method.
    pub fn bands(&self, vdot: f64) -> Result<MethodBands, VdotError> {
        match self {
            TrainingMethod::Daniels(m) => m.bands(vdot),
            TrainingMethod::Singles(m) => m.bands(vdot),
        }
    }

    /// The VDOT a plan's own `paces` (sec/mi by zone) imply under this method, None when they label no band it reads.
    pub fn vdot_from_paces(&self, paces: &HashMap<Zone, PaceBand>) -> Option<f64> {
        match self {
            TrainingMethod::Daniels(m) => m.vdot_from_paces(paces),
            TrainingMethod::Singles(m) => m.vdot_from_paces(paces),
        }
    }

    /// Race distances other than the goal race whose predicted pace sets a band, so the anchor must resolve over
    /// each.
    pub fn band_race_distances_m(&self) -> Vec<f64> {
        match self {
            TrainingMethod::Daniels(_) => Vec::new(),
            TrainingMethod::Singles(_) => vec![FIFTEEN_K_M, HALF_MARATHON_M, SUB_T10_RACE_M],
        }
    }

    /// The race step's band: the race pace `vdot` predicts over `race_distance_m`, `RACE_PACE_SPREAD` either side,
    /// so its midpoint is the predicted pace. A race is run at race pace, not at the nearest training band.
    pub fn race_band(&self, vdot: f64, race_distance_m: f64) -> Result<PaceBand, VdotError> {
        let pace = vdot::race_pace_sec_per_mi(vdot, race_distance_m)?;
        Ok(PaceBand::new(
            pace * (1.0 - RACE_PACE_SPREAD),
            pace * (1.0 + RACE_PACE_SPREAD),
        ))
    }
}

/// Daniels' Running Formula, distance-based: per-session T/I/R caps and one quality day a week.
#[derive(Debug, Clone, PartialEq)]
pub struct DanielsMethod {
    pub long_run_max_share: f64,
    pub long_run_exception_allowance: i32,
    pub session_zone_caps: HashMap<Zone, f64>,
    pub threshold_max_sec_per_session: i32,
    pub injury_long_run_cut: f64,
    pub easy_run_minimum: f64,
}

impl Default for DanielsMethod {
    fn default() -> Self {
        let mut session_zone_caps = HashMap::new();
        session_zone_caps.insert(Zone::T, 0.10);
        session_zone_caps.insert(Zone::I, 0.08);
        session_zone_caps.insert(Zone::R, 0.05);
        DanielsMethod {
            long_run_max_share: LONG_RUN_MAX_SHARE,
            long_run_exception_allowance: LONG_RUN_EXCEPTION_ALLOWANCE,
            session_zone_caps,
            threshold_max_sec_per_session: THRESHOLD_MAX_MINUTES * SECONDS_PER_MINUTE,
            injury_long_run_cut: 2.0 * METERS_PER_MILE,
            easy_run_minimum: METERS_PER_MILE,
        }
    }
}

// Faster Road Racing Table 6.1's second week before a 15K or half: 30-40% less; the smaller cut keeps the most
// fitness.
const HALF_TAPER_SHARE: f64 = 0.7;

// SPEC AC 55's marathon taper weeks F-2 and F-1, an app default gentler than Advanced Marathoning ch. 6, which
// cuts 20-30%, then 40%, then 60% in race week.
const MARATHON_TAPER_SHARES: [f64; 2] = [0.88, 0.76];

// SPEC AC 55: race week's easy running is half the peak (Faster Road Racing Table 6.1: 40-60% less in race week).
const DANIELS_RACE_WEEK_SHARE: f64 = 0.5;

impl DanielsMethod {
    // A 10K or shorter tapers in race week alone, which keeps one T session about 4 days out and easy days before
    // the race (Daniels' Running Formula ch. 13, phase IV race weeks); a 15K or half over the week before race week
    // and race week (Pfitzinger, Faster Road Racing ch. 6, Table 6.1); a marathon over the two weeks before race
    // week and race week (Advanced Marathoning ch. 6, at the app's gentler shares).
    fn taper_shape(&self, race_distance_m: f64, _weekly_volume: f64) -> TaperShape {
        let weeks = if race_distance_m < FIFTEEN_K_M {
            Vec::new()
        } else if race_distance_m <= HALF_MARATHON_M {
            vec![HALF_TAPER_SHARE]
        } else {
            MARATHON_TAPER_SHARES.to_vec()
        };
        TaperShape::new(
            weeks,
            DANIELS_RACE_WEEK_SHARE,
            self.race_week(race_distance_m),
        )
    }

    fn race_week(&self, race_distance_m: f64) -> RaceWeekShape {
        if race_distance_m < FIFTEEN_K_M {
            RaceWeekShape {
                sessions: Some(1),
                ..RaceWeekShape::EASY
            }
        } else {
            RaceWeekShape::EASY
        }
    }

    fn bands(&self, vdot: f64) -> Result<MethodBands, VdotError> {
        let z = vdot::zones(vdot);
        Ok(MethodBands {
            e: z.e,
            m: Some(z.m),
            t: Some(z.t),
            i: Some(z.i),
            r: Some(z.r),
            sub_t3: None,
            sub_t6: None,
            sub_t10: None,
            rest: z.rest,
        })
    }

    // The T band's middle, else the I band's.
    fn vdot_from_paces(&self, paces: &HashMap<Zone, PaceBand>) -> Option<f64> {
        paces
            .get(&Zone::T)
            .map(|band| vdot::from_pace(band.mid_sec_per_mi(), ZonePoint::T))
            .or_else(|| {
                paces
                    .get(&Zone::I)
                    .map(|band| vdot::from_pace(band.mid_sec_per_mi(), ZonePoint::I))
            })
    }
}

/// Copeland's Norwegian Singles, time-based: sub-threshold reps instead of T/I/R, so no per-zone caps. Sub-T bands
/// span a VDOT race pace to 2% slower (SPEC "Singles pace source"); easy and rest are Daniels'.
#[derive(Debug, Clone, PartialEq)]
pub struct SinglesMethod {
    pub long_run_max_share: f64,
    pub long_run_exception_allowance: i32,
    pub session_zone_caps: HashMap<Zone, f64>,
    pub threshold_max_sec_per_session: i32,
    pub injury_long_run_cut: f64,
    pub easy_run_minimum: f64,
}

impl Default for SinglesMethod {
    fn default() -> Self {
        SinglesMethod {
            long_run_max_share: LONG_RUN_MAX_SHARE,
            long_run_exception_allowance: LONG_RUN_EXCEPTION_ALLOWANCE,
            session_zone_caps: HashMap::new(),
            threshold_max_sec_per_session: THRESHOLD_MAX_MINUTES * SECONDS_PER_MINUTE,
            injury_long_run_cut: INJURY_LONG_RUN_CUT_SEC,
            easy_run_minimum: SINGLES_MINIMUM_RUN_SEC,
        }
    }
}

// Copeland: no run under 20 minutes.
const SINGLES_MINIMUM_RUN_SEC: f64 = 1200.0;

// SPEC "Rule 8 action amounts": an injury takes 20 minutes off the long run.
const INJURY_LONG_RUN_CUT_SEC: f64 = 1200.0;
const TWO_SESSION_MAX_RUNS: i32 = 5;

// The sharpener's reps (Tables 3.3, 3.5: 6-8 x 3 min; the fewest, in a taper; app default walk as the 3-minute
// sub-T reps'), 2-3 days before the race.
const SHARPENER_REPS: i32 = 6;
const SHARPENER_REP_SEC: i32 = 180;
const SHARPENER_WALK_SEC: i32 = 60;
const SHARPENER_DAYS: (i32, i32) = (2, 3);
const SUB_T_SLOW_FACTOR: f64 = 1.02;

// The 10-minute rep's race-pace equivalent.
const SUB_T10_RACE_M: f64 = 30000.0;

// An easy-only race week's running (a marathon's, or one around time away): 60% of the peak (SPEC AC 55; app
// default).
const SINGLES_RACE_WEEK_SHARE: f64 = 0.6;

// Copeland ch. 4: a 5K counts as one of the week's sub-T days, the rest of the week as normal, the long run kept
// as usual; app default: when its day is at least 2 days before the race, the day before staying clear as for a
// session.
const FIVE_K_LONG_RUN_DAYS_BEFORE: i32 = 2;

// A marathon's week before race week, cut at once as Copeland's sharp taper is (ch. 6; app default amount).
const MARATHON_TAPER_SHARE: f64 = 0.7;
const SHORT_TAPER_HOURS: f64 = 6.0;
const LONG_TAPER_HOURS: f64 = 10.0;
const SHORT_TAPER_DAYS: f64 = 7.0;
const LONG_TAPER_DAYS: f64 = 14.0;

impl SinglesMethod {
    // Copeland's tapers are short and sharp, as his training carries little fatigue to shed (ch. 5). A 5K is a
    // workout day: the race takes one sub-T day of an otherwise normal week (ch. 4). A 10K or half tapers in race
    // week alone, by Tables 3.3 and 3.5: a normal session early in the week, a sharpener 2-3 days out and only the
    // last easy runs cut. A marathon, sharp too (ch. 6), takes longer the higher the weekly hours it tapers from.
    fn taper_shape(&self, race_distance_m: f64, weekly_volume: f64) -> TaperShape {
        let weeks = if race_distance_m <= HALF_MARATHON_M {
            Vec::new()
        } else {
            vec![MARATHON_TAPER_SHARE; self.marathon_taper_weeks(weekly_volume)]
        };
        TaperShape::new(
            weeks,
            SINGLES_RACE_WEEK_SHARE,
            self.race_week(race_distance_m),
        )
    }

    fn race_week(&self, race_distance_m: f64) -> RaceWeekShape {
        if race_distance_m <= FIVE_K_M {
            // Table: a 5K week — sessions null, easyCuts empty, long run kept 2 days before.
            RaceWeekShape {
                sessions: None,
                sharpener: None,
                easy_cuts: Some(Vec::new()),
                long_run_days_before: Some(FIVE_K_LONG_RUN_DAYS_BEFORE),
            }
        } else if race_distance_m < FIFTEEN_K_M {
            // Table 3.3: a normal Tuesday workout; Thursday 6-8 x 3 min around half-marathon pace, the last 2 at
            // goal 10K pace; Friday and Saturday's easy runs 30% and 40% shorter.
            RaceWeekShape {
                sessions: Some(1),
                sharpener: Some(Sharpener {
                    reps: SHARPENER_REPS,
                    rep_sec: SHARPENER_REP_SEC,
                    walk_sec: SHARPENER_WALK_SEC,
                    rep_pace_distance_m: HALF_MARATHON_M,
                    goal_pace_reps: 2,
                    days_before: SHARPENER_DAYS.0..=SHARPENER_DAYS.1,
                }),
                easy_cuts: Some(vec![0.4, 0.3]),
                long_run_days_before: None,
            }
        } else if race_distance_m <= HALF_MARATHON_M {
            // Table 3.5: a Tuesday workout; Wednesday's easy run 20% shorter; Thursday 6-8 x 3 min around marathon
            // pace, the last 2-3 at goal half pace; Friday and Saturday's easy runs 40% shorter. The method has no
            // marathon-pace band, so the reps run at its slowest, the 10-minute reps' 30K pace, a little quicker
            // (app choice).
            RaceWeekShape {
                sessions: Some(1),
                sharpener: Some(Sharpener {
                    reps: SHARPENER_REPS,
                    rep_sec: SHARPENER_REP_SEC,
                    walk_sec: SHARPENER_WALK_SEC,
                    rep_pace_distance_m: SUB_T10_RACE_M,
                    goal_pace_reps: 2,
                    days_before: SHARPENER_DAYS.0..=SHARPENER_DAYS.1,
                }),
                easy_cuts: Some(vec![0.4, 0.4, 0.2]),
                long_run_days_before: None,
            }
        } else {
            RaceWeekShape::EASY
        }
    }

    fn taper_follows_load(&self, race_distance_m: f64) -> bool {
        race_distance_m > HALF_MARATHON_M
    }

    /// The taper weeks before race week of a marathon tapering from a peak week of `weekly_sec`: Copeland ch. 5,
    /// after Morton (1994) and Busso (2005), tapers about 7 days at `SHORT_TAPER_HOURS` a week or less and about
    /// 14 at `LONG_TAPER_HOURS` or more; the days between follow the hours linearly (app default). Race week holds
    /// the first 7 days, and the rest round to whole weeks before it.
    fn marathon_taper_weeks(&self, weekly_sec: f64) -> usize {
        let hours = weekly_sec / SECONDS_PER_HOUR as f64;
        let load =
            ((hours - SHORT_TAPER_HOURS) / (LONG_TAPER_HOURS - SHORT_TAPER_HOURS)).clamp(0.0, 1.0);
        let days = SHORT_TAPER_DAYS + load * (LONG_TAPER_DAYS - SHORT_TAPER_DAYS);
        kotlin_round((days - 7.0) / 7.0) as usize
    }

    fn bands(&self, vdot: f64) -> Result<MethodBands, VdotError> {
        let z = vdot::zones(vdot);
        Ok(MethodBands {
            e: z.e,
            m: None,
            t: None,
            i: None,
            r: None,
            sub_t3: Some(self.sub_t(vdot, FIFTEEN_K_M)?),
            sub_t6: Some(self.sub_t(vdot, HALF_MARATHON_M)?),
            sub_t10: Some(self.sub_t(vdot, SUB_T10_RACE_M)?),
            rest: z.rest,
        })
    }

    // Singles easy is Daniels' easy, so the easy band's fast edge gives the VDOT.
    fn vdot_from_paces(&self, paces: &HashMap<Zone, PaceBand>) -> Option<f64> {
        paces
            .get(&Zone::E)
            .map(|band| vdot::from_pace(band.fast_sec_per_mi, ZonePoint::EFast))
    }

    fn sub_t(&self, vdot: f64, race_distance_m: f64) -> Result<PaceBand, VdotError> {
        let pace = vdot::race_pace_sec_per_mi(vdot, race_distance_m)?;
        Ok(PaceBand::new(pace, pace * SUB_T_SLOW_FACTOR))
    }
}

pub fn method_for(id: MethodId) -> TrainingMethod {
    match id {
        MethodId::Daniels => TrainingMethod::Daniels(DanielsMethod::default()),
        MethodId::Singles => TrainingMethod::Singles(SinglesMethod::default()),
    }
}

/// The method a plan's own `paces` (sec/mi by zone) imply: Singles for sub-T work without T, else Daniels.
pub fn method_implied_by(paces: &HashMap<Zone, PaceBand>) -> TrainingMethod {
    if paces.contains_key(&Zone::SubT) && !paces.contains_key(&Zone::T) {
        TrainingMethod::Singles(SinglesMethod::default())
    } else {
        TrainingMethod::Daniels(DanielsMethod::default())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn daniels_defaults_match_kotlin() {
        let m = TrainingMethod::Daniels(DanielsMethod::default());
        assert_eq!(m.id(), MethodId::Daniels);
        assert_eq!(m.volume_unit(), VolumeUnit::DistanceM);
        assert_eq!(m.title_style(), TitleStyle::Distance);
        assert_eq!(m.citation(), "Daniels' Running Formula");
        assert_eq!(m.long_run_max_share(), 0.35);
        assert_eq!(m.long_run_exception_allowance(), 2);
        assert_eq!(m.threshold_max_sec_per_session(), 1800);
        assert_eq!(m.threshold_zone(), Zone::T);
        assert_eq!(m.injury_long_run_cut(), 2.0 * 1609.344);
        assert_eq!(m.easy_run_minimum(), 1609.344);
        assert_eq!(m.long_run_min_days_before_race(), 6);
        assert_eq!(m.quality_min_days_before_race(), 4);
        assert_eq!(m.default_down_week_every(), None);
        assert_eq!(m.max_quality_sessions_per_week(4), 1);
        assert_eq!(m.max_quality_sessions_per_week(6), 1);
        let caps = m.session_zone_caps();
        assert_eq!(caps.get(&Zone::T), Some(&0.10));
        assert_eq!(caps.get(&Zone::I), Some(&0.08));
        assert_eq!(caps.get(&Zone::R), Some(&0.05));
        assert_eq!(caps.len(), 3);
    }

    #[test]
    fn singles_defaults_match_kotlin() {
        let m = TrainingMethod::Singles(SinglesMethod::default());
        assert_eq!(m.id(), MethodId::Singles);
        assert_eq!(m.volume_unit(), VolumeUnit::TimeSec);
        assert_eq!(m.title_style(), TitleStyle::Minutes);
        assert_eq!(m.citation(), "Copeland, The Norwegian Singles Method");
        assert_eq!(m.long_run_max_share(), 0.35);
        assert_eq!(m.threshold_max_sec_per_session(), 1800);
        assert_eq!(m.threshold_zone(), Zone::SubT);
        assert_eq!(m.injury_long_run_cut(), 1200.0);
        assert_eq!(m.easy_run_minimum(), 1200.0);
        assert_eq!(m.long_run_min_days_before_race(), 6);
        assert_eq!(m.quality_min_days_before_race(), 2);
        assert_eq!(m.max_quality_sessions_per_week(5), 2);
        assert_eq!(m.max_quality_sessions_per_week(6), 3);
        assert!(m.session_zone_caps().is_empty());
        assert_eq!(m.band_race_distances_m(), vec![15000.0, 21097.5, 30000.0]);
    }

    #[test]
    fn long_run_share_binds_and_passes() {
        let m = TrainingMethod::Daniels(DanielsMethod::default());
        // 3 runs * 0.35 = 1.05 >= 1.0: binds. 2 runs * 0.35 = 0.7: does not.
        assert!(m.long_run_share_binds(3));
        assert!(!m.long_run_share_binds(2));
        // A 10 mi run in a 30 mi week: 10 <= 0.35*30 = 10.5.
        assert!(m.long_run_passes_share(10.0, &[10.0, 10.0, 10.0], 0));
        assert!(!m.long_run_passes_share(11.0, &[11.0, 10.0, 9.0], 0));
        // A 2-run week (uncapped) with no run at least as long: the share does not bind, but count > 1 fails.
        assert!(!m.long_run_passes_share(10.0, &[10.0, 5.0], 0));
        // Two runs at least as long as the run: it passes even when the share does not bind.
        assert!(m.long_run_passes_share(5.0, &[5.0, 5.0, 10.0], 0));
    }

    #[test]
    fn daniels_taper_shapes_match_kotlin() {
        let m = TrainingMethod::Daniels(DanielsMethod::default());
        // 10K: tapers in race week alone.
        let ten_k = m.taper_shape(10000.0, 30.0);
        assert_eq!(ten_k.weeks(), 0);
        assert_eq!(ten_k.race_week_share, 0.5);
        assert_eq!(ten_k.race_week.sessions, Some(1));
        // Half: one taper week at 0.7.
        let half = m.taper_shape(21097.5, 30.0);
        assert_eq!(half.weeks(), 1);
        assert_eq!(half.week_shares, vec![0.7]);
        assert_eq!(half.race_week.sessions, Some(0));
        // Marathon: two taper weeks.
        let marathon = m.taper_shape(42195.0, 30.0);
        assert_eq!(marathon.week_shares, vec![0.88, 0.76]);
        assert_eq!(marathon.race_week_share, 0.5);
    }

    #[test]
    fn singles_taper_shapes_match_kotlin() {
        let m = TrainingMethod::Singles(SinglesMethod::default());
        // 5K: race week alone, sessions null, easyCuts empty, long run 2 days before.
        let five_k = m.taper_shape(5000.0, 30000.0);
        assert_eq!(five_k.weeks(), 0);
        assert_eq!(five_k.race_week_share, 0.6);
        assert_eq!(five_k.race_week.sessions, None);
        assert_eq!(five_k.race_week.easy_cuts, Some(Vec::new()));
        assert_eq!(five_k.race_week.long_run_days_before, Some(2));
        // 10K: sharpener at half pace, cuts [0.4, 0.3].
        let ten_k = m.taper_shape(10000.0, 30000.0);
        assert_eq!(ten_k.weeks(), 0);
        let sharpener = ten_k.race_week.sharpener.as_ref().unwrap();
        assert_eq!(sharpener.reps, 6);
        assert_eq!(sharpener.rep_sec, 180);
        assert_eq!(sharpener.walk_sec, 60);
        assert_eq!(sharpener.rep_pace_distance_m, 21097.5);
        assert_eq!(sharpener.goal_pace_reps, 2);
        assert_eq!(sharpener.days_before, 2..=3);
        assert_eq!(ten_k.race_week.easy_cuts, Some(vec![0.4, 0.3]));
        // Half: sharpener at 30K pace, cuts [0.4, 0.4, 0.2].
        let half = m.taper_shape(21097.5, 30000.0);
        assert_eq!(
            half.race_week
                .sharpener
                .as_ref()
                .unwrap()
                .rep_pace_distance_m,
            30000.0
        );
        assert_eq!(half.race_week.easy_cuts, Some(vec![0.4, 0.4, 0.2]));
        // Marathon: taper weeks scale with load.
        let light = m.taper_shape(42195.0, 6.0 * 3600.0); // 6 h -> load 0 -> 7 days -> 0 weeks
        assert_eq!(light.weeks(), 0);
        let heavy = m.taper_shape(42195.0, 10.0 * 3600.0); // 10 h -> load 1 -> 14 days -> 1 week
        assert_eq!(heavy.weeks(), 1);
        assert_eq!(heavy.week_shares, vec![0.7]);
        assert!(m.taper_follows_load(42195.0));
        assert!(!m.taper_follows_load(21097.5));
    }

    #[test]
    fn bands_match_kotlin() {
        let daniels = TrainingMethod::Daniels(DanielsMethod::default());
        let db = daniels.bands(33.0).unwrap();
        assert!(db.m.is_some());
        assert!(db.t.is_some());
        assert!(db.sub_t3.is_none());
        assert_eq!(db.by_zone().len(), 5); // E, M, T, I, R
        let singles = TrainingMethod::Singles(SinglesMethod::default());
        let sb = singles.bands(33.0).unwrap();
        assert!(sb.m.is_none());
        assert!(sb.sub_t3.is_some());
        assert!(sb.sub_t6.is_some());
        assert!(sb.sub_t10.is_some());
        assert_eq!(sb.by_zone().len(), 4); // E + 3 sub-T
                                           // Sub-T spans race pace to 2% slower.
        let sub_t3 = sb.sub_t3.unwrap();
        assert!((sub_t3.slow_sec_per_mi / sub_t3.fast_sec_per_mi - 1.02).abs() < 1e-9);
    }

    #[test]
    fn vdot_from_paces_matches_kotlin() {
        let z = vdot::zones(33.0);
        let mut paces = HashMap::new();
        paces.insert(Zone::T, z.t);
        let daniels = TrainingMethod::Daniels(DanielsMethod::default());
        let from_t = daniels.vdot_from_paces(&paces).unwrap();
        assert!((from_t - 33.0).abs() < 0.01, "from_t={from_t}");
        // I band only.
        paces.remove(&Zone::T);
        paces.insert(Zone::I, z.i);
        let from_i = daniels.vdot_from_paces(&paces).unwrap();
        assert!((from_i - 33.0).abs() < 0.01, "from_i={from_i}");
        // Neither: None.
        paces.remove(&Zone::I);
        assert!(daniels.vdot_from_paces(&paces).is_none());
        // Singles reads the E band's fast edge.
        let singles = TrainingMethod::Singles(SinglesMethod::default());
        let mut easy_paces = HashMap::new();
        easy_paces.insert(Zone::E, z.e);
        let from_e = singles.vdot_from_paces(&easy_paces).unwrap();
        assert!((from_e - 33.0).abs() < 0.01, "from_e={from_e}");
    }

    #[test]
    fn method_for_and_implied_by() {
        assert_eq!(method_for(MethodId::Daniels).id(), MethodId::Daniels);
        assert_eq!(method_for(MethodId::Singles).id(), MethodId::Singles);
        let mut paces = HashMap::new();
        paces.insert(Zone::SubT, PaceBand::new(540.0, 550.0));
        assert_eq!(method_implied_by(&paces).id(), MethodId::Singles);
        paces.insert(Zone::T, PaceBand::new(540.0, 546.0));
        assert_eq!(method_implied_by(&paces).id(), MethodId::Daniels);
        assert_eq!(method_implied_by(&HashMap::new()).id(), MethodId::Daniels);
    }

    #[test]
    fn race_band_spreads_one_percent() {
        let m = TrainingMethod::Daniels(DanielsMethod::default());
        let band = m.race_band(33.0, 10000.0).unwrap();
        let mid = band.mid_sec_per_mi();
        let predicted = vdot::race_pace_sec_per_mi(33.0, 10000.0).unwrap();
        assert!((mid - predicted).abs() < 1e-9);
        // slow/fast = 1.01/0.99.
        assert!((band.slow_sec_per_mi / band.fast_sec_per_mi - 1.01 / 0.99).abs() < 1e-9);
    }
}
