//! §6 rules 3 (per-session caps), 4 (no I work before the taper), 6 (quality days) and the
//! threshold check — rules/QualityRules.kt.

use crate::num::KotlinSum;
use chrono::Duration;

use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::anchor::{self, AnchorSource};
use crate::calendar_math;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::SECONDS_PER_MINUTE;
use crate::date_format::format_short_date;
use crate::decimal_format::format_decimal;
use crate::hard_days::WorkoutKind;
use crate::plan_workout::PlanWorkout;
use crate::rule::Rule;
use crate::rule_draft::{self, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::suggestion_action::SuggestionAction;
use crate::threshold_basis::ThresholdBasis;
use crate::time_format::{count_of, format_pace};
use crate::training_method::{MethodId, TrainingMethod};
use crate::vdot::{self, ZonePoint};
use crate::volume_math::VOLUME_EPSILON;
use crate::workout_classifier;
use crate::workout_model::{step_labels, LeafStep, RepeatBlock, StepNode, WorkoutDoc, Zone};

// Weeks before race week in which rule 4 allows no I work.
const NO_INTERVAL_WEEKS: i32 = 3;

// Above this many rep-count combinations, rule 3 stops trying them all and cuts block by block instead.
const MAX_REP_COMBINATIONS: i64 = 1024;

// Compared value of a rule 4 advisory given for want of a labelled T pace.
const NO_T_PACE: &str = "no T pace";

// A threshold setting within this many sec/mi of the anchor's T pace is close enough to leave alone.
const THRESHOLD_TOLERANCE_SEC_PER_MI: f64 = 1.0;

// Anchors recorded as activities, the only ones that may change the athlete's threshold setting.
const WRITABLE_ANCHOR_SOURCES: [AnchorSource; 2] = [AnchorSource::Race, AnchorSource::HardEffort];

const PHASE_CITATION: &str = "Daniels' Running Formula ch. 13 (R, then I mid-block, then T and race pace last; no VO2max peak right before the taper)";
const THRESHOLD_CITATION: &str =
    "Daniels' Running Formula ch. 5 (threshold pace read from the VDOT tables)";

/// Rules 3, 4 and 6 and the threshold check.
pub struct QualityRules;

impl QualityRules {
    /// Rule 3: a session from today over a per-session zone cap of its week's distance (AC 50-53; caps are per
    /// session, so two compliant sessions never add up, AC 51) or over the threshold-time cap (AC 54) keeps its
    /// repeats but at the most reps that comply, at least one. Races are exempt (AC 55).
    pub fn rule3(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let method = &plan.method;
        plan.workouts
            .iter()
            .filter(|w| {
                w.kind != WorkoutKind::Race && w.date >= input.today && w.workout.doc.is_some()
            })
            .filter_map(|session| {
                let week_distance = Self::week_distance(plan, session.week_index);
                let zones_over = Self::zones_over_cap(method, session, week_distance);
                let time_over = Self::over_threshold_time(method, session);
                if zones_over.is_empty() && !time_over {
                    return None;
                }
                let mut problems: Vec<String> = zones_over
                    .iter()
                    .map(|zone| {
                        let cap = Self::cap_of(method, *zone);
                        format!(
                            "zone {} work is {}% of the week's distance, above the {}% per-session cap",
                            Self::zone_name(*zone),
                            rule_draft::percentage_above_limit(
                                Self::zone_distance(session, *zone) / week_distance,
                                cap,
                            ),
                            rule_draft::whole_percent(cap),
                        )
                    })
                    .collect();
                if time_over {
                    let threshold_zone = method.threshold_zone();
                    problems.push(format!(
                        "{} min at zone {} pace is above the {} min per-session cap",
                        Self::minutes(
                            session
                                .zone_time_sec
                                .get(&threshold_zone)
                                .copied()
                                .expect("a threshold time when its cap is over"),
                        ),
                        Self::zone_name(threshold_zone),
                        Self::minutes(method.threshold_max_sec_per_session() as f64),
                    ));
                }
                let mut over_zones = zones_over.clone();
                if time_over {
                    over_zones.push(method.threshold_zone());
                }
                let after_steps = Self::fewer_reps(plan, session, week_distance, &over_zones);
                let Some(after_steps) = after_steps else {
                    // No rep count fits the caps, so there is no edit to offer: say what to change instead.
                    let mut caps: Vec<String> = zones_over
                        .iter()
                        .map(|zone| {
                            format!(
                                "zone {} at most {}% of the week",
                                Self::zone_name(*zone),
                                rule_draft::whole_percent(Self::cap_of(method, *zone)),
                            )
                        })
                        .collect();
                    if time_over {
                        caps.push(format!(
                            "at most {} min at zone {}",
                            Self::minutes(method.threshold_max_sec_per_session() as f64),
                            Self::zone_name(method.threshold_zone()),
                        ));
                    }
                    let problems_joined = problems.join("; ");
                    let caps_joined = caps.join("; ");
                    // The violation and caps too, so a rejection does not hide a changed breach.
                    let mut compared = vec![
                        session.workout.id.to_string(),
                        session.date.to_string(),
                        format_decimal(week_distance).expect("a finite week distance"),
                    ];
                    compared.extend(problems);
                    compared.extend(caps);
                    return Some(RuleDraft {
                        date: Some(session.date),
                        subject: Some(session.clone()),
                        ..RuleDraft::new(
                            &RuleIds::rule(3),
                            &format!(
                                "The session on {}: {}. Shorten its work to fit the cap.",
                                format_short_date(session.date),
                                problems_joined,
                            ),
                            Self::caps_citation(method),
                            None,
                            None,
                            Some(problems_joined.as_str()),
                            Some(caps_joined.as_str()),
                            None,
                            compared,
                        )
                    });
                };
                Some(RuleDraft::new(
                    &RuleIds::rule(3),
                    &format!(
                        "{}: run fewer repeats.",
                        Self::uppercase_first(&problems.join("; ")),
                    ),
                    Self::caps_citation(method),
                    Some(session.clone()),
                    Some(after_steps),
                    None,
                    None,
                    None,
                    vec![format_decimal(week_distance).expect("a finite week distance")],
                ))
            })
            .collect()
    }

    /// Rule 4 (Daniels, with a race date): I work in the three weeks before race week is re-paced to the plan's own
    /// T pace (AC 56). When no step of the plan is labelled T there is no T pace to write, so each such session gets
    /// an advisory with no edit instead. A plan without a race, even one holding a workout named a race, has none
    /// (SPEC AC 183).
    pub fn rule4(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        if !input.plan_intent.plan_type.has_race() {
            return Vec::new();
        }
        let Some(race_date) = input.race_date else {
            return Vec::new();
        };
        let Some(start) = plan.folder.start_date else {
            return Vec::new();
        };
        if !Rule::R4.applies_to(plan.method.id()) {
            return Vec::new();
        }
        let t = plan.paces.get(&Zone::T).copied();
        let race_week = calendar_math::week_index_from(start, race_date);
        let weeks = (race_week - NO_INTERVAL_WEEKS)..race_week;
        // The label names the work kind in the derived title, so an `I` rep at T pace becomes a `T` rep.
        let repaced = |leaf: &LeafStep| -> LeafStep {
            if workout_classifier::leaf_zone(leaf) != Zone::I {
                leaf.clone()
            } else if leaf.has_label(step_labels::I) {
                LeafStep {
                    label: Some(step_labels::T.to_string()),
                    pace: t,
                    ..leaf.clone()
                }
            } else {
                LeafStep {
                    pace: t,
                    ..leaf.clone()
                }
            }
        };
        plan.workouts
            .iter()
            .filter(|w| {
                weeks.contains(&w.week_index)
                    && w.kind != WorkoutKind::Race
                    && w.date >= input.today
                    && w.zone_distance_m.contains_key(&Zone::I)
            })
            .filter_map(|session| {
                let steps = &session.workout.doc.as_ref()?.steps;
                // Without a labelled T pace there is nothing to write: the session gets the advice alone.
                let after_steps = t.map(|_| {
                    steps
                        .iter()
                        .map(|node| match node {
                            StepNode::Leaf(leaf) => StepNode::Leaf(repaced(leaf)),
                            StepNode::Repeat(block) => StepNode::Repeat(RepeatBlock {
                                steps: block.steps.iter().map(&repaced).collect(),
                                ..block.clone()
                            }),
                        })
                        .collect()
                });
                let mut compared = vec![race_date.to_string()];
                if t.is_none() {
                    compared.push(NO_T_PACE.to_string());
                }
                Some(RuleDraft::new(
                    &RuleIds::rule(4),
                    &format!(
                        "Interval (I) work within three weeks of race week peaks VO2max too late: run these reps at T pace instead.{}",
                        if t.is_none() {
                            " The plan labels no T pace to write, so re-pace them by hand."
                        } else {
                            ""
                        },
                    ),
                    PHASE_CITATION,
                    Some(session.clone()),
                    after_steps,
                    None,
                    None,
                    Some(&race_date.to_string()),
                    compared,
                ))
            })
            .collect()
    }

    /// Rule 6: in each week, the quality sessions (T or I for Daniels, sub-T for Singles) after the method's weekly
    /// allowance for the athlete's run count each become easy running of equal duration (AC 58, 59). Races are exempt.
    pub fn rule6(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(plan) = input.plan.as_ref() else {
            return Vec::new();
        };
        let method = &plan.method;
        let allowed = method.max_quality_sessions_per_week(input.runs_per_week);
        (0..plan.week_count())
            .flat_map(|i| {
                let week_start =
                    plan.folder.start_date.map(|d| d + Duration::weeks(i as i64));
                let mut week = plan.week(i);
                week.sort_by_key(|w| (w.date, w.workout.id));
                week.into_iter()
                    .filter(|w| {
                        w.kind != WorkoutKind::Race
                            && w.zone_distance_m
                                .keys()
                                .any(|z| Self::is_quality_zone(method, *z))
                    })
                    .skip(allowed.max(0) as usize)
                    .filter(|w| w.date >= input.today && w.workout.doc.is_some())
                    // `move`: every capture (`week_start`, the references, `allowed`) is Copy.
                    .map(move |session| {
                        let after_steps =
                            vec![StepNode::Leaf(rule_draft::easy_of_equal_duration(
                                plan, &session,
                            ))];
                        // Kotlin's `weekStart.toString()` reads "null" for a folder without a start date.
                        let group_key = week_start
                            .map(|d| d.to_string())
                            .unwrap_or_else(|| "null".to_string());
                        RuleDraft {
                            group_key: Some(group_key),
                            ..RuleDraft::new(
                                &RuleIds::rule(6),
                                &format!(
                                    "More than {} this week at {} runs a week: run this one easy for the same time.",
                                    count_of(allowed as i64, "quality session"),
                                    input.runs_per_week,
                                ),
                                Self::quality_days_citation(method),
                                Some(session),
                                Some(after_steps),
                                None,
                                None,
                                None,
                                vec![allowed.to_string(), input.runs_per_week.to_string()],
                            )
                        }
                    })
            })
            .collect()
    }

    /// One card when the athlete's threshold pace setting is missing or more than a second per mile off the anchor
    /// VDOT's T pace (AC 61); skipped without an anchor. It shows its [`ThresholdBasis`] (SPEC AC 87) and can be
    /// accepted only when its anchor is a race or marked hard effort and a Run sport-settings record exists to
    /// write to (SPEC AC 91); a hand-entered result never changes the setting. The anchor is within the lookback
    /// window by construction (`AnchorSelector.candidates`). Its pace figures carry no unit: the screen shows them
    /// in the user's display unit.
    pub fn threshold(input: &AnalysisInput) -> Vec<RuleDraft> {
        let Some(vdot) = input.anchor_vdot else {
            return Vec::new();
        };
        let t = vdot::pace_sec_per_mi(vdot, ZonePoint::T);
        let setting = input.threshold_pace_setting;
        if let Some(setting) = setting {
            if (t - setting).abs() <= THRESHOLD_TOLERANCE_SEC_PER_MI {
                return Vec::new();
            }
        }
        let current = setting
            .map(|s| format_pace(s) + "/mi")
            .unwrap_or_else(|| "not set".to_string());
        let proposed = format_pace(t) + "/mi";
        let anchor = input.anchor.as_ref();
        let basis = anchor.map(|a| {
            let normalised = anchor::normalise(a);
            ThresholdBasis {
                anchor_name: input
                    .anchor_name
                    .clone()
                    .unwrap_or_else(|| a.source.label().to_string()),
                anchor_date: a.date,
                distance_m: normalised.distance_m,
                time_sec: normalised.time_sec.round() as i32,
                vdot,
                t_pace_sec_per_mi: t,
                plan_t_pace: input
                    .plan
                    .as_ref()
                    .and_then(|p| p.paces.get(&Zone::T).copied()),
                setting_sec_per_mi: setting,
            }
        });
        let write = match (anchor, input.threshold_settings_id) {
            (Some(a), Some(settings_id)) if WRITABLE_ANCHOR_SOURCES.contains(&a.source) => {
                Some(SuggestionAction::WriteThreshold {
                    settings_id,
                    t_pace_sec_per_mi: t,
                    anchor: a.clone(),
                    setting_sec_per_mi: setting,
                    anchor_folder_id: input.threshold_anchor_folder_id,
                })
            }
            _ => None,
        };
        vec![RuleDraft {
            action: write,
            threshold: basis,
            ..RuleDraft::new(
                RuleIds::THRESHOLD,
                "The Run threshold pace setting does not match the T pace of the anchor VDOT.",
                THRESHOLD_CITATION,
                None,
                None,
                Some(current.as_str()),
                Some(proposed.as_str()),
                None,
                vec![current.clone(), proposed.clone()],
            )
        }]
    }

    /// Whether `session` keeps the method's per-session caps for its week of `plan`, as rule 3 judges them
    /// (AC 50–54).
    pub fn within_caps(plan: &AnalysedPlan, session: &ClassifiedWorkout) -> bool {
        Self::zones_over_cap(
            &plan.method,
            session,
            Self::week_distance(plan, session.week_index),
        )
        .is_empty()
            && !Self::over_threshold_time(&plan.method, session)
    }

    fn week_distance(plan: &AnalysedPlan, week: i32) -> f64 {
        plan.week(week)
            .iter()
            .map(|w| w.zone_distance_m.values().kotlin_sum())
            .kotlin_sum()
    }

    fn zone_distance(session: &ClassifiedWorkout, zone: Zone) -> f64 {
        session.zone_distance_m.get(&zone).copied().unwrap_or(0.0)
    }

    fn cap_of(method: &TrainingMethod, zone: Zone) -> f64 {
        *method
            .session_zone_caps()
            .get(&zone)
            .expect("an over-cap zone has a cap in the method's map")
    }

    fn zones_over_cap(
        method: &TrainingMethod,
        session: &ClassifiedWorkout,
        week_distance: f64,
    ) -> Vec<Zone> {
        let mut zones: Vec<Zone> = method
            .session_zone_caps()
            .iter()
            .filter(|(zone, cap)| {
                Self::zone_distance(session, **zone) > **cap * week_distance + VOLUME_EPSILON
            })
            .map(|(zone, _)| *zone)
            .collect();
        // Kotlin's `mapOf` keeps its pairs in source order (T, I, R), which the rule's problem and cap lists
        // quote in; a HashMap does not, so sort by declaration order, which reproduces it for the caps the
        // two methods define.
        zones.sort_by_key(|z| *z as usize);
        zones
    }

    fn over_threshold_time(method: &TrainingMethod, session: &ClassifiedWorkout) -> bool {
        (session
            .zone_time_sec
            .get(&method.threshold_zone())
            .copied()
            .unwrap_or(0.0))
            > method.threshold_max_sec_per_session() as f64 + VOLUME_EPSILON
    }

    /// `session`'s steps with the repeat blocks holding `zones` work cut to the rep counts (at least one each)
    /// that bring the session within its caps (the week's distance shrinking with it) while keeping the most
    /// volume; null when no rep counts do. Up to [`MAX_REP_COMBINATIONS`] combinations every one is tried, so
    /// one block is never cut further than the caps need; beyond that, rep counts come from imported workouts
    /// and could be huge, so every block starts at one rep and each in turn gets back the most reps that fit by
    /// binary search, keeping the work bounded.
    fn fewer_reps(
        plan: &AnalysedPlan,
        session: &ClassifiedWorkout,
        week_distance: f64,
        zones: &[Zone],
    ) -> Option<Vec<StepNode>> {
        let steps = session
            .workout
            .doc
            .as_ref()
            .expect("rule 3 only edits encoded sessions")
            .steps
            .clone();
        let blocks: Vec<usize> = steps
            .iter()
            .enumerate()
            .filter(|(_, node)| {
                matches!(node, StepNode::Repeat(block) if block.steps.iter().any(|leaf| zones.contains(
                    &workout_classifier::leaf_zone(leaf),
                )))
            })
            .map(|(i, _)| i)
            .collect();
        if !blocks
            .iter()
            .any(|&i| matches!(&steps[i], StepNode::Repeat(block) if block.reps > 1))
        {
            return None;
        }

        let mut search = RepSearch {
            plan,
            session,
            week_distance,
            steps,
            blocks,
            best: None,
            best_volume: f64::NEG_INFINITY,
        };

        let mut combinations: i64 = 1;
        for &i in &search.blocks {
            let reps = match &search.steps[i] {
                StepNode::Repeat(block) => block.reps as i64,
                StepNode::Leaf(_) => unreachable!("a block index names a repeat block"),
            };
            combinations = (combinations * reps).min(MAX_REP_COMBINATIONS + 1);
        }
        if combinations > MAX_REP_COMBINATIONS {
            // Start every block at one rep; if even that does not fit, nothing does. Then give each block in
            // turn back the most reps that still fit, so no block can take another rep at the end and none is
            // cut needlessly.
            let mut current = search
                .blocks
                .iter()
                .fold(search.steps.clone(), |acc, &i| search.with_reps(&acc, i, 1));
            search.fit(&current)?;
            for &i in &search.blocks {
                // Fewer reps never add work, so the fitting rep counts of one block are a prefix from 1.
                let mut low = 2;
                let mut high = match &search.steps[i] {
                    StepNode::Repeat(block) => block.reps,
                    StepNode::Leaf(_) => unreachable!("a block index names a repeat block"),
                };
                while low <= high {
                    let mid = (low + high) / 2;
                    let candidate = search.with_reps(&current, i, mid);
                    if candidate != search.steps && search.fit(&candidate).is_some() {
                        current = candidate;
                        low = mid + 1;
                    } else {
                        high = mid - 1;
                    }
                }
            }
            return Some(current);
        }

        let initial = search.steps.clone();
        search.visit(0, initial);
        search.best
    }

    fn reclassified(
        plan: &AnalysedPlan,
        session: &ClassifiedWorkout,
        steps: &[StepNode],
    ) -> ClassifiedWorkout {
        let workout = PlanWorkout {
            doc: Some(WorkoutDoc {
                steps: steps.to_vec(),
            }),
            ..session.workout.clone()
        };
        let analysed = workout_classifier::classify(
            &plan.folder,
            std::slice::from_ref(&workout),
            &plan.method,
            None,
            &plan.paces,
            None,
            false,
            plan.distance_unit,
            plan.walks_counted,
        );
        analysed
            .workouts
            .first()
            .expect("a single workout classifies to itself")
            .clone()
    }

    fn minutes(seconds: f64) -> String {
        format_decimal(seconds / SECONDS_PER_MINUTE as f64).expect("a finite minute count")
    }

    fn caps_citation(method: &TrainingMethod) -> &'static str {
        match method.id() {
            MethodId::Daniels => "Daniels' Running Formula ch. 4 (T, I and R volume capped per single workout as a share of weekly mileage; about 30 minutes of threshold work at most)",
            MethodId::Singles => "Copeland, The Norwegian Singles Method ch. 4 (sub-threshold sessions kept to a fixed amount of work)",
        }
    }

    fn quality_days_citation(method: &TrainingMethod) -> &'static str {
        match method.id() {
            MethodId::Daniels => "Daniels' Running Formula ch. 13 (quality days need recovery between them; one a week here)",
            MethodId::Singles => "Copeland, The Norwegian Singles Method ch. 3 (two sub-threshold days, a third only with six or more runs)",
        }
    }

    fn is_quality_zone(method: &TrainingMethod, zone: Zone) -> bool {
        match method.id() {
            MethodId::Daniels => matches!(zone, Zone::T | Zone::I),
            MethodId::Singles => zone == Zone::SubT,
        }
    }

    /// A zone as Kotlin's enum `toString` spells it in a rule's problem and cap text.
    fn zone_name(zone: Zone) -> &'static str {
        match zone {
            Zone::E => "E",
            Zone::M => "M",
            Zone::T => "T",
            Zone::I => "I",
            Zone::R => "R",
            Zone::SubT => "SUB_T",
            Zone::Stride => "STRIDE",
            Zone::Hill => "HILL",
            Zone::Rest => "REST",
        }
    }

    /// Kotlin's `String.replaceFirstChar(Char::uppercase)`.
    fn uppercase_first(text: &str) -> String {
        let mut chars = text.chars();
        match chars.next() {
            Some(c) => c.to_uppercase().collect::<String>() + chars.as_str(),
            None => String::new(),
        }
    }
}

/// The state of [`QualityRules::fewer_reps`]'s search: its local `fit`, `withReps` and `visit`, with the best
/// fitting candidate found so far. `visit` recurses, so it cannot be a closure.
struct RepSearch<'a> {
    plan: &'a AnalysedPlan,
    session: &'a ClassifiedWorkout,
    week_distance: f64,
    steps: Vec<StepNode>,
    blocks: Vec<usize>,
    best: Option<Vec<StepNode>>,
    best_volume: f64,
}

impl RepSearch<'_> {
    /// `candidate` reclassified, when its zone volumes and threshold time keep the session within its caps.
    fn fit(&self, candidate: &[StepNode]) -> Option<ClassifiedWorkout> {
        let cut = QualityRules::reclassified(self.plan, self.session, candidate);
        let week = self.week_distance - self.session.zone_distance_m.values().kotlin_sum()
            + cut.zone_distance_m.values().kotlin_sum();
        if QualityRules::zones_over_cap(&self.plan.method, &cut, week).is_empty()
            && !QualityRules::over_threshold_time(&self.plan.method, &cut)
        {
            Some(cut)
        } else {
            None
        }
    }

    /// `current` with the repeat block `i` at `reps`.
    fn with_reps(&self, current: &[StepNode], i: usize, reps: i32) -> Vec<StepNode> {
        let mut out = current.to_vec();
        match &mut out[i] {
            StepNode::Repeat(block) => block.reps = reps,
            StepNode::Leaf(_) => unreachable!("a block index names a repeat block"),
        }
        out
    }

    /// Try every rep-count combination from block `k` on, keeping the one that fits with the most volume.
    fn visit(&mut self, k: usize, current: Vec<StepNode>) {
        if k == self.blocks.len() {
            let cut = if current == self.steps {
                None
            } else {
                self.fit(&current)
            };
            if let Some(cut) = cut {
                if cut.volume > self.best_volume + VOLUME_EPSILON {
                    self.best = Some(current);
                    self.best_volume = cut.volume;
                }
            }
            return;
        }
        let i = self.blocks[k];
        let reps = match &self.steps[i] {
            StepNode::Repeat(block) => block.reps,
            StepNode::Leaf(_) => unreachable!("a block index names a repeat block"),
        };
        for r in (1..=reps).rev() {
            let next = self.with_reps(&current, i, r);
            self.visit(k + 1, next);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::constants::METERS_PER_MILE;
    use crate::folder_snapshot::FolderSnapshot;
    use crate::plan_intent::PlanIntent;
    use crate::plan_workout::PlanWorkout;
    use crate::revisable::Revisable;
    use crate::rule_fixtures;
    use crate::rules_engine;
    use crate::suggestion::Suggestion;
    use crate::training_method::{DanielsMethod, TrainingMethod};
    use crate::workout_model::{DistanceUnit, LeafStep, PaceBand, StepIntensity};
    use chrono::NaiveDate;
    use std::collections::{BTreeMap, BTreeSet};

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn interval(id: i64, day: i32) -> PlanWorkout {
        PlanWorkout {
            id,
            folder_id: 10,
            day,
            name: "Intervals".to_string(),
            description: None,
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some(step_labels::I),
                    None,
                    Some(METERS_PER_MILE),
                    Some(DistanceUnit::MI),
                    None,
                    StepIntensity::Active,
                ))],
            }),
        }
    }

    fn analyse(input: AnalysisInput, rule_id: &str) -> Vec<Suggestion> {
        rules_engine::analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == rule_id)
            .collect()
    }

    fn single<T>(items: Vec<T>) -> T {
        let mut items = items.into_iter();
        let first = items.next().expect("exactly one item");
        assert!(items.next().is_none(), "more than one item");
        first
    }

    /// The distance `s`'s single after-leaf carries, in meters, as the Kotlin `distance`.
    fn distance(s: &Suggestion) -> f64 {
        single(rule_fixtures::after_leaves(s))
            .distance_m
            .expect("a distance")
    }

    /// The reps of `s`'s single after repeat block, as the Kotlin `reps`.
    fn reps(s: &Suggestion) -> i32 {
        let steps = s
            .after
            .as_ref()
            .expect("an after")
            .steps
            .clone()
            .expect("steps");
        single(
            steps
                .into_iter()
                .filter_map(|node| match node {
                    StepNode::Repeat(block) => Some(block),
                    _ => None,
                })
                .collect::<Vec<_>>(),
        )
        .reps
    }

    /// The quality rule ids tests 36 and 41 check are absent, as the Kotlin `qualityRules`.
    fn quality_rules() -> Vec<String> {
        vec![RuleIds::rule(3), RuleIds::rule(4), RuleIds::rule(6)]
    }

    /// A Daniels week of a 5 mi easy, [session], a 5 mi easy and an 8 mi long run, as the Kotlin
    /// `weekWith`.
    fn week_with(session: Vec<StepNode>) -> AnalysedPlan {
        rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, session, "Run 2"),
                rule_fixtures::workout(
                    3,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        )
    }

    /// A three-workout plan whose T session is [percent] of a 10 mi week, returning its single rule-3
    /// suggestion, as the Kotlin `qualityWorkShare`.
    fn quality_work_share(percent: f64) -> Suggestion {
        let total = 10.0;
        let work = total * percent / 100.0;
        let easy = (total - work) / 2.0;
        let analysed = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    1,
                    vec![StepNode::Leaf(rule_fixtures::t_rep(work))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        easy,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    5,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        easy,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        single(analyse(
            rule_fixtures::input(Some(analysed), rule_fixtures::start()),
            &RuleIds::rule(3),
        ))
    }

    /// Mirrors `QualityRulesCommonTest.kt`'s `race taper advises repacing interval work only in the three
    /// weeks before race week`.
    #[test]
    fn race_taper_advises_repacing_interval_work_only_in_the_three_weeks_before_race_week() {
        let start = d(2027, 3, 1);
        let race = d(2027, 3, 29);
        let workouts = vec![interval(1, 0), interval(2, 7), interval(3, 28)];
        let folder = FolderSnapshot {
            id: 10,
            name: "Plan".to_string(),
            start_date: Some(start),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        let method = TrainingMethod::Daniels(DanielsMethod::default());
        let paces = workout_classifier::labelled_paces(&workouts);
        let plan = workout_classifier::classify(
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
            race_date: Some(race),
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
        let ids: Vec<i64> = QualityRules::rule4(&input)
            .iter()
            .filter_map(|draft| draft.target.as_ref())
            .map(|target| target.workout.id)
            .collect();
        assert_eq!(vec![2], ids);
        let later = AnalysisInput {
            today: d(2027, 3, 9),
            ..input.clone()
        };
        assert!(QualityRules::rule4(&later).is_empty());
    }

    #[test]
    fn a_daniels_session_with_t_above_10_percent_of_its_week_gets_fewer_reps_ac_50() {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    1,
                    rule_fixtures::session(3, rule_fixtures::t_rep(1.0)),
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let s = single(analyse(
            rule_fixtures::input(Some(plan), rule_fixtures::start()),
            &RuleIds::rule(3),
        ));

        assert_eq!(Some(2), s.target_workout_id);
        assert!(s.reason.to_lowercase().contains("zone t"), "{}", s.reason);
        assert_eq!(2, reps(&s));
    }

    #[test]
    fn two_t_sessions_each_within_10_percent_but_over_it_together_give_no_rule_3_suggestion_ac_51()
    {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        8.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    1,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    3,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    4,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        8.0,
                        step_labels::EASY,
                    ))],
                    "Run 4",
                ),
                rule_fixtures::workout(
                    5,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 5",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let week = plan.week_volume(0);
        assert!(rule_fixtures::mi(4.0) > 0.10 * week && rule_fixtures::mi(2.0) <= 0.10 * week);

        assert!(analyse(
            rule_fixtures::input(Some(plan), rule_fixtures::start()),
            &RuleIds::rule(3)
        )
        .is_empty());
    }

    #[test]
    fn rule_3_reasons_round_zone_shares_to_whole_percentages_except_when_that_would_hide_the_breach(
    ) {
        let ordinary = quality_work_share(12.12);
        let near_limit = quality_work_share(10.04);

        assert!(
            ordinary
                .reason
                .contains("12% of the week's distance, above the 10% per-session cap"),
            "{}",
            ordinary.reason
        );
        assert!(
            near_limit
                .reason
                .contains("10.1% of the week's distance, above the 10% per-session cap"),
            "{}",
            near_limit.reason
        );
    }

    #[test]
    fn a_daniels_session_with_i_above_8_percent_of_its_week_gets_a_rule_3_suggestion_naming_zone_i_ac_52(
    ) {
        let s = single(analyse(
            rule_fixtures::input(
                Some(week_with(rule_fixtures::session(
                    4,
                    rule_fixtures::i_rep(1.0),
                ))),
                rule_fixtures::start(),
            ),
            &RuleIds::rule(3),
        ));

        assert!(s.reason.to_lowercase().contains("zone i"), "{}", s.reason);
    }

    #[test]
    fn a_daniels_session_with_r_above_5_percent_of_its_week_gets_a_rule_3_suggestion_naming_zone_r_ac_53(
    ) {
        let s = single(analyse(
            rule_fixtures::input(
                Some(week_with(rule_fixtures::session(
                    8,
                    rule_fixtures::r_rep(0.4),
                ))),
                rule_fixtures::start(),
            ),
            &RuleIds::rule(3),
        ));

        assert!(s.reason.to_lowercase().contains("zone r"), "{}", s.reason);
        assert!(!s.reason.to_lowercase().contains("zone i"));
    }

    #[test]
    fn rule_3_keeps_the_most_work_that_fits_the_cap_across_several_repeat_blocks_ac_54() {
        // 4 x 3 min + 3 x 10 min sub-T is 42 min; 3 x 3 + 2 x 10 = 29 min fits, cutting the first block to 1 is not needed.
        fn jog() -> LeafStep {
            LeafStep::new(
                Some(step_labels::JOG),
                Some(60),
                None,
                None,
                Some(rule_fixtures::s_bands().rest),
                StepIntensity::Rest,
            )
        }
        let two_blocks = vec![
            StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: vec![rule_fixtures::sub_t_rep(3), jog()],
            }),
            StepNode::Repeat(RepeatBlock {
                reps: 3,
                steps: vec![rule_fixtures::sub_t_rep(10), jog()],
            }),
        ];
        let singles = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        40,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, two_blocks, "Run 2"),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::LONG,
                    ))],
                    "Run 3",
                ),
            ],
            rule_fixtures::singles(),
            None,
        );
        let s = single(analyse(
            rule_fixtures::input(Some(singles), rule_fixtures::start()),
            &RuleIds::rule(3),
        ));

        let reps: Vec<i32> = s
            .after
            .as_ref()
            .expect("an after")
            .steps
            .clone()
            .expect("steps")
            .into_iter()
            .filter_map(|node| match node {
                StepNode::Repeat(block) => Some(block.reps),
                _ => None,
            })
            .collect();
        assert_eq!(vec![3, 2], reps);
    }

    #[test]
    fn rule_3_cuts_a_session_of_many_large_repeat_blocks_in_bounded_time_ac_50_54() {
        // 10 blocks of 10 x 0.1 mi T: 10^10 rep combinations, so the search must not try them all.
        let jog = LeafStep::new(
            Some(step_labels::JOG),
            Some(60),
            None,
            None,
            Some(rule_fixtures::d_bands().rest),
            StepIntensity::Rest,
        );
        let blocks: Vec<StepNode> = (0..10)
            .map(|_| {
                StepNode::Repeat(RepeatBlock {
                    reps: 10,
                    steps: vec![rule_fixtures::t_rep(0.1), jog.clone()],
                })
            })
            .collect();
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        15.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, blocks, "Run 2"),
                rule_fixtures::workout(
                    3,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        15.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(15.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let (tx, rx) = std::sync::mpsc::channel();
        std::thread::spawn(move || {
            let s = single(analyse(
                rule_fixtures::input(Some(plan), rule_fixtures::start()),
                &RuleIds::rule(3),
            ));
            tx.send(s).expect("send");
        });
        let s = rx
            .recv_timeout(std::time::Duration::from_secs(10))
            .expect("within 10 s");

        assert_eq!(Some(2), s.target_workout_id);
        let t_miles: f64 = rule_fixtures::after_leaves(&s)
            .iter()
            .filter(|leaf| leaf.has_label(step_labels::T))
            .map(|leaf| leaf.distance_m.expect("a distance"))
            .kotlin_sum()
            / METERS_PER_MILE;
        let t_band = rule_fixtures::d_bands().t.expect("a T band");
        assert!(
            t_miles * t_band.mid_sec_per_mi() <= 30.0 * 60.0,
            "{} mi of T",
            t_miles
        );
        // No more cut than the cap needs: one more 0.1 mi rep would break it.
        assert!(
            (t_miles + 0.1) * t_band.mid_sec_per_mi() > 30.0 * 60.0,
            "{} mi of T",
            t_miles
        );
    }

    #[test]
    fn past_the_exhaustive_limit_rule_3_still_cuts_no_block_further_than_the_cap_needs_ac_54() {
        // 4 x 3 min, 3 x 10 min and eight 2 x 1 min sub-T blocks: 3072 combinations, 58 min of sub-T against a 30 min cap.
        fn jog() -> LeafStep {
            LeafStep::new(
                Some(step_labels::JOG),
                Some(60),
                None,
                None,
                Some(rule_fixtures::s_bands().rest),
                StepIntensity::Rest,
            )
        }

        fn block(reps: i32, minutes: i32) -> StepNode {
            StepNode::Repeat(RepeatBlock {
                reps,
                steps: vec![rule_fixtures::sub_t_rep(minutes), jog()],
            })
        }
        let mut session = vec![block(4, 3), block(3, 10)];
        session.extend((0..8).map(|_| block(2, 1)));
        let singles = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        40,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, session, "Run 2"),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::LONG,
                    ))],
                    "Run 3",
                ),
            ],
            rule_fixtures::singles(),
            None,
        );
        let s = single(analyse(
            rule_fixtures::input(Some(singles), rule_fixtures::start()),
            &RuleIds::rule(3),
        ));
        let sub_t: i32 = rule_fixtures::after_leaves(&s)
            .iter()
            .filter(|leaf| leaf.has_label(step_labels::SUB_T))
            .map(|leaf| leaf.duration_sec.expect("a duration"))
            .sum();

        assert_eq!(30 * 60, sub_t);
        let first_reps = s
            .after
            .as_ref()
            .expect("an after")
            .steps
            .clone()
            .expect("steps")
            .into_iter()
            .find_map(|node| match node {
                StepNode::Repeat(block) => Some(block.reps),
                _ => None,
            })
            .expect("a repeat block");
        assert!(first_reps > 1);
    }

    #[test]
    fn more_than_30_minutes_at_threshold_in_one_session_gets_a_rule_3_suggestion_ac_54() {
        let singles = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        40,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, rule_fixtures::singles_session(4, 10), "Run 2"),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::LONG,
                    ))],
                    "Run 3",
                ),
            ],
            rule_fixtures::singles(),
            None,
        );
        let sub_t = single(analyse(
            rule_fixtures::input(Some(singles), rule_fixtures::start()),
            &RuleIds::rule(3),
        ));
        assert_eq!(Some(2), sub_t.target_workout_id);
        assert_eq!(3, reps(&sub_t));

        // Daniels: 4 × 8 min T is far under 10% of a 50 mi week, but 32 min is over the time cap.
        let t_minutes = LeafStep::new(
            Some(step_labels::T),
            Some(8 * 60),
            None,
            None,
            rule_fixtures::d_bands().t,
            StepIntensity::Interval,
        );
        let daniels = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        15.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(2, 1, rule_fixtures::session(4, t_minutes), "Run 2"),
                rule_fixtures::workout(
                    3,
                    3,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        15.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(15.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let t = single(analyse(
            rule_fixtures::input(Some(daniels), rule_fixtures::start()),
            &RuleIds::rule(3),
        ));
        assert_eq!(Some(2), t.target_workout_id);
        assert_eq!(3, reps(&t));
    }

    #[test]
    fn a_rule_3_breach_no_rep_count_can_fix_is_an_advisory_not_a_writable_edit_ac_54_64() {
        fn daniels(work: Vec<StepNode>) -> AnalysedPlan {
            rule_fixtures::plan(
                &[
                    rule_fixtures::workout(
                        1,
                        0,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            15.0,
                            step_labels::EASY,
                        ))],
                        "Run 1",
                    ),
                    rule_fixtures::workout(2, 1, work, "Run 2"),
                    rule_fixtures::workout(
                        3,
                        3,
                        vec![StepNode::Leaf(rule_fixtures::easy_mi(
                            15.0,
                            step_labels::EASY,
                        ))],
                        "Run 3",
                    ),
                    rule_fixtures::workout(
                        4,
                        6,
                        vec![StepNode::Leaf(rule_fixtures::long_mi(15.0))],
                        "Run 4",
                    ),
                ],
                rule_fixtures::danjels(),
                None,
            )
        }
        let long_reps = rule_fixtures::session(
            2,
            LeafStep::new(
                Some(step_labels::T),
                Some(40 * 60),
                None,
                None,
                rule_fixtures::d_bands().t,
                StepIntensity::Interval,
            ),
        );
        let tempo_leaf = LeafStep::new(
            Some(step_labels::T),
            Some(35 * 60),
            None,
            None,
            rule_fixtures::d_bands().t,
            StepIntensity::Interval,
        );

        for work in [long_reps, vec![StepNode::Leaf(tempo_leaf.clone())]] {
            let s = single(analyse(
                rule_fixtures::input(Some(daniels(work)), rule_fixtures::start()),
                &RuleIds::rule(3),
            ));
            assert!(s.target_workout_id.is_none());
            assert!(!s.writable);
            assert!(s.diff().is_empty());
            assert!(
                s.proposed_value
                    .as_deref()
                    .expect("a proposed value")
                    .contains("30 min"),
                "{:?}",
                s.proposed_value
            );
            assert!(s.current_value.is_some());
            assert!(
                s.reason.contains(
                    format_short_date(rule_fixtures::start() + Duration::days(1)).as_str()
                ),
                "{}",
                s.reason
            );
        }

        // 40 min at T, against 35 min at T plus the same distance easy: same week, same session, bigger breach.
        let t = rule_fixtures::d_bands()
            .t
            .expect("a T band")
            .mid_sec_per_mi();
        let shorter = vec![
            StepNode::Leaf(rule_fixtures::easy_mi(5.0 * 60.0 / t, step_labels::EASY)),
            StepNode::Leaf(tempo_leaf.clone()),
        ];
        let longer = vec![StepNode::Leaf(LeafStep {
            duration_sec: Some(40 * 60),
            ..tempo_leaf.clone()
        })];
        let rejected = single(analyse(
            rule_fixtures::input(Some(daniels(shorter.clone())), rule_fixtures::start()),
            &RuleIds::rule(3),
        ))
        .fingerprint;
        assert!(
            (daniels(shorter.clone()).week_volume(0) - daniels(longer.clone()).week_volume(0))
                .abs()
                <= 1e-6
        );
        assert_eq!(
            1,
            analyse(
                AnalysisInput {
                    rejected_fingerprints: BTreeSet::from([rejected]),
                    ..rule_fixtures::input(Some(daniels(longer)), rule_fixtures::start())
                },
                &RuleIds::rule(3)
            )
            .len()
        );
    }

    #[test]
    fn race_workouts_never_produce_rule_3_4_or_6_suggestions_ac_55() {
        fn race(pace: PaceBand) -> Vec<StepNode> {
            vec![StepNode::Leaf(LeafStep::new(
                Some(step_labels::RACE),
                None,
                Some(10000.0),
                Some(DistanceUnit::KM),
                Some(pace),
                StepIntensity::Interval,
            ))]
        }
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    race(rule_fixtures::d_bands().i.expect("an I band")),
                    "Race A",
                ),
                rule_fixtures::workout(
                    3,
                    5,
                    race(rule_fixtures::d_bands().t.expect("a T band")),
                    "Race B",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let result = rules_engine::analyse(&AnalysisInput {
            race_date: Some(rule_fixtures::start() + Duration::days(14)),
            ..rule_fixtures::input(Some(plan), rule_fixtures::start())
        });

        assert!(
            result.iter().all(|s| !quality_rules().contains(&s.rule_id)),
            "{:?}",
            result
        );
    }

    #[test]
    fn i_work_in_the_3_weeks_before_race_week_is_re_paced_to_the_plans_t_pace_ac_56() {
        let mut workouts = vec![
            rule_fixtures::workout(
                1,
                2,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                9,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                29,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 3",
            ),
        ];
        workouts.push(rule_fixtures::workout(
            4,
            4,
            rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
            "Run 4",
        ));
        let plan = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);
        let rule4 = analyse(
            AnalysisInput {
                race_date: Some(rule_fixtures::start() + Duration::days(28)),
                ..rule_fixtures::input(Some(plan), rule_fixtures::start())
            },
            &RuleIds::rule(4),
        );

        let ids: Vec<Option<i64>> = rule4.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2)], ids);
        let s = single(rule4.clone());
        let leaves = rule_fixtures::after_leaves(&s);
        let reps: Vec<&LeafStep> = leaves
            .iter()
            .filter(|leaf| leaf.intensity == StepIntensity::Interval)
            .collect();
        assert!(
            !reps.is_empty()
                && reps
                    .iter()
                    .all(|leaf| leaf.pace == rule_fixtures::d_bands().t)
        );
        // The reps are relabelled too, so the derived title no longer calls them intervals.
        assert!(reps.iter().all(|leaf| leaf.has_label(step_labels::T)));
        assert!(
            s.after
                .as_ref()
                .expect("an after")
                .name
                .contains("Threshold"),
            "{:?}",
            s.after.as_ref().map(|after| after.name.clone())
        );
    }

    #[test]
    fn late_i_work_in_a_plan_with_no_t_labelled_step_gets_an_advisory_with_no_edit() {
        let sessions = vec![
            rule_fixtures::workout(
                1,
                2,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 1",
            ),
            rule_fixtures::workout(
                2,
                9,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 2",
            ),
        ];
        let rule4 = analyse(
            AnalysisInput {
                race_date: Some(rule_fixtures::start() + Duration::days(28)),
                ..rule_fixtures::input(
                    Some(rule_fixtures::plan(
                        &sessions,
                        rule_fixtures::danjels(),
                        None,
                    )),
                    rule_fixtures::start(),
                )
            },
            &RuleIds::rule(4),
        );

        let ids: Vec<Option<i64>> = rule4.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2)], ids);
        let s = single(rule4.clone());
        assert!(s.after.is_none() && !s.writable, "{:?}", rule4);
    }

    #[test]
    fn a_daniels_week_with_more_than_one_t_or_i_session_turns_each_later_one_into_easy_running_of_equal_duration_ac_58(
    ) {
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    4,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let rule6 = analyse(
            rule_fixtures::input(Some(plan.clone()), rule_fixtures::start()),
            &RuleIds::rule(6),
        );

        let ids: Vec<Option<i64>> = rule6.iter().map(|s| s.target_workout_id).collect();
        assert_eq!(vec![Some(2), Some(3)], ids);
        for s in &rule6 {
            let planned: f64 = plan
                .workouts
                .iter()
                .find(|cw| Some(cw.workout.id) == s.target_workout_id)
                .expect("a workout")
                .zone_time_sec
                .values()
                .kotlin_sum();
            assert!(
                (planned
                    - distance(s) / METERS_PER_MILE * rule_fixtures::d_bands().e.mid_sec_per_mi())
                .abs()
                    <= 1e-6
            );
        }
    }

    #[test]
    fn a_singles_week_with_2_sub_t_sessions_or_3_at_6_runs_a_week_gives_no_rule_3_4_or_6_suggestion_ac_59(
    ) {
        fn week(sessions: i32) -> AnalysedPlan {
            let mut workouts = vec![
                rule_fixtures::workout(
                    1,
                    0,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        40,
                        step_labels::EASY,
                    ))],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    9,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::easy_min(
                        60,
                        step_labels::LONG,
                    ))],
                    "Run 9",
                ),
            ];
            workouts.extend((1..=sessions).map(|it| {
                rule_fixtures::workout(
                    (it + 1) as i64,
                    2 * it - 1,
                    rule_fixtures::singles_session(4, 6),
                    &format!("Run {}", it + 1),
                )
            }));
            rule_fixtures::plan(&workouts, rule_fixtures::singles(), None)
        }

        assert!(rules_engine::analyse(&rule_fixtures::input(
            Some(week(2)),
            rule_fixtures::start()
        ))
        .iter()
        .all(|s| !quality_rules().contains(&s.rule_id)));
        assert!(rules_engine::analyse(&AnalysisInput {
            runs_per_week: 6,
            ..rule_fixtures::input(Some(week(3)), rule_fixtures::start())
        })
        .iter()
        .all(|s| !quality_rules().contains(&s.rule_id)));
        assert_eq!(
            1,
            analyse(
                rule_fixtures::input(Some(week(3)), rule_fixtures::start()),
                &RuleIds::rule(6)
            )
            .len()
        );
    }

    #[test]
    fn a_missing_or_more_than_1_s_per_mile_off_threshold_setting_gives_one_advisory_0_5_s_none_ac_61(
    ) {
        let t = vdot::pace_sec_per_mi(rule_fixtures::VDOT, ZonePoint::T);

        fn threshold(setting: Option<f64>) -> Vec<Suggestion> {
            analyse(
                AnalysisInput {
                    anchor_vdot: Some(rule_fixtures::VDOT),
                    threshold_pace_setting: setting,
                    ..rule_fixtures::input(None, rule_fixtures::start())
                },
                RuleIds::THRESHOLD,
            )
        }

        let unset = single(threshold(None));
        assert_eq!(unset.current_value.as_deref(), Some("not set"));
        let t_pace = format!("{}{}", format_pace(t), "/mi");
        assert_eq!(unset.proposed_value.as_deref(), Some(t_pace.as_str()));
        assert!(threshold(Some(t + 0.5)).is_empty());
        assert!(threshold(Some(t + 1.0)).is_empty());
        assert_eq!(1, threshold(Some(t + 1.1)).len());
        assert_eq!(1, threshold(Some(t - 1.1)).len());
        let off = single(threshold(Some(t + 3.0)));
        let off_pace = format!("{}{}", format_pace(t + 3.0), "/mi");
        assert_eq!(off.current_value.as_deref(), Some(off_pace.as_str()));
        assert_eq!(off.proposed_value.as_deref(), Some(t_pace.as_str()));
    }
}
