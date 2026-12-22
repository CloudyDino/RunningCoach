//! The checks only calendar workouts that are not part of a plan get — rules/CalendarRules.kt.

use chrono::NaiveDate;

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::availabilities;
use crate::availability::Availability;
use crate::calendar_span::CalendarSpan;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::METERS_PER_MILE;
use crate::date_stretch::days_between_long;
use crate::decimal_format::{format_decimal, format_one_decimal, kotlin_double_to_string};
use crate::hard_days::{is_hard, WorkoutKind};
use crate::rule_draft::{easy_of_equal_duration, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::time_format::format_pace;
use crate::training_method::MethodBands;
use crate::workout_classifier;
use crate::workout_model::{
    DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, Zone,
};

/// A step is too fast once its fast edge is this far ahead of its band's: the calendar's off-target
/// tolerance, so a pace rounded to a whole second, or a band's edge written a few seconds quicker, is
/// not flagged. App default (no book source).
pub const PACE_TOLERANCE_SEC_PER_MI: f64 = 5.0;

const HARD_DAYS_CITATION: &str = "Daniels' Running Formula ch. 13 (hard days need easy days between them); app default (no book source): no long run or session the day before or after another one";

const AWAY_CITATION: &str =
    "App default (no book source): no running on a day you are away or unavailable";

const PACE_CITATION: &str = "Daniels' Running Formula ch. 5 (train at the paces your current VDOT gives, not those of a fitness you hope to reach)";

/// The checks only calendar workouts that are not part of a plan get (DOMAIN "Calendar workouts"),
/// beside the plan rules that need no plan intent: no long run or session the day after another one,
/// no run on a day the athlete is away or unavailable, and no step faster than the athlete's current
/// fitness allows. They read the whole schedule and edit only its loose workouts, never one of
/// [`AnalysisInput::fixed_workout_ids`].
pub struct CalendarRules;

impl CalendarRules {
    /// Hard days: walking the schedule's long runs, sessions and races in date order (a race being a
    /// race-named workout or one of the athlete's calendar races, [`AnalysisInput::race_days`], which
    /// count as hard days but never as load), one the day after the last one kept makes a pair; a
    /// loose session of the pair from today, the later one when both are, becomes easy running of the
    /// same duration, as rule 6 makes an extra session. A pair whose only loose workout from today is
    /// a long run, which easy running would not change, gets an advisory to move it. A pair in which
    /// nothing can change is left to its own plan.
    pub fn hard_days(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let editable = |h: &Hard| {
            h.workout.is_some()
                && h.date >= input.today
                && !input.fixed_workout_ids.contains(
                    &h.workout
                        .as_ref()
                        .expect("editable names a workout")
                        .workout
                        .id,
                )
        };
        let mut workouts: Vec<Hard> = plan
            .workouts
            .iter()
            .filter(|w| is_hard(w.kind) || w.kind == WorkoutKind::Race)
            .map(|w| Hard {
                date: w.date,
                id: w.workout.id,
                describe: Self::describe(w),
                workout: Some(w.clone()),
            })
            .collect();
        let races: Vec<Hard> = input
            .race_days
            .iter()
            .map(|(date, name)| Hard {
                date: *date,
                id: i64::MIN,
                describe: format!(
                    "the race {name} on {}",
                    crate::date_format::format_short_date(*date)
                ),
                workout: None,
            })
            .collect();
        workouts.extend(races);
        // Kotlin's `sortedWith(compareBy(date, id))` is a stable sort on the same keys.
        workouts.sort_by_key(|h| (h.date, h.id));
        let mut kept: Option<Hard> = None;
        let mut drafts: Vec<RuleDraft> = Vec::new();
        for h in workouts {
            if kept
                .as_ref()
                .is_none_or(|before| days_between_long(before.date, h.date) != 1)
            {
                kept = Some(h);
                continue;
            }
            let before = kept
                .as_ref()
                .expect("the branch above keeps a prior hard day");
            // Kotlin's `pair = listOf(h, before)`: h is first, before is second.
            let pair: [&Hard; 2] = [&h, before];
            let target = pair
                .iter()
                .position(|it| {
                    it.workout
                        .as_ref()
                        .is_some_and(|w| w.kind == WorkoutKind::Quality)
                        && editable(it)
                })
                .or_else(|| {
                    pair.iter().position(|it| {
                        it.workout
                            .as_ref()
                            .is_some_and(|w| w.kind == WorkoutKind::Long)
                            && editable(it)
                    })
                });
            let Some(target) = target else {
                kept = Some(h);
                continue;
            };
            // `target === h` is index 0; `other` is the other member of the pair.
            let (target_hard, other) = if target == 0 {
                (&h, before)
            } else {
                (before, &h)
            };
            match target_hard
                .workout
                .as_ref()
                .expect("a target is an editable workout")
                .kind
            {
                WorkoutKind::Quality => {
                    drafts.push(Self::eased_session(
                        plan,
                        target_hard.workout.as_ref().expect("a quality target"),
                        other,
                    ));
                    if target == 1 {
                        kept = Some(h);
                    }
                }
                _ => {
                    drafts.push(Self::move_advisory(
                        plan,
                        target_hard.workout.as_ref().expect("a long target"),
                        other,
                    ));
                    kept = Some(h);
                }
            }
        }
        drafts
    }

    /// Each loose workout from today on a day the athlete's spans make UNAVAILABLE (an away period,
    /// or a sick, injured or holiday event): an advisory to take it off the calendar or move it, as no
    /// workout edit makes a day free. A LIMITED day's workouts are the Limited card's.
    pub fn unavailable_days(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let spans: Vec<CalendarSpan> = input
            .calendar_spans
            .iter()
            .filter(|it| it.restricts())
            .cloned()
            .collect();
        if spans.is_empty() {
            return Vec::new();
        }
        plan.workouts
            .iter()
            .filter(|w| w.date >= input.today && !input.fixed_workout_ids.contains(&w.workout.id))
            .filter_map(|workout| {
                if availabilities::resolve(&spans, workout.date).availability
                    != Availability::Unavailable
                {
                    return None;
                }
                // Kotlin's `spans.first { … }` throws when nothing covers; the resolved UNAVAILABLE
                // day above guarantees one does.
                let span = spans
                    .iter()
                    .find(|s| {
                        s.covers(workout.date)
                            && s.effective_availability() == Availability::Unavailable
                    })
                    .expect("a resolved UNAVAILABLE day has a covering span");
                Some(RuleDraft {
                    date: Some(workout.date),
                    subject: Some(workout.clone()),
                    ..RuleDraft::new(
                        RuleIds::AWAY,
                        &format!(
                            "{} on {} falls on {}, when you are unavailable: take it off the calendar or move it to a day you can run.",
                            workout.workout.name,
                            crate::date_format::format_short_date(workout.date),
                            span.note_name(),
                        ),
                        AWAY_CITATION,
                        None,
                        None,
                        Some(&format!(
                            "{} on {}",
                            workout.workout.name,
                            crate::date_format::format_short_date(workout.date),
                        )),
                        Some("no run that day"),
                        None,
                        vec![
                            workout.workout.id.to_string(),
                            workout.date.to_string(),
                            span.first.to_string(),
                            span.last.to_string(),
                        ],
                    )
                })
            })
            .collect()
    }

    /// Paces for current fitness, with a current VDOT ([`AnalysisInput::anchor_vdot`]) only: each
    /// loose workout from today whose paced steps are faster than their band at that VDOT by more than
    /// [`PACE_TOLERANCE_SEC_PER_MI`] is re-paced to the band; a step stating one pace
    /// ([`LeafStep::stated_pace`]) is judged, and quoted, by that pace. A step's band is the zone its
    /// label states ([`workout_classifier::stated_zone`]), E for a warm-up or cool-down, and for a step
    /// that states none the fastest, R, so only a pace beyond all of the athlete's training paces is
    /// flagged; recoveries, strides and hill sprints are never judged.
    pub fn paces(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let Some(vdot) = input.anchor_vdot else {
            return Vec::new();
        };
        let bands = plan
            .method
            .bands(vdot)
            .expect("the method bands derive from the anchor VDOT");
        plan.workouts
            .iter()
            .filter(|w| w.date >= input.today && !input.fixed_workout_ids.contains(&w.workout.id))
            .filter_map(|workout| {
                let doc = workout.workout.doc.as_ref()?;
                let steps = &doc.steps;
                let fast: Vec<(LeafStep, Zone, PaceBand)> = doc
                    .leaves()
                    .iter()
                    .filter_map(|leaf| {
                        Self::band_of(leaf, &bands)
                            .map(|(zone, band)| (leaf.clone(), zone, band))
                    })
                    .filter(|(leaf, _, band)| Self::too_fast(leaf, band))
                    .collect();
                if fast.is_empty() {
                    return None;
                }
                // Kotlin's `associate` keys by the step's data-class equality; the port keeps the
                // pairs and looks each step up by equality, the schedule's steps being few.
                let repaced: Vec<(LeafStep, LeafStep)> = fast
                    .iter()
                    .map(|(leaf, _, band)| {
                        (
                            leaf.clone(),
                            LeafStep {
                                pace: Some(*band),
                                stated_pace: None,
                                ..leaf.clone()
                            },
                        )
                    })
                    .collect();
                // Kotlin's `minBy` keeps the first minimum, so a strict `<` fold replaces it.
                let mut best: Option<(LeafStep, Zone, PaceBand)> = None;
                let mut best_gap = f64::INFINITY;
                for (leaf, zone, band) in &fast {
                    let gap = Self::fastest(leaf) - band.fast_sec_per_mi;
                    if gap < best_gap {
                        best = Some((leaf.clone(), *zone, *band));
                        best_gap = gap;
                    }
                }
                let (leaf, zone, band) = best.expect("fast is not empty");
                let unit = plan.distance_unit;
                Some(RuleDraft::new(
                    RuleIds::PACE,
                    &format!(
                        "{} on {} asks for {}, faster than your current {} pace of {} (VDOT {}{}): run it at your current paces.",
                        workout.workout.name,
                        crate::date_format::format_short_date(workout.date),
                        Self::pace(Self::fastest(&leaf), unit),
                        Self::zone_name(zone),
                        band.wire_text(unit),
                        format_one_decimal(vdot),
                        input
                            .anchor_name
                            .as_ref()
                            .map(|name| format!(" from {name}"))
                            .unwrap_or_default(),
                    ),
                    PACE_CITATION,
                    Some(workout.clone()),
                    Some(steps.iter().map(|node| Self::repace(node, &repaced)).collect()),
                    None,
                    None,
                    None,
                    {
                        let mut compared = vec![
                            format_decimal(vdot).expect("a finite VDOT"),
                        ];
                        compared.extend(
                            fast.iter()
                                .map(|(l, _, b)| {
                                    format!(
                                        "{}>{}",
                                        pace_band_to_string(l.pace.as_ref().expect("a judged step states a pace")),
                                        kotlin_double_to_string(b.fast_sec_per_mi),
                                    )
                                }),
                        );
                        compared
                    },
                ))
            })
            .collect()
    }

    /// The zone `leaf` is judged in and that zone's band in `bands`; null for a step not judged or a
    /// zone with no band.
    fn band_of(leaf: &LeafStep, bands: &MethodBands) -> Option<(Zone, PaceBand)> {
        leaf.pace?;
        let stated = workout_classifier::stated_zone(leaf);
        let warm =
            leaf.intensity == StepIntensity::Warmup || leaf.intensity == StepIntensity::Cooldown;
        let zone = stated.unwrap_or(if warm { Zone::E } else { Zone::R });
        let band = match zone {
            Zone::E => Some(bands.e),
            Zone::M => bands.m,
            Zone::T => bands.t,
            Zone::I => bands.i,
            Zone::R => bands.r,
            Zone::SubT => {
                // Kotlin's `minByOrNull` keeps the first minimum.
                [bands.sub_t3, bands.sub_t6, bands.sub_t10]
                    .into_iter()
                    .flatten()
                    .fold(None, |best: Option<PaceBand>, it| match best {
                        None => Some(it),
                        Some(b) if it.fast_sec_per_mi < b.fast_sec_per_mi => Some(it),
                        _ => best,
                    })
            }
            Zone::Stride | Zone::Hill | Zone::Rest => None,
        };
        band.map(|band| (zone, band))
    }

    fn too_fast(leaf: &LeafStep, band: &PaceBand) -> bool {
        Self::fastest(leaf) < band.fast_sec_per_mi - PACE_TOLERANCE_SEC_PER_MI
    }

    /// The fastest pace `leaf` asks for in sec/mi: the one pace it states, else its range's fast edge.
    fn fastest(leaf: &LeafStep) -> f64 {
        leaf.stated_pace.unwrap_or_else(|| {
            leaf.pace
                .expect("a judged step states a pace")
                .fast_sec_per_mi
        })
    }

    fn repace(node: &StepNode, repaced: &[(LeafStep, LeafStep)]) -> StepNode {
        match node {
            StepNode::Leaf(leaf) => repaced
                .iter()
                .find(|(key, _)| key == leaf)
                .map(|(_, value)| StepNode::Leaf(value.clone()))
                .unwrap_or_else(|| node.clone()),
            StepNode::Repeat(block) => StepNode::Repeat(RepeatBlock {
                reps: block.reps,
                steps: block
                    .steps
                    .iter()
                    .map(|leaf| {
                        repaced
                            .iter()
                            .find(|(key, _)| key == leaf)
                            .map(|(_, value)| value.clone())
                            .unwrap_or_else(|| leaf.clone())
                    })
                    .collect(),
            }),
        }
    }

    fn pace(sec_per_mi: f64, unit: DistanceUnit) -> String {
        format!(
            "{}/{}",
            format_pace(sec_per_mi * unit.metres() / METERS_PER_MILE),
            unit.label(),
        )
    }

    fn zone_name(zone: Zone) -> &'static str {
        match zone {
            Zone::E => "easy",
            Zone::M => "marathon",
            Zone::T => "threshold",
            Zone::I => "interval",
            Zone::R => "fastest (repetition)",
            Zone::SubT => "sub-threshold",
            Zone::Stride => "stride",
            Zone::Hill => "hill",
            Zone::Rest => "rest",
        }
    }

    fn eased_session(plan: &AnalysedPlan, session: &ClassifiedWorkout, other: &Hard) -> RuleDraft {
        RuleDraft::new(
            RuleIds::HARD_DAYS,
            &format!(
                "{} on {} is a hard day next to {}: run it as easy running of the same duration, so an easy day sits between them.",
                session.workout.name,
                crate::date_format::format_short_date(session.date),
                other.describe,
            ),
            HARD_DAYS_CITATION,
            Some(session.clone()),
            Some(vec![StepNode::Leaf(easy_of_equal_duration(
                plan, session,
            ))]),
            None,
            None,
            None,
            vec![other.date.to_string(), other.describe.clone()],
        )
    }

    fn move_advisory(plan: &AnalysedPlan, long: &ClassifiedWorkout, other: &Hard) -> RuleDraft {
        RuleDraft {
            date: Some(long.date),
            subject: Some(long.clone()),
            ..RuleDraft::new(
                RuleIds::HARD_DAYS,
                &format!(
                    "{} on {} is a long run next to {}: move one of them so an easy day sits between them.",
                    long.workout.name,
                    crate::date_format::format_short_date(long.date),
                    other.describe,
                ),
                HARD_DAYS_CITATION,
                None,
                None,
                Some(&format!(
                    "{} next to {}",
                    Self::describe(long),
                    other.describe,
                )),
                Some("an easy day between them"),
                None,
                vec![
                    long.workout.id.to_string(),
                    long.date.to_string(),
                    other.date.to_string(),
                    plan.folder.id.to_string(),
                ],
            )
        }
    }

    fn describe(w: &ClassifiedWorkout) -> String {
        let kind = match w.kind {
            WorkoutKind::Long => "the long run",
            WorkoutKind::Race => "the race",
            _ => "the session",
        };
        format!(
            "{kind} {} on {}",
            w.workout.name,
            crate::date_format::format_short_date(w.date),
        )
    }
}

/// A hard day: a long run, session or race on `date`, described, with its workout when it is one of
/// the schedule's.
struct Hard {
    date: NaiveDate,
    id: i64,
    describe: String,
    workout: Option<ClassifiedWorkout>,
}

/// Kotlin's data-class `toString` of a `PaceBand`, as the pace card's compared values quote it.
fn pace_band_to_string(band: &PaceBand) -> String {
    format!(
        "PaceBand(fastSecPerMi={}, slowSecPerMi={})",
        kotlin_double_to_string(band.fast_sec_per_mi),
        kotlin_double_to_string(band.slow_sec_per_mi),
    )
}

#[cfg(test)]
mod tests {
    use std::collections::{BTreeMap, BTreeSet, HashMap};

    use chrono::NaiveDate;

    use super::*;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::revisable::Revisable;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_model::WorkoutDoc;

    #[test]
    fn every_quality_target_is_checked_against_the_prior_hard_day() {
        let start = date(2027, 3, 1);
        let plan = AnalysedPlan {
            folder: FolderSnapshot {
                id: 10,
                name: "Plan".to_string(),
                start_date: Some(start),
                description: None,
                athlete_id: None,
                starting_ctl: None,
                starting_atl: None,
            },
            method: TrainingMethod::Daniels(DanielsMethod::default()),
            paces: HashMap::new(),
            workouts: vec![
                quality(1, 0, start),
                quality(2, 1, start.succ_opt().expect("next date")),
                quality(3, 1, start.succ_opt().expect("next date")),
            ],
            bands: None,
            requested_start_date: None,
            external: false,
            distance_unit: DistanceUnit::MI,
            walks_counted: false,
            labels_first: true,
        };
        let input = AnalysisInput {
            today: start,
            plan: Some(plan),
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: None,
            activities: vec![],
            activities_from: start,
            wellness: vec![],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans: vec![],
            athlete_basis: Default::default(),
            plan_basis: None,
            goal_time_sec: None,
            goal_before_layoff: None,
            anchor: None,
            anchor_projected: false,
            anchor_name: None,
            realign_anchor: None,
            realign_anchor_projected: false,
            threshold_settings_id: None,
            threshold_anchor_folder_id: None,
            plan_intent: PlanIntent::NONE,
            revisable: Revisable::Yes,
            realign_input: None,
            accepted_deviations: vec![],
            down_weeks_exempt: true,
            fixed_workout_ids: BTreeSet::new(),
            judged_weeks: None,
            plan_week_limits: BTreeMap::new(),
            chains_per_run: false,
            race_days: BTreeMap::new(),
        };

        let drafts = CalendarRules::hard_days(&input);
        assert_eq!(drafts.len(), 2);
        assert!(drafts
            .iter()
            .all(|draft| draft.rule_id == RuleIds::HARD_DAYS));
    }

    fn quality(id: i64, day: i32, date: NaiveDate) -> ClassifiedWorkout {
        ClassifiedWorkout {
            workout: PlanWorkout {
                id,
                folder_id: 10,
                day,
                name: format!("Quality {id}"),
                description: None,
                doc: Some(WorkoutDoc {
                    steps: vec![StepNode::Leaf(LeafStep::new(
                        Some("E"),
                        Some(600),
                        None,
                        None,
                        None,
                        StepIntensity::Active,
                    ))],
                }),
            },
            date,
            week_index: 0,
            kind: WorkoutKind::Quality,
            zone_distance_m: indexmap::IndexMap::new(),
            zone_time_sec: indexmap::IndexMap::from([(Zone::E, 600.0)]),
            volume: 600.0,
            has_hill_sprints: false,
            has_strides: false,
            fully_encodable: true,
        }
    }

    fn date(year: i32, month: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(year, month, day).expect("valid test date")
    }
}
