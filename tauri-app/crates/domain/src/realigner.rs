//! Realigner.kt — re-aligns an applied plan to the athlete as of today.
//!
//! A Race plan is generated again from its first day to its race date; a Base or Maintenance plan is
//! rebuilt from that day, or, after a layoff, has its workouts moved later by whole weeks. Never
//! mutates its input, and the same input always gives the same proposal. Mirrors `Realigner.kt`
//! exactly.
//!
//! Part of the mutually-dependent rules-engine cycle (`RulesEngine` ↔ `RealignRule` ↔ `Realigner`):
//! `propose` calls `RulesEngine.planChecks`, and `RulesEngine.drafts`/`RealignRule.drafts` call back
//! into `Realigner`. The three land together.

use std::cmp::max;
use std::collections::{BTreeMap, BTreeSet, HashMap};

use chrono::{Duration, NaiveDate};

use crate::accepted_deviation::AcceptedDeviation;
use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::away_rule::{self, AwayChange, AwayRule};
use crate::calendar_math::{monday_on_or_before, week_index_from, PLAN_WEEKS_MAX, PLAN_WEEKS_MIN};
use crate::calendar_plan_notes::race_day_note;
use crate::classified_workout::ClassifiedWorkout;
use crate::constants::DAYS_PER_WEEK;
use crate::date_stretch::{days_between_long, DateStretch};
use crate::fingerprint::fingerprint;
use crate::folder_snapshot::FolderSnapshot;
use crate::folder_workout::{folder_workouts, FolderWorkout};
use crate::goal_before_layoff::GoalUpdate;
use crate::goal_move::{for_stretches, NEW_RACE_AFTER_DAYS};
use crate::graded_return;
use crate::hard_days::WorkoutKind;
use crate::layoff_rule::LayoffRule;
use crate::limited_rule::LimitedRule;
use crate::plan_availability;
use crate::plan_deviations::PlanDeviations;
use crate::plan_generator::{self, PREVIEW_FOLDER_ID};
use crate::plan_goal::PlanGoalInput;
use crate::plan_intent::PlanIntent;
use crate::plan_request::PlanRequest;
use crate::plan_request_validator::{self, PlanValidation};
use crate::plan_revision;
use crate::plan_type::PlanType;
use crate::plan_verifier::PlanVerifier;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::ProgressionBasis;
use crate::realign_diff::{realign_diff, DiffWorkout};
use crate::realign_input::{realignable, RealignInput, RealignOption};
use crate::realign_proposal::{RealignProposal, RealignedPlan};
use crate::rule_ids::RuleIds;
use crate::rule_table::RuleCheck;
use crate::rules_engine;
use crate::run_spike_guard;
use crate::volume_format::format_volume;
use crate::volume_math::VOLUME_EPSILON;
use crate::volume_rules;
use crate::workout_model::StepNode;

/// The card's note when the race is too close to realign to (SPEC AC 140).
pub const TOO_CLOSE: &str = "Fewer than 6 weeks to the race: move the race date to realign";

/// Realigns an applied plan to the athlete as of today (SPEC AC 133–148, 228–230).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Realigner;

/// What a realignment builds: the realigned plan or shifted workouts with their intent, the checks
/// it fails, its notes, the away stretches it was built around, the basis it was built from and
/// judged by, the limited spans shifted workouts were moved around, and whether every workout it
/// changes can be written.
struct Built {
    realigned: Option<RealignedPlan>,
    intent: PlanIntent,
    failing: Vec<String>,
    notes: Vec<String>,
    away: Vec<DateStretch>,
    basis: ProgressionBasis,
    limited_spans: Vec<(DateStretch, Option<i32>)>,
    encodable: bool,
}

impl Built {
    /// Kotlin's `Built` with its named-argument defaults; `basis` reads the rebuilt plan's spec
    /// basis (else an empty basis), as the Kotlin default expression does.
    fn new(realigned: Option<RealignedPlan>) -> Built {
        let basis = match &realigned {
            Some(RealignedPlan::Rebuilt { plan }) => plan.spec.basis.clone(),
            _ => ProgressionBasis::default(),
        };
        Built {
            realigned,
            intent: PlanIntent::NONE,
            failing: Vec::new(),
            notes: Vec::new(),
            away: Vec::new(),
            basis,
            limited_spans: Vec::new(),
            encodable: true,
        }
    }
}

impl Realigner {
    /// Whether a plan of `type` is realigned for the athlete it is analysed for (SPEC AC 133, 226,
    /// 227): one built here, for them, that is their applied plan, and of type Race, Base or
    /// Maintenance.
    pub fn realignable(plan_type: PlanType, revisable: crate::revisable::Revisable) -> bool {
        realignable(plan_type, revisable)
    }

    /// The realigned plan for `input`, an analysis whose `realign_input` is set, racing on
    /// `race_date` when given, else on the plan's own, and taking `option` when offered, else the
    /// first offered. For the too-hard card a Race rebuild's target is held to the safe default too
    /// (COR-2), and a rebuild's to the plan's own highest week left, so it never peaks higher
    /// (QA-12); `too_hard_reason`, why the plan is too hard, leads its notes.
    #[allow(clippy::type_complexity)]
    pub fn propose(
        input: &AnalysisInput,
        race_date: Option<NaiveDate>,
        option: Option<RealignOption>,
        too_hard: bool,
        too_hard_reason: Option<&str>,
    ) -> RealignProposal {
        let realign = input
            .realign_input
            .as_ref()
            .expect("Only a plan that can be realigned is");
        let plan = input
            .plan
            .as_ref()
            .expect("A realigned plan has one to realign");
        let plan_type = input.plan_intent.plan_type;
        let layoff = LayoffRule::layoff(input);
        let race = if plan_type.has_race() {
            Some(
                race_date
                    .or(input.race_date)
                    .expect("A Race plan has a race date"),
            )
        } else {
            None
        };
        // Rebuild comes first, so it is the option taken unless Shift later is asked for (too-hard
        // SPEC AC 1–3).
        let shiftable = match layoff {
            Some(l) => {
                let requested = plan
                    .requested_start_date
                    .or(plan.folder.start_date)
                    .expect("a plan folder start date");
                l.first >= requested
            }
            None => false,
        };
        let options: Vec<RealignOption> = if plan_type.has_race() {
            Vec::new()
        } else {
            let mut opts = vec![RealignOption::Rebuild];
            if shiftable {
                opts.push(RealignOption::ShiftLater);
            }
            opts
        };
        let taken = option
            .filter(|o| options.contains(o))
            .or_else(|| options.first().copied());
        let built = if taken == Some(RealignOption::ShiftLater) {
            Self::shift_later(
                input,
                realign,
                plan,
                layoff.expect("a shift-later realignment has a layoff"),
            )
        } else {
            Self::rebuild(input, realign, plan, race, layoff, too_hard)
        };
        let goal_result = race.and_then(|r| Self::goal(input, &built.away, layoff, r));
        let goal_line = goal_result.as_ref().map(|(line, _)| line.clone());
        let goal_update = goal_result.and_then(|(_, u)| u);
        let proposed: Option<Vec<DiffWorkout>> = match &built.realigned {
            Some(RealignedPlan::Rebuilt { plan }) => Some(
                plan.workouts
                    .iter()
                    .map(|w| DiffWorkout {
                        date: w.date,
                        title: w.name.clone(),
                        volume: w.volume,
                    })
                    .collect(),
            ),
            Some(RealignedPlan::Shifted { plan }) => Some(Self::upcoming(plan)),
            None => None,
        };
        let mut notes: Vec<String> = Vec::new();
        if let Some(r) = too_hard_reason {
            notes.push(r.to_string());
        }
        if race.is_some() && layoff.is_some_and(|l| l.days() > NEW_RACE_AFTER_DAYS) {
            notes.push(LayoffRule::NEW_RACE_ADVICE.to_string());
        }
        if let Some(r) = race {
            if let Some(note) = race_day_note(&input.calendar_spans, r) {
                notes.push(note);
            }
        }
        notes.extend(built.notes.iter().cloned());
        if let Some(line) = goal_line {
            notes.push(line);
        }
        notes.extend(Self::dropped_notes(input, plan, built.realigned.as_ref()));
        let diff = proposed
            .map(|proposed_workouts| {
                let current: Vec<DiffWorkout> = Self::upcoming(plan)
                    .into_iter()
                    .filter(|w| w.date >= input.first_changeable_day())
                    .collect();
                realign_diff(
                    &current,
                    &proposed_workouts,
                    input.first_changeable_day(),
                    &|volume: f64| format_volume(&plan.method, volume, plan.distance_unit),
                )
            })
            .unwrap_or_default();
        let mut proposal = RealignProposal::new(
            built.realigned,
            built.intent,
            diff,
            built.failing,
            options,
            taken,
            race,
            notes,
            goal_update,
            layoff,
        );
        proposal.basis = built.basis;
        proposal.limited_spans = built.limited_spans;
        proposal.encodable = built.encodable;
        proposal.too_hard = too_hard;
        proposal.too_hard_reason = too_hard_reason.map(str::to_string);
        proposal
    }

    /// A line for each live accepted deviation of `plan` from `input`'s first changeable day on
    /// whose session `realigned` changes, which its record then drops (move SPEC AC 151).
    fn dropped_notes(
        input: &AnalysisInput,
        plan: &AnalysedPlan,
        realigned: Option<&RealignedPlan>,
    ) -> Vec<String> {
        let revised: Vec<FolderWorkout> = match realigned {
            Some(RealignedPlan::Rebuilt { plan }) => plan
                .workouts
                .iter()
                .map(|w| FolderWorkout {
                    day: w.day,
                    date: w.date,
                    name: w.name.clone(),
                    description: w.description.clone(),
                })
                .collect(),
            Some(RealignedPlan::Shifted { plan }) => folder_workouts(plan),
            None => return Vec::new(),
        };
        let carried = PlanDeviations::carry_default(&input.accepted_deviations, plan, &revised);
        let dropped: Vec<AcceptedDeviation> = carried
            .dropped
            .into_iter()
            .filter(|d| d.date >= input.first_changeable_day())
            .collect();
        PlanDeviations::dropped_notes(&dropped)
    }

    /// The fingerprint of the automatic card for `layoff` (SPEC AC 147): rejecting the card on
    /// request stores it too.
    pub fn fingerprint(layoff: DateStretch) -> String {
        fingerprint(RuleIds::REALIGN, None, "", &Self::compared_values(layoff))
    }

    /// What the card for `layoff` compares: its first and last day, so a rejected card returns only
    /// for another (AC 147).
    pub fn compared_values(layoff: DateStretch) -> Vec<String> {
        vec![layoff.first.to_string(), layoff.last.to_string()]
    }

    /// The basis a realigned plan is built from and judged by, which its record stores (SPEC AC 134,
    /// 224): the athlete's as of today, but after a `layoff` never below the graded return's first
    /// level from rule 0's pre-break mean V_pre (AC 33, 34, 231).
    fn basis(
        input: &AnalysisInput,
        plan: &AnalysedPlan,
        method: &crate::training_method::TrainingMethod,
        layoff: Option<DateStretch>,
    ) -> ProgressionBasis {
        let pre_start = plan.requested_start_date.is_some_and(|d| d > input.today);
        let todays = if pre_start {
            input
                .plan_basis
                .clone()
                .unwrap_or_else(|| input.athlete_basis.clone())
        } else {
            input.athlete_basis.clone()
        };
        let window = match layoff.and_then(graded_return::window) {
            Some(w) => w,
            None => return todays,
        };
        let v_pre = match LayoffRule::pre_break_mean(
            input,
            method,
            layoff.expect("a return window implies a layoff").first,
        ) {
            Some(v) => v,
            None => return todays,
        };
        let returning =
            v_pre * graded_return::share(&window, window.first()).expect("a window has a share");
        let current = todays.current_volume;
        if current.is_some_and(|c| c >= returning) {
            todays
        } else {
            let mut b = todays;
            b.current_volume = Some(returning);
            b
        }
    }

    /// `layoff` as a realigned plan's record stores it: through the Accept day, today, so a day
    /// missed before the realigned plan's first run still counts as the same layoff (SPEC AC 235).
    fn realigned(layoff: Option<DateStretch>, today: NaiveDate) -> Option<DateStretch> {
        layoff.map(|l| DateStretch::new(l.first, max(l.last, today)))
    }

    /// `plan` generated again of its own type from its first day (SPEC AC 134, 135, 143; REQUEST 14).
    #[allow(clippy::too_many_arguments)]
    fn rebuild(
        input: &AnalysisInput,
        realign: &RealignInput,
        plan: &AnalysedPlan,
        race: Option<NaiveDate>,
        layoff: Option<DateStretch>,
        lower_race: bool,
    ) -> Built {
        let today = input.today;
        let first = input.first_changeable_day();
        let goal = match input.plan_intent.plan_type {
            PlanType::Race => {
                let date = race.expect("a race date");
                // Counted whole, so no date the card can be given is walked day by day past the
                // longest plan.
                let weeks = plan_request_validator::weeks_between(first, date);
                if date <= today || weeks < PLAN_WEEKS_MIN as i64 {
                    let mut built = Built::new(None);
                    built.notes = vec![TOO_CLOSE.to_string()];
                    return built;
                }
                if weeks > PLAN_WEEKS_MAX as i64 {
                    let mut built = Built::new(None);
                    built.failing = vec![plan_request_validator::plan_weeks_message(
                        Some(date),
                        Some(weeks),
                    )];
                    return built;
                }
                PlanGoalInput::Race {
                    date: Some(date),
                    distance_m: realign
                        .race_distance_m
                        .expect("A Race plan's record has its distance"),
                }
            }
            PlanType::Base => PlanGoalInput::Base {
                weeks: Self::base_weeks(plan, first),
            },
            PlanType::Maintenance => PlanGoalInput::Maintenance,
            PlanType::PostRace => unreachable!("A Post-race plan is not realigned"),
        };
        let mut recorded: Vec<DateStretch> = layoff.into_iter().collect();
        recorded.extend_from_slice(&input.plan_intent.away_stretches);
        let mut away_dates: Vec<NaiveDate> = Vec::new();
        for stretch in &recorded {
            away_dates.extend(stretch.dates().expect("a recorded stretch is valid"));
        }
        let around = plan_availability::around(
            &input.calendar_spans,
            input.activities_from,
            first,
            goal.goal()
                .expect("a rebuild goal resolves")
                .last_day(first),
            &away_dates,
        );
        let mut held_intent = input.plan_intent.clone();
        // Kotlin's `(awayStretches + around).distinct()` keeps first-occurrence order; DateStretch
        // is not Ord, so dedup by equality without sorting.
        let mut combined: Vec<DateStretch> = Vec::new();
        for stretch in held_intent
            .away_stretches
            .iter()
            .chain(around.away_stretches().iter())
        {
            if !combined.contains(stretch) {
                combined.push(*stretch);
            }
        }
        held_intent.away_stretches = combined;
        let held = held_intent.held_week_indexes(
            plan.folder.start_date.expect("a plan folder start date"),
            plan.requested_start_date,
        );
        let mut v_pre: HashMap<NaiveDate, f64> = HashMap::new();
        for stretch in &around.earlier_stretches {
            let known =
                if layoff.is_some_and(|l| stretch.first <= l.last && stretch.last >= l.first) {
                    LayoffRule::pre_break_mean(
                        input,
                        &plan.method,
                        layoff.expect("overlaps a layoff").first,
                    )
                } else {
                    away_rule::planned_v_pre(plan, &input.plan_intent, &held, *stretch)
                };
            if let Some(v) = known {
                v_pre.insert(stretch.first, v);
            }
        }
        let basis = Self::basis(input, plan, &plan.method, layoff);
        let mut request = PlanRequest::new(
            plan.folder.name.clone(),
            plan.method.clone(),
            input
                .realign_anchor
                .clone()
                .or_else(|| input.anchor.clone()),
            goal,
            Some(first),
            input.runs_per_week,
            (0..7u32)
                .collect::<BTreeSet<u32>>()
                .difference(&realign.run_days)
                .copied()
                .collect(),
            realign.long_run_day,
            realign.peak_ceiling,
            today,
        );
        // A realigned plan builds from today's volumes, never from a typed one.
        request.basis = {
            let mut b = basis.clone();
            b.current_volume_edited = false;
            b
        };
        request.goal_time_sec = input.goal_time_sec.filter(|_| race.is_some());
        request.down_week_every = realign.down_week_every;
        request.availability = {
            let mut a = around.clone();
            a.earlier_v_pre = v_pre;
            a
        };
        request.limited_weekdays = input.plan_intent.limited_weekdays.clone();
        // A realigned plan keeps the unit its plan is written in (QA-6).
        request.distance_unit = plan.distance_unit;
        request.anchor_projected = if input.realign_anchor.is_some() {
            input.realign_anchor_projected
        } else {
            input.anchor_projected
        };
        // A Base target is never kept above the default today's basis gives it (too-hard SPEC AC 18,
        // 19), nor a too-hard Race plan's, whose typed target would otherwise keep the rebuilt plan
        // above the cap (COR-2).
        let safe = plan_request_validator::default_ceiling(&request).filter(|_| {
            matches!(request.goal, PlanGoalInput::Base { .. })
                || (lower_race && matches!(request.goal, PlanGoalInput::Race { .. }))
        });
        let recorded_target = realign.peak_ceiling;
        let target = recorded_target
            .iter()
            .chain(safe.iter())
            .copied()
            // Kotlin's minOrNull keeps the first minimum (strict `<`).
            .reduce(|acc, x| if x < acc { x } else { acc });
        // A plan too hard for the athlete is never rebuilt to peak above its own highest week left
        // (QA-12), when a plan held to it still validates.
        let peak_left = Self::remaining_peak(plan, first).filter(|_| lower_race);
        let held_target = peak_left.map(|peak| target.map_or(peak, |t| t.min(peak)));
        let held_validation = held_target
            .map(|t| {
                let mut req = request.clone();
                req.volume_ceiling = Some(t);
                plan_request_validator::validate(&req)
            })
            // Kotlin's `takeIf { it is PlanValidation.Ok }`.
            .filter(|v| matches!(v, PlanValidation::Ok { .. }));
        let held_ok = held_validation
            .as_ref()
            .is_some_and(|v| matches!(v, PlanValidation::Ok { .. }));
        let used = if held_ok { held_target } else { target };
        let validation = match held_validation {
            Some(v) if held_ok => v,
            _ => {
                let mut req = request.clone();
                req.volume_ceiling = target;
                plan_request_validator::validate(&req)
            }
        };
        // The plan's own highest week binds when it is below the target the record and today's
        // running allow.
        let held_binds = held_target
            .is_some_and(|t| held_ok && target.is_none_or(|target| t < target - VOLUME_EPSILON));
        let why = if held_binds {
            "the plan's own highest week left"
        } else {
            "the safe default from your current running"
        };
        // A no-op change, the same figure either side once shown, is no note (QA-12).
        let target_note = match (recorded_target, used) {
            (Some(recorded_target), Some(used)) => {
                let recorded_shown = Self::shown_volume(plan, recorded_target);
                let used_shown = Self::shown_volume(plan, used);
                (recorded_shown != used_shown)
                    .then(|| format!("Target {} → {}: {}", recorded_shown, used_shown, why))
            }
            _ => None,
        };
        match validation {
            PlanValidation::Ok { spec } => {
                let mut generated_plan =
                    plan_generator::generate(&spec).expect("a validated plan generates");
                generated_plan.intent.realigned_layoff = Self::realigned(layoff, today);
                let mut checks =
                    Self::failing(&rules_engine::plan_checks_generated(&generated_plan, today));
                checks.extend(
                    PlanVerifier::pre_write_generated(&generated_plan, today)
                        .failing()
                        .iter()
                        .map(|r| r.name.clone()),
                );
                let mut built = Built::new(Some(RealignedPlan::Rebuilt {
                    plan: generated_plan.clone(),
                }));
                built.intent = generated_plan.intent.clone();
                built.failing = checks;
                built.notes = Vec::new();
                if let Some(note) = generated_plan
                    .later_race_note
                    .as_ref()
                    .map(crate::later_race_note::LaterRaceNote::message)
                {
                    built.notes.push(note);
                }
                if let Some(note) = target_note {
                    built.notes.push(note);
                }
                built.away = plan_availability::around(
                    &input.calendar_spans,
                    input.activities_from,
                    first,
                    goal.goal()
                        .expect("a rebuild goal resolves")
                        .last_day(first),
                    &away_dates,
                )
                .away_stretches();
                built
            }
            PlanValidation::Invalid { errors } => {
                let mut built = Built::new(None);
                built.failing = errors.iter().map(|e| e.message.clone()).collect();
                built
            }
            PlanValidation::Blocked { message } => {
                let mut built = Built::new(None);
                built.failing = vec![message];
                built
            }
        }
    }

    /// The largest volume `plan` holds in a Monday–Sunday week from `first` on, counting only its
    /// workouts from `first`, races left out, as the card's peak "now" reads it; null with none.
    fn remaining_peak(plan: &AnalysedPlan, first: NaiveDate) -> Option<f64> {
        let mut by_week: BTreeMap<NaiveDate, Vec<f64>> = BTreeMap::new();
        for w in &plan.workouts {
            if w.date >= first && w.kind != WorkoutKind::Race {
                by_week
                    .entry(monday_on_or_before(w.date))
                    .or_default()
                    .push(w.volume);
            }
        }
        // Kotlin's maxOfOrNull keeps the first maximum; the summed volume is the result either way.
        by_week
            .values()
            .map(|vols| vols.iter().sum::<f64>())
            .max_by(|a, b| a.partial_cmp(b).unwrap())
    }

    /// Full weeks of a Base plan rebuilt from `start`: through the last full week of `plan` when at
    /// least 6 remain, else 6 (SPEC AC 143).
    fn base_weeks(plan: &AnalysedPlan, start: NaiveDate) -> i32 {
        let monday = monday_on_or_before(start);
        let last_week = plan.folder.start_date.expect("a plan folder start date")
            + Duration::weeks((plan.week_count() - 1) as i64);
        max(
            week_index_from(monday, last_week) + 1
                - crate::calendar_math::lead_in_weeks(monday, Some(start)),
            plan_request_validator::BASE_WEEKS_MIN,
        )
    }

    /// `plan`'s workouts from `layoff`'s first day moved D = 7⌈d/7⌉ days later, those landing before
    /// its first day dropped (SPEC AC 142; REQUEST 14).
    fn shift_later(
        input: &AnalysisInput,
        realign: &RealignInput,
        plan: &AnalysedPlan,
        layoff: DateStretch,
    ) -> Built {
        let today = input.today;
        let first = input.first_changeable_day();
        let start = monday_on_or_before(first);
        let shift = DAYS_PER_WEEK * ((layoff.days() as i64 + DAYS_PER_WEEK - 1) / DAYS_PER_WEEK);
        let folder = FolderSnapshot {
            id: PREVIEW_FOLDER_ID,
            name: plan.folder.name.clone(),
            start_date: Some(start),
            description: None,
            athlete_id: None,
            starting_ctl: None,
            starting_atl: None,
        };
        // Its workouts are the plan's, so measured as the plan's are, as its record keeps (COR-1).
        let read = |workouts: Vec<PlanWorkout>| -> AnalysedPlan {
            crate::workout_classifier::classify(
                &folder,
                &workouts,
                &plan.method,
                None,
                &plan.paces,
                Some(first),
                false,
                plan.distance_unit,
                plan.walks_counted,
            )
        };
        let moved_workouts: Vec<PlanWorkout> = plan
            .workouts
            .iter()
            .filter(|cw| cw.date >= layoff.first)
            .filter_map(|cw| {
                let date = cw.date + Duration::days(shift);
                if date >= first {
                    let mut w = cw.workout.clone();
                    w.folder_id = folder.id;
                    w.day = days_between_long(start, date) as i32;
                    Some(w)
                } else {
                    None
                }
            })
            .collect();
        let moved = read(moved_workouts);
        let last = moved.workouts.iter().map(|w| w.date).max().unwrap_or(first);
        let resolved = plan_availability::around(
            &input.calendar_spans,
            input.activities_from,
            first,
            last,
            &[],
        );
        let basis = Self::basis(input, plan, &plan.method, Some(layoff));
        let intent = Self::shifted_intent(
            input, plan, layoff, &resolved, &basis, start, first, last, shift,
        );
        let mut encodable = true;
        // Rule 0 finds the same layoff in the moved workouts, unless told they already return from it.
        let mut moved_input = input.clone();
        moved_input.plan = Some(moved.clone());
        moved_input.plan_intent.realigned_layoff = None;
        let returned_drafts = LayoffRule::rule0(&moved_input);
        let (returned_workouts, returned_written) = Self::edited(&moved, &returned_drafts);
        encodable = encodable && returned_written;
        let returned = read(returned_workouts);
        // The Limited and Away cards judge every stretch resolved today, the recorded ones too.
        let mut unheld = input.clone();
        unheld.plan = Some(returned.clone());
        unheld.race_date = None;
        unheld.plan_intent.away_stretches = Vec::new();
        unheld.plan_intent.limited_stretches = Vec::new();
        let limited_drafts = LimitedRule::drafts(&unheld);
        let (limited_workouts, limited_written) = Self::edited(&returned, &limited_drafts);
        encodable = encodable && limited_written;
        let limited = read(limited_workouts);
        let mut changes_input = unheld.clone();
        changes_input.plan = Some(limited.clone());
        let changes: BTreeMap<i64, AwayChange> = AwayRule::changes(&changes_input)
            .into_iter()
            .map(|c| (c.workout.workout.id, c))
            .collect();
        let shifted_workouts: Vec<PlanWorkout> = limited
            .workouts
            .iter()
            .filter_map(|workout| {
                let change = match changes.get(&workout.workout.id) {
                    Some(c) => c,
                    None => return Some(workout.workout.clone()),
                };
                let replacement = match &change.replacement {
                    Some(r) => r.clone(),
                    None => return None,
                };
                match rules_engine::written_workout(&replacement, change.written.as_deref()) {
                    Some(w) => Some(w),
                    None => {
                        encodable = false;
                        Some(replacement)
                    }
                }
            })
            .collect();
        let shifted = read(shifted_workouts);
        // No run back from the layoff spikes past 1.3 times the longest of the 30 days before it.
        let run_history =
            run_spike_guard::with_post_race(&basis.recent_runs, &intent, plan.method.volume_unit());
        let spikes: BTreeMap<i64, (ClassifiedWorkout, Vec<StepNode>)> =
            volume_rules::spike_shortened(&shifted, &run_history, first)
                .into_iter()
                .map(|(run, steps)| (run.workout.id, (run, steps)))
                .collect();
        let guarded_workouts: Vec<PlanWorkout> = shifted
            .workouts
            .iter()
            .map(|workout| {
                let (run, steps) = match spikes.get(&workout.workout.id) {
                    Some(pair) => pair,
                    None => return workout.workout.clone(),
                };
                let (edited_workout, written) =
                    rules_engine::edited_plan_workout(run, steps, &plan.method, plan.distance_unit);
                match rules_engine::written_workout(&edited_workout, written.as_deref()) {
                    Some(w) => w,
                    None => {
                        encodable = false;
                        edited_workout
                    }
                }
            })
            .collect();
        let guarded = read(guarded_workouts);
        let ceiling = realign.peak_ceiling.or(input.volume_ceiling);
        let mut checks = Self::failing(&rules_engine::plan_checks(
            &guarded,
            today,
            input.runs_per_week,
            ceiling,
            None,
            &basis,
            &intent,
        ));
        checks.extend(
            PlanVerifier::pre_write_analysed(&guarded, None, &intent, today, &basis.recent_runs)
                .failing()
                .iter()
                .map(|r| r.name.clone()),
        );
        let mut built = Built::new(Some(RealignedPlan::Shifted { plan: guarded }));
        built.intent = intent;
        built.failing = checks;
        built.away = resolved.away_stretches();
        built.basis = basis;
        built.limited_spans = resolved.limited_spans();
        built.encodable = encodable;
        built
    }

    /// The intent of `plan`'s workouts moved `shift` days later into a folder from `start` through
    /// `last`, requested from `first`, its first day (`PlanRevision.rebase`).
    #[allow(clippy::too_many_arguments)]
    fn shifted_intent(
        input: &AnalysisInput,
        plan: &AnalysedPlan,
        layoff: DateStretch,
        resolved: &crate::plan_availability::PlanAvailability,
        basis: &ProgressionBasis,
        start: NaiveDate,
        first: NaiveDate,
        last: NaiveDate,
        shift: i64,
    ) -> PlanIntent {
        let weeks = plan_revision::rebase(
            plan,
            &input.plan_intent,
            input.plan_basis.as_ref(),
            Some(basis),
            input.runs_per_week,
            start,
            first,
            last,
            shift,
        );
        let mut intent = input.plan_intent.clone();
        intent.down_week_indexes = weeks.down_week_indexes;
        intent.replaced_longest_runs = weeks.replaced_longest_runs;
        intent.replaced_volumes = weeks.replaced_volumes;
        intent.guard_held_weeks = weeks.guard_held_weeks;
        let mut away = vec![layoff];
        away.extend(resolved.away_stretches());
        // Kotlin's `(listOf(layoff) + resolved).distinct()` keeps first-occurrence order.
        let mut distinct: Vec<DateStretch> = Vec::new();
        for stretch in &away {
            if !distinct.contains(stretch) {
                distinct.push(*stretch);
            }
        }
        intent.away_stretches = distinct;
        intent.limited_stretches = resolved.limited_stretches();
        intent.capped_stretches = resolved
            .limited_spans()
            .into_iter()
            .filter(|(_, cap)| cap.is_some())
            .map(|(stretch, _)| stretch)
            .collect();
        intent.run_caps = None;
        intent.levels = weeks.levels;
        intent.realigned_layoff = Self::realigned(Some(layoff), input.today);
        intent
    }

    /// `plan`'s workouts with each of `drafts`' edits made as Accept writes it
    /// (`RulesEngine.editedPlanWorkout`), and whether every edit can be written.
    fn edited(
        plan: &AnalysedPlan,
        drafts: &[crate::rule_draft::RuleDraft],
    ) -> (Vec<PlanWorkout>, bool) {
        let mut edits: BTreeMap<i64, (ClassifiedWorkout, Vec<StepNode>)> = BTreeMap::new();
        for draft in drafts {
            if let Some(target) = &draft.target {
                if let Some(after) = &draft.after_steps {
                    edits.insert(target.workout.id, (target.clone(), after.clone()));
                }
            }
        }
        let mut encodable = true;
        let workouts: Vec<PlanWorkout> = plan
            .workouts
            .iter()
            .map(|workout| {
                if let Some((target, after)) = edits.get(&workout.workout.id) {
                    let (edited_workout, written) = rules_engine::edited_plan_workout(
                        target,
                        after,
                        &plan.method,
                        plan.distance_unit,
                    );
                    match rules_engine::written_workout(&edited_workout, written.as_deref()) {
                        Some(w) => w,
                        None => {
                            encodable = false;
                            edited_workout
                        }
                    }
                } else {
                    workout.workout.clone()
                }
            })
            .collect();
        (workouts, encodable)
    }

    /// The check names of the findings among these.
    fn failing(checks: &[RuleCheck]) -> Vec<String> {
        checks
            .iter()
            .filter(|check| check.finding.is_some())
            .map(|check| check.name.clone())
            .collect()
    }

    /// The goal line and moved goal of a Race plan racing on `race` with a goal (SPEC AC 148, 214).
    fn goal(
        input: &AnalysisInput,
        away: &[DateStretch],
        layoff: Option<DateStretch>,
        race: NaiveDate,
    ) -> Option<(String, Option<GoalUpdate>)> {
        let goal_sec = input.goal_time_sec?;
        let added: Vec<DateStretch> = away
            .iter()
            .copied()
            .filter(|s| {
                !input.plan_intent.away_stretches.contains(s)
                    && match layoff {
                        None => true,
                        Some(l) => s.last < l.first || s.first > l.last,
                    }
            })
            .collect();
        let mut stretches: Vec<DateStretch> = layoff.into_iter().collect();
        stretches.extend(added);
        let stretches: Vec<DateStretch> = stretches
            .into_iter()
            .filter(|s| s.days() >= graded_return::LAYOFF_MIN_DAYS && s.first < race)
            .collect();
        if stretches.is_empty() {
            return None;
        }
        let (line, update) = for_stretches(goal_sec, input.goal_before_layoff.clone(), &stretches);
        Some((line.text, update))
    }

    /// `volume` in `plan`'s method and unit, as a note states it.
    fn shown_volume(plan: &AnalysedPlan, volume: f64) -> String {
        format_volume(&plan.method, volume, plan.distance_unit)
    }

    /// `plan`'s workouts as the diff reads them.
    fn upcoming(plan: &AnalysedPlan) -> Vec<DiffWorkout> {
        plan.workouts
            .iter()
            .map(|w| DiffWorkout {
                date: w.date,
                title: w.workout.name.clone(),
                volume: w.volume,
            })
            .collect()
    }
}
