//! How a run on a held day is kept and what a week's run days look like around time away and limited days,
//! ported from `HeldDays.kt`.

use std::cell::RefCell;
use std::collections::{BTreeMap, BTreeSet};
use std::rc::Rc;

use chrono::{Datelike, NaiveDate};

use crate::availability::{Availability, DayAvailability};
use crate::graded_return::{self, ReturnWindow};
use crate::plan_generator::{DayNum, Schedule};
use crate::plan_spec::PlanSpec;
use crate::progression_rule;
use crate::workout_model::VolumeUnit;

/// How a run on a held day is kept (SPEC AC 32–37, 50–52, 58): one easy run of at most `cap_units` whole units
/// (None: no cap), carrying the method's extra only when `extra`. `dated` when a dated span or return window holds
/// the day, not only its limited weekday (AC 233).
#[derive(Debug, Clone, PartialEq)]
pub struct Hold {
    pub cap_units: Option<i32>,
    pub extra: bool,
    pub dated: bool,
}

/// A week's run days around time away and limited days: the `away` ones; those `skip`ped, away or capped under the
/// method minimum (AC 52); each other held day's cap in whole units (`caps`); those whose run carries no extra
/// (`plain`); and every day that may take no long run or session (`blocked`, AC 41, 42, 50). `dated` when an away
/// day or a `Hold.dated` day is among them.
#[derive(Debug, Clone, PartialEq)]
pub struct Held {
    pub away: BTreeSet<DayNum>,
    pub skip: BTreeSet<DayNum>,
    pub caps: BTreeMap<DayNum, i32>,
    pub plain: BTreeSet<DayNum>,
    pub blocked: BTreeSet<DayNum>,
    pub dated: bool,
}

impl Held {
    /// A week no time away or limited day touches.
    pub const NONE: Held = Held {
        away: BTreeSet::new(),
        skip: BTreeSet::new(),
        caps: BTreeMap::new(),
        plain: BTreeSet::new(),
        blocked: BTreeSet::new(),
        dated: false,
    };
}

/// Which of `spec`'s days its time away, limited days, limited weekdays and `return_windows` hold, and how: the one
/// place the generator decides it, so every week (lead-in, full, taper, down, race, recovery) applies the same
/// `Held`. Caps are in whole rounding units ([`progression_rule::rounding_unit`]); a cap under `minimum_units`
/// holds no run. V_pre reads `built_volumes`, each full week's volume as the plan ends with it (a down week's the
/// week it replaced), leaving out the `held_weeks`.
///
/// Kotlin holds `spec` and `schedule` by reference and shares the plan's `builtVolumes` map; here `spec` and
/// `schedule` are borrowed and `built_volumes` is an `Rc` shared with the `PlanContext` that created it.
pub struct HeldDays<'a> {
    spec: &'a PlanSpec,
    schedule: &'a Schedule,
    return_windows: &'a [ReturnWindow],
    held_weeks: &'a BTreeSet<i32>,
    built_volumes: Rc<RefCell<BTreeMap<i32, f64>>>,
    minimum_units: i32,
    e_slow_sec_per_mi: f64,
}

impl<'a> HeldDays<'a> {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        spec: &'a PlanSpec,
        schedule: &'a Schedule,
        return_windows: &'a [ReturnWindow],
        held_weeks: &'a BTreeSet<i32>,
        built_volumes: Rc<RefCell<BTreeMap<i32, f64>>>,
        minimum_units: i32,
        e_slow_sec_per_mi: f64,
    ) -> HeldDays<'a> {
        HeldDays {
            spec,
            schedule,
            return_windows,
            held_weeks,
            built_volumes,
            minimum_units,
            e_slow_sec_per_mi,
        }
    }

    pub fn volume_unit(&self) -> VolumeUnit {
        self.spec.method.volume_unit()
    }

    /// Whether `date` holds no run: an away day other than race day, as the race is exempt (SPEC AC 25, 208).
    pub fn away(&self, date: NaiveDate) -> bool {
        Some(date) != self.spec.race_date()
            && self.spec.availability.at(date).availability == Availability::Unavailable
    }

    /// How a run on `date` is held, or None when it is not (SPEC AC 32–37, 50–52, 58): on a limited day, a
    /// weekday-limited date or a return-window day it is one easy run, capped by the smallest of the day's limited
    /// caps ([`progression_rule::cap_volume`], AC 13) and its windows' [`graded_return::cap`]s (AC 37); only in a
    /// thirds window's last third, and on no limited day, does it keep the method's extra (AC 34). Race day and away
    /// days are not held: the race is exempt (AC 208) and an away day holds nothing.
    pub fn hold(&self, date: NaiveDate) -> Option<Hold> {
        let day: DayAvailability = self.spec.availability.at(date);
        if Some(date) == self.spec.race_date() || day.availability == Availability::Unavailable {
            return None;
        }
        let weekday = self.weekday_hold(day_num(date));
        let dated_limited = day.availability == Availability::Limited;
        let windows: Vec<ReturnWindow> = self
            .return_windows
            .iter()
            .filter(|w| w.covers(date))
            .copied()
            .collect();
        if !dated_limited && weekday.is_none() && windows.is_empty() {
            return None;
        }
        let mut caps: Vec<i32> = Vec::new();
        if let Some(cap_sec) = day.cap_sec {
            caps.push(self.cap_units(cap_sec));
        }
        if let Some(h) = &weekday {
            if let Some(cap_units) = h.cap_units {
                caps.push(cap_units);
            }
        }
        for w in &windows {
            if let Some(c) = graded_return::cap(
                w,
                date,
                self.v_pre(w),
                self.spec.runs_per_week,
                self.volume_unit(),
                self.spec.distance_unit,
            ) {
                caps.push(c);
            }
        }
        let extra = !dated_limited
            && weekday.is_none()
            && !windows.is_empty()
            && windows
                .iter()
                .all(|w| graded_return::strides_allowed(w, date));
        Some(Hold {
            cap_units: caps.iter().min().copied(),
            extra,
            dated: dated_limited || !windows.is_empty(),
        })
    }

    /// How the run pattern's limited weekday `day` holds its run every week, or None when `day` is not one
    /// (SPEC AC 58). The map's cap is a training-time cap in seconds, converted to whole units as a dated
    /// LIMITED day's `cap_sec` is.
    fn weekday_hold(&self, day: DayNum) -> Option<Hold> {
        self.spec
            .limited_weekdays
            .get(&(day as u32))
            .map(|cap| Hold {
                cap_units: cap.map(|c| self.cap_units(c)),
                extra: false,
                dated: false,
            })
    }

    /// Week `index`'s `days`, dated by `date_in`, around time away and limited days ([`Held`]).
    pub fn held(
        &self,
        index: i32,
        days: &[DayNum],
        date_in: &dyn Fn(i32, DayNum) -> NaiveDate,
    ) -> Held {
        let away: BTreeSet<DayNum> = days
            .iter()
            .filter(|&&d| self.away(date_in(index, d)))
            .copied()
            .collect();
        let mut holds: BTreeMap<DayNum, Hold> = BTreeMap::new();
        for &day in days {
            if let Some(h) = self.hold(date_in(index, day)) {
                holds.insert(day, h);
            }
        }
        self.held_from(away, &holds)
    }

    /// The run pattern's limited weekdays as every week holds them, before any dated span or window (SPEC AC 58).
    pub fn weekdays(&self) -> Held {
        let mut holds: BTreeMap<DayNum, Hold> = BTreeMap::new();
        for &day in &self.schedule.run_days {
            if let Some(h) = self.weekday_hold(day) {
                holds.insert(day, h);
            }
        }
        self.held_from(BTreeSet::new(), &holds)
    }

    fn held_from(&self, away: BTreeSet<DayNum>, holds: &BTreeMap<DayNum, Hold>) -> Held {
        let too_short: BTreeSet<DayNum> = holds
            .iter()
            .filter(|(_, h)| h.cap_units.is_some_and(|c| c < self.minimum_units))
            .map(|(d, _)| *d)
            .collect();
        Held {
            away: away.clone(),
            skip: away.iter().chain(too_short.iter()).copied().collect(),
            caps: holds
                .iter()
                .filter(|(d, _)| !too_short.contains(d))
                .filter_map(|(d, h)| h.cap_units.map(|c| (*d, c)))
                .collect(),
            plain: holds
                .iter()
                .filter(|(_, h)| !h.extra)
                .map(|(d, _)| *d)
                .collect(),
            blocked: away.iter().chain(holds.keys()).copied().collect(),
            dated: !away.is_empty() || holds.values().any(|h| h.dated),
        }
    }

    /// A limited day's `cap_sec` in whole units (SPEC AC 51).
    fn cap_units(&self, cap_sec: i32) -> i32 {
        progression_rule::cap_volume(
            cap_sec,
            self.volume_unit(),
            self.e_slow_sec_per_mi,
            self.spec.distance_unit,
        )
    }

    /// The volume `window`'s caps are shares of, V_pre (SPEC AC 35): that of the last full week ending before its
    /// stretch that holds no away, limited or return-window day, as the plan ends with it; a down week stands for
    /// the week it replaced. An earlier stretch's known V_pre (`PlanAvailability.earlier_v_pre`) comes first, and
    /// the plan's current volume when there is none.
    fn v_pre(&self, window: &ReturnWindow) -> f64 {
        if let Some(v) = self
            .spec
            .availability
            .earlier_v_pre
            .get(&window.stretch.first)
        {
            return *v;
        }
        if let Some(v) = graded_return::v_pre(
            &self.built_volumes.borrow(),
            crate::calendar_math::week_index_from(self.spec.folder_start(), window.stretch.first),
            self.held_weeks,
        ) {
            return v;
        }
        self.spec.current_volume
    }
}

/// What `volume` over `days` run days keeps with `away` of them away: n − k of n (SPEC AC 29).
pub fn kept(volume: f64, days: i32, away: i32) -> f64 {
    volume * (days - away) as f64 / days as f64
}

/// `date`'s weekday as the generator's `DayNum`.
pub fn day_num(date: NaiveDate) -> DayNum {
    date.weekday().num_days_from_monday()
}