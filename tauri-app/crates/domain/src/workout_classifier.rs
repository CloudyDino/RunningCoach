//! Reads kinds and zones back from workout step labels, never from paces: the one zone source for
//! verifier and rules engine, built to agree with what the generator wrote — WorkoutClassifier.kt.

use crate::num::KotlinSum;
use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};

use indexmap::IndexMap;

use chrono::{Duration, NaiveDate};

use crate::analysed_plan::AnalysedPlan;
use crate::calendar_math;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::DAYS_PER_WEEK;
use crate::folder_snapshot::FolderSnapshot;
use crate::hard_days::WorkoutKind;
use crate::plan_intent::PlanIntent;
use crate::plan_workout::PlanWorkout;
use crate::training_method::{MethodBands, TrainingMethod};
use crate::workout_encodability;
use crate::workout_kind_classifier;
use crate::workout_model::{
    step_labels, DistanceUnit, LeafStep, PaceBand, StepIntensity, StepNode, VolumeUnit, WorkoutDoc,
    Zone,
};
use crate::workout_zones;

/// A week needs this many runs before its largest easy run stands in for a missing long run.
const FALLBACK_LONG_MIN_RUNS: usize = 3;

/// Starts the label of the step that marks a rule 8 long-run cut as applied; the report's start date
/// follows in words, since intervals.icu would read digits in a label as an amount. The marked step
/// stays at the E band.
pub const INJURY_CUT_LABEL: &str = workout_zones::INJURY_CUT_LABEL;

/// How a plan's steps are measured: in `unit`, an unpaced step at the plan's `easy` pace, walks
/// `walks_counted` or not.
#[derive(Clone)]
struct Measure {
    unit: VolumeUnit,
    easy: Option<PaceBand>,
    walks_counted: bool,
}

/// `workouts` dated from `folder`'s start and classified under `method`; no workouts when the folder
/// has no start. RACE (on `race_date`, or `race` in the name or a leaf label, AC 9) wins over LONG for
/// a name starting `Long Run`, then QUALITY (any T, I, R or sub-T leaf, or `time trial` in the name or
/// a leaf label), then LONG (`long` name or leaf label), else EASY. A week of three or more runs with
/// no LONG then takes its strictly largest EASY run as LONG, so a label-less taper week still has a
/// long run. The race week, the week of `race_date`, of a plan RunningCoach generated does not: it is
/// the race's own taper, whose easy runs and shakeouts stand in for no long run. An `external` plan's
/// race week does, as its unlabelled long run may be a real one, which rules 2 and 8 judge. `paces`
/// default to `workouts`' own labelled ones — pass the whole plan's when classifying some of its
/// workouts. `requested_start_date` is the plan's stored start date, which marks a partial lead-in
/// week. `distance_unit` is the unit the plan is written in, and `walks_counted` whether its volume
/// counts walks.
#[allow(clippy::too_many_arguments)]
pub fn classify(
    folder: &FolderSnapshot,
    workouts: &[PlanWorkout],
    method: &TrainingMethod,
    race_date: Option<NaiveDate>,
    paces: &HashMap<Zone, PaceBand>,
    requested_start_date: Option<NaiveDate>,
    external: bool,
    distance_unit: DistanceUnit,
    walks_counted: bool,
) -> AnalysedPlan {
    let mut plan = classify_with(
        folder,
        workouts,
        method,
        race_date,
        paces,
        None,
        requested_start_date,
        external,
        walks_counted,
        &BTreeSet::new(),
        &|leaf: &LeafStep| leaf_zone(leaf),
    );
    plan.distance_unit = distance_unit;
    plan
}

/// `workouts` classified as `classify` does, but with each paced step zoned by the `bands` band
/// nearest its pace (`leaf_zone_with_bands`) and unpaced steps converted at `bands.e`: the pace-based
/// reading for callers that know the anchor the plan was paced from. Edits to the plan are written at
/// those bands.
#[allow(clippy::too_many_arguments)]
pub fn classify_with_bands(
    folder: &FolderSnapshot,
    workouts: &[PlanWorkout],
    method: &TrainingMethod,
    bands: Option<&MethodBands>,
    race_date: Option<NaiveDate>,
    requested_start_date: Option<NaiveDate>,
    external: bool,
    distance_unit: DistanceUnit,
    walks_counted: bool,
) -> AnalysedPlan {
    let mut plan = classify_with(
        folder,
        workouts,
        method,
        race_date,
        &band_paces(bands),
        bands,
        requested_start_date,
        external,
        walks_counted,
        &BTreeSet::new(),
        &|leaf: &LeafStep| leaf_zone_with_bands(leaf, bands),
    );
    plan.distance_unit = distance_unit;
    plan
}

/// `workouts`, workouts of the athlete's calendar dated from `folder`'s start, classified as `classify`
/// does, but with each step that states no zone in its label or rest intensity zoned by the `bands`
/// band nearest its pace, as calendar workouts written outside any plan seldom carry the app's labels;
/// such a step is E without bands. Read as an external plan's are: its paces `bands`' (else its own
/// labelled ones), walks counted, in `distance_unit`. A workout on one of the athlete's `race_days` is
/// that race.
pub fn classify_calendar(
    folder: &FolderSnapshot,
    workouts: &[PlanWorkout],
    method: &TrainingMethod,
    bands: Option<&MethodBands>,
    distance_unit: DistanceUnit,
    race_days: &BTreeSet<NaiveDate>,
) -> AnalysedPlan {
    let paces = match bands {
        Some(bands) => band_paces(Some(bands)),
        None => workout_zones::labelled_paces(workouts),
    };
    let mut plan = classify_with(
        folder,
        workouts,
        method,
        None,
        &paces,
        bands,
        None,
        true,
        true,
        race_days,
        &|leaf: &LeafStep| {
            workout_zones::stated_zone(leaf)
                .or_else(|| bands.map(|b| leaf_zone_with_bands(leaf, Some(b))))
                .unwrap_or(Zone::E)
        },
    );
    plan.distance_unit = distance_unit;
    plan.labels_first = true;
    plan
}

#[allow(clippy::too_many_arguments)]
fn classify_with(
    folder: &FolderSnapshot,
    workouts: &[PlanWorkout],
    method: &TrainingMethod,
    race_date: Option<NaiveDate>,
    paces: &HashMap<Zone, PaceBand>,
    bands: Option<&MethodBands>,
    requested_start_date: Option<NaiveDate>,
    external: bool,
    walks_counted: bool,
    race_days: &BTreeSet<NaiveDate>,
    zone_of: &dyn Fn(&LeafStep) -> Zone,
) -> AnalysedPlan {
    let start = match folder.start_date {
        None => {
            // Kotlin's early return leaves `distanceUnit` at its miles default.
            return AnalysedPlan {
                folder: folder.clone(),
                method: method.clone(),
                paces: paces.clone(),
                workouts: vec![],
                bands: bands.cloned(),
                requested_start_date,
                external,
                distance_unit: DistanceUnit::MI,
                walks_counted,
                labels_first: false,
            };
        }
        Some(start) => start,
    };
    let measure = Measure {
        unit: method.volume_unit(),
        easy: paces.get(&Zone::E).copied(),
        walks_counted,
    };
    let mut races = race_days.clone();
    if let Some(race_date) = race_date {
        races.insert(race_date);
    }
    let classified: Vec<ClassifiedWorkout> = workouts
        .iter()
        .map(|workout| classify_workout(workout, start, &measure, &races, zone_of))
        .collect();
    let race_week = race_date
        .filter(|_| !external)
        .map(|race_date| calendar_math::week_index_from(start, race_date));
    // Weeks by index, first-seen order, minus the generated plan's race week.
    let mut weeks: BTreeMap<i32, Vec<usize>> = BTreeMap::new();
    for (i, cw) in classified.iter().enumerate() {
        weeks.entry(cw.week_index).or_default().push(i);
    }
    let mut fallback_longs: HashSet<usize> = HashSet::new();
    for (&week_index, idxs) in &weeks {
        if race_week == Some(week_index) {
            continue;
        }
        if idxs.len() < FALLBACK_LONG_MIN_RUNS
            || idxs
                .iter()
                .any(|&i| classified[i].kind == WorkoutKind::Long)
        {
            continue;
        }
        if let Some(i) = strictly_largest_easy(&classified, idxs) {
            fallback_longs.insert(i);
        }
    }
    let with_longs: Vec<ClassifiedWorkout> = classified
        .iter()
        .enumerate()
        .map(|(i, cw)| {
            if fallback_longs.contains(&i) {
                ClassifiedWorkout {
                    kind: WorkoutKind::Long,
                    ..cw.clone()
                }
            } else {
                cw.clone()
            }
        })
        .collect();
    AnalysedPlan {
        folder: folder.clone(),
        method: method.clone(),
        paces: paces.clone(),
        workouts: with_longs,
        bands: bands.cloned(),
        requested_start_date,
        external,
        distance_unit: DistanceUnit::MI,
        walks_counted,
        labels_first: false,
    }
}

fn classify_workout(
    workout: &PlanWorkout,
    start: NaiveDate,
    measure: &Measure,
    race_days: &BTreeSet<NaiveDate>,
    zone_of: &dyn Fn(&LeafStep) -> Zone,
) -> ClassifiedWorkout {
    let leaves = workout
        .doc
        .as_ref()
        .map(|doc| doc.leaves())
        .unwrap_or_default();
    let zoned: Vec<(LeafStep, Zone)> = leaves
        .iter()
        .map(|leaf| (leaf.clone(), zone_of(leaf)))
        .collect();
    let zones: Vec<Zone> = zoned.iter().map(|(_, zone)| *zone).collect();
    let date = start + Duration::days(workout.day as i64);
    let kind = workout_kind_classifier::classify(workout, &zones, race_days.contains(&date));
    ClassifiedWorkout {
        workout: workout.clone(),
        date,
        // Kotlin's Int division truncates toward zero and keeps the sign of the remainder, as Rust's
        // does: day −1 reads week −1.
        week_index: workout.day / (DAYS_PER_WEEK as i32)
            - if workout.day % (DAYS_PER_WEEK as i32) < 0 {
                1
            } else {
                0
            },
        kind,
        zone_distance_m: zone_volumes(
            &zoned,
            &Measure {
                unit: VolumeUnit::DistanceM,
                ..measure.clone()
            },
        ),
        zone_time_sec: zone_volumes(
            &zoned,
            &Measure {
                unit: VolumeUnit::TimeSec,
                ..measure.clone()
            },
        ),
        volume: leaves
            .iter()
            .map(|leaf| leaf_volume(leaf, measure))
            .kotlin_sum(),
        has_hill_sprints: zones.contains(&Zone::Hill),
        has_strides: zones.contains(&Zone::Stride),
        fully_encodable: workout_encodability::is_fully_encodable(workout.doc.as_ref()),
    }
}

fn zone_volumes(zoned: &[(LeafStep, Zone)], measure: &Measure) -> IndexMap<Zone, f64> {
    let mut out: IndexMap<Zone, f64> = IndexMap::new();
    for (leaf, zone) in zoned {
        *out.entry(*zone).or_default() += leaf_volume(leaf, measure);
    }
    out
}

/// `leaf`'s volume as `measure` measures it, converting an unpaced non-rest step at the plan's easy
/// pace rather than counting 0.
fn leaf_volume(leaf: &LeafStep, measure: &Measure) -> f64 {
    let paced =
        if leaf.pace.is_none() && measure.easy.is_some() && leaf.intensity != StepIntensity::Rest {
            LeafStep {
                pace: measure.easy,
                ..leaf.clone()
            }
        } else {
            leaf.clone()
        };
    paced.volume(measure.unit, measure.walks_counted)
}

/// The week's strictly largest EASY run, or None when it has none or two tie at the largest.
fn strictly_largest_easy(classified: &[ClassifiedWorkout], idxs: &[usize]) -> Option<usize> {
    let easy: Vec<usize> = idxs
        .iter()
        .copied()
        .filter(|&i| classified[i].kind == WorkoutKind::Easy)
        .collect();
    // Kotlin's maxOfOrNull replaces only on a strictly larger value, so a first NaN stays the max.
    let mut largest: Option<f64> = None;
    for &i in &easy {
        let volume = classified[i].volume;
        let better = match largest {
            None => true,
            Some(m) => volume > m,
        };
        if better {
            largest = Some(volume);
        }
    }
    let largest = largest?;
    let matches: Vec<usize> = easy
        .into_iter()
        .filter(|&i| classified[i].volume == largest)
        .collect();
    (matches.len() == 1).then_some(matches[0])
}

/// `bands` as a plan's paces by zone: each zone's first band, empty without bands.
fn band_paces(bands: Option<&MethodBands>) -> HashMap<Zone, PaceBand> {
    let mut out = HashMap::new();
    if let Some(bands) = bands {
        for (zone, band) in bands.by_zone() {
            out.entry(zone).or_insert(band);
        }
    }
    out
}

/// `leaf`'s zone as `plan` was classified: by its label, then its pace against the plan's bands, on a
/// calendar schedule (`labels_first`); by its pace against them when the plan was read against bands;
/// else by its label, E without one.
pub fn zone_in(plan: &AnalysedPlan, leaf: &LeafStep) -> Zone {
    if plan.labels_first {
        workout_zones::stated_zone(leaf)
            .or_else(|| {
                plan.bands
                    .as_ref()
                    .map(|bands| leaf_zone_with_bands(leaf, Some(bands)))
            })
            .unwrap_or(Zone::E)
    } else if let Some(bands) = &plan.bands {
        leaf_zone_with_bands(leaf, Some(bands))
    } else {
        leaf_zone(leaf)
    }
}

/// `leaf`'s zone as its rest intensity or label states it (`leaf_zone` without its E default); None
/// when neither does.
pub fn stated_zone(leaf: &LeafStep) -> Option<Zone> {
    workout_zones::stated_zone(leaf)
}

/// Whether every step of `doc` can be re-encoded as written.
pub fn is_fully_encodable(doc: Option<&WorkoutDoc>) -> bool {
    workout_encodability::is_fully_encodable(doc)
}

/// Whether `leaf` is a stride or hill sprint, labelled as `leaf_zone` reads them.
pub fn may_omit_pace(leaf: &LeafStep) -> bool {
    workout_encodability::may_omit_pace(leaf)
}

/// Whether `workout`'s name or a leaf label contains `race` (case-insensitive), whatever its date.
pub fn is_labelled_race(workout: &PlanWorkout) -> bool {
    workout_kind_classifier::mentions(workout, step_labels::RACE)
}

/// Whether `leaf`'s label contains `race` (case-insensitive).
pub fn is_race_leaf(leaf: &LeafStep) -> bool {
    workout_zones::is_race_leaf(leaf)
}

/// Whether every workout of `workouts` has readable steps, each with an amount and a zone named by its
/// label or rest intensity.
pub fn is_fully_labelled(workouts: &[PlanWorkout]) -> bool {
    workout_zones::is_fully_labelled(workouts)
}

/// Whether `leaf`'s zone, or that it is a race step, is read from its label or rest intensity.
pub fn is_labelled(leaf: &LeafStep) -> bool {
    workout_zones::is_labelled(leaf)
}

/// The pace `workouts`' steps labelled with each zone carry most often, the first on a tie.
pub fn labelled_paces(workouts: &[PlanWorkout]) -> HashMap<Zone, PaceBand> {
    workout_zones::labelled_paces(workouts)
}

/// Ascending indices of full weeks with volume in which some LONG run fails the long-run share
/// `intent` holds it to, each easy run `intent` holds to a cap counted as a run fewer; a partial
/// lead-in week is not held to the share, as the generator does not (SPEC AC 134).
pub fn long_run_share_violations(plan: &AnalysedPlan, intent: &PlanIntent) -> Vec<i32> {
    let unit = plan.method.volume_unit();
    (plan.lead_in_weeks()..plan.week_count())
        .filter(|&i| {
            let week = plan.week(i);
            let volumes: Vec<f64> = week.iter().map(|cw| cw.volume).collect();
            let capped = week
                .iter()
                .filter(|cw| {
                    cw.kind == WorkoutKind::Easy
                        && intent.caps_run(cw.date, cw.volume, plan.requested_start_date, unit)
                })
                .count() as i32;
            plan.week_volume(i) > 0.0
                && week.iter().any(|cw| {
                    cw.kind == WorkoutKind::Long
                        && !intent.long_run_passes_share(&plan.method, cw.volume, &volumes, capped)
                })
        })
        .collect()
}

/// The `long_run_share_violations` left after the method's exceptions: up to the method's
/// long-run-exception allowance violating weeks are exempt, taken earliest first and never next to an
/// already exempt week. The `left_out` weeks are not judged at all, so they take no exception either
/// (rule 2's recorded away weeks, SPEC AC 223).
pub fn flagged_long_run_weeks(
    plan: &AnalysedPlan,
    left_out: &BTreeSet<i32>,
    intent: &PlanIntent,
) -> Vec<i32> {
    let violations: Vec<i32> = long_run_share_violations(plan, intent)
        .into_iter()
        .filter(|week| !left_out.contains(week))
        .collect();
    let mut exempt: Vec<i32> = Vec::new();
    for &week in &violations {
        if exempt.len() < plan.method.long_run_exception_allowance() as usize
            && !exempt.iter().any(|e| (*e - week).abs() == 1)
        {
            exempt.push(week);
        }
    }
    violations
        .into_iter()
        .filter(|week| !exempt.contains(week))
        .collect()
}

/// The `flagged_long_run_weeks` of `plan` as rule 2 judges them: the weeks holding a day of an away
/// stretch `intent` records, or of its return window, left out (SPEC AC 223).
pub fn judged_long_run_weeks(plan: &AnalysedPlan, intent: &PlanIntent) -> Vec<i32> {
    let away: BTreeSet<i32> = plan
        .folder
        .start_date
        .map(|start| intent.away_week_indexes(start, plan.requested_start_date))
        .unwrap_or_default();
    flagged_long_run_weeks(plan, &away, intent)
}

/// `leaf`'s zone, from its label and intensity alone: REST by intensity; STRIDE or HILL by a
/// `stride`/`hill` label substring (AC 10); else the zone its label names, E for a step whose label
/// names none.
pub fn leaf_zone(leaf: &LeafStep) -> Zone {
    workout_zones::leaf_zone(leaf)
}

/// The zone a workout of `steps` is shown in: its hardest labelled zone, else E; strides alone leave
/// an easy run easy.
pub fn main_zone(steps: &[StepNode]) -> Zone {
    let doc = WorkoutDoc {
        steps: steps.to_vec(),
    };
    let zones: Vec<Zone> = doc.leaves().iter().map(leaf_zone).collect();
    main_zone_of(&zones)
}

/// The hardest of `zones` a workout is shown in, I first, then R, T, sub-T and M; E when none of them
/// is there.
pub fn main_zone_of(zones: &[Zone]) -> Zone {
    workout_zones::main_zone_of(zones)
}

/// `leaf`'s zone read from its pace: REST, STRIDE or HILL as `leaf_zone` reads them, else the `bands`
/// band whose midpoint is nearest the leaf's pace, E without bands or pace.
pub fn leaf_zone_with_bands(leaf: &LeafStep, bands: Option<&MethodBands>) -> Zone {
    workout_zones::leaf_zone_with_bands(leaf, bands)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn folder(start: Option<NaiveDate>) -> FolderSnapshot {
        FolderSnapshot {
            id: 7,
            name: "Plan".to_string(),
            start_date: start,
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        }
    }

    /// Kotlin's `groupBy` keeps each zone where the steps first reach it, and `values.sum()` folds in
    /// that order. These three volumes are order-sensitive in `f64`, so a hash-ordered map would
    /// change the sum's last digit from map to map (and launch to launch).
    #[test]
    fn zone_volumes_keep_step_order_and_sum_deterministically() {
        use crate::rule_fixtures::{easy_mi, plan, r_rep, t_rep, workout};
        use crate::workout_model::StepNode;
        let steps = vec![
            StepNode::Leaf(easy_mi(0.5, crate::workout_model::step_labels::EASY)),
            StepNode::Leaf(t_rep(0.7)),
            StepNode::Leaf(r_rep(1.0)),
        ];
        let [e, t, r] = [
            easy_mi(0.5, "").distance_m.unwrap(),
            t_rep(0.7).distance_m.unwrap(),
            r_rep(1.0).distance_m.unwrap(),
        ];
        let in_step_order = 0.0 + e + t + r;
        let other_orders = [[e, r, t], [t, e, r], [t, r, e], [r, e, t], [r, t, e]];
        assert!(other_orders
            .iter()
            .any(|[a, b, c]| (0.0 + a + b + c).to_bits() != in_step_order.to_bits()));
        for _ in 0..64 {
            let analysed = plan(
                &[workout(1, 2, steps.clone(), "Mixed")],
                crate::rule_fixtures::danjels(),
                None,
            );
            let classified = &analysed.workouts[0];
            assert_eq!(
                vec![Zone::E, Zone::T, Zone::R],
                classified
                    .zone_distance_m
                    .keys()
                    .copied()
                    .collect::<Vec<_>>()
            );
            assert_eq!(
                in_step_order.to_bits(),
                classified.zone_distance_m.values().kotlin_sum().to_bits()
            );
        }
    }

    /// Mirrors `WorkoutClassifierCommonTest.kt`.
    #[test]
    fn race_dates_and_negative_days_classify_consistently() {
        let start = d(2027, 3, 1);
        let race = d(2027, 3, 8);
        let workouts = vec![
            PlanWorkout {
                id: 1,
                folder_id: 7,
                day: -1,
                name: "Easy".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 2,
                folder_id: 7,
                day: 7,
                name: "Race day".to_string(),
                description: None,
                doc: None,
            },
            PlanWorkout {
                id: 3,
                folder_id: 7,
                day: 8,
                name: "Easy".to_string(),
                description: None,
                doc: None,
            },
        ];
        let plan = classify(
            &folder(Some(start)),
            &workouts,
            &TrainingMethod::Daniels(Default::default()),
            Some(race),
            &labelled_paces(&workouts),
            None,
            false,
            DistanceUnit::MI,
            false,
        );

        assert_eq!(
            vec![d(2027, 2, 28), race, d(2027, 3, 9)],
            plan.workouts.iter().map(|cw| cw.date).collect::<Vec<_>>()
        );
        assert_eq!(
            vec![-1, 1, 1],
            plan.workouts
                .iter()
                .map(|cw| cw.week_index)
                .collect::<Vec<_>>()
        );
        assert_eq!(WorkoutKind::Race, plan.workouts[1].kind);
    }

    #[test]
    fn a_generated_race_week_never_gets_a_fallback_long_run() {
        let start = d(2027, 3, 1);
        let race = d(2027, 3, 7);
        let workouts: Vec<PlanWorkout> = (0..3)
            .map(|day| {
                let step = LeafStep::new(
                    Some("Easy"),
                    None,
                    Some((day + 1) as f64 * 1000.0),
                    Some(DistanceUnit::KM),
                    None,
                    StepIntensity::Active,
                );
                PlanWorkout {
                    id: day as i64,
                    folder_id: 7,
                    day,
                    name: "Easy".to_string(),
                    description: None,
                    doc: Some(WorkoutDoc {
                        steps: vec![StepNode::Leaf(step)],
                    }),
                }
            })
            .collect();
        let folder = folder(Some(start));
        let method = TrainingMethod::Daniels(Default::default());
        let paces = labelled_paces(&workouts);

        let generated = classify(
            &folder,
            &workouts,
            &method,
            Some(race),
            &paces,
            None,
            false,
            DistanceUnit::MI,
            false,
        );
        assert_eq!(
            vec![WorkoutKind::Easy; 3],
            generated
                .workouts
                .iter()
                .map(|cw| cw.kind)
                .collect::<Vec<_>>()
        );
        let external = classify(
            &folder,
            &workouts,
            &method,
            Some(race),
            &paces,
            None,
            true,
            DistanceUnit::MI,
            false,
        );
        assert_eq!(
            vec![WorkoutKind::Easy, WorkoutKind::Easy, WorkoutKind::Long],
            external
                .workouts
                .iter()
                .map(|cw| cw.kind)
                .collect::<Vec<_>>()
        );
    }
}
