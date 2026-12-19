//! RulesEngine.kt — the rules engine: reads a plan, activities and wellness and proposes edits,
//! never writing. The same input always gives the same suggestions in the same order (AC 28).
//!
//! The analysis and suggestion layer (`analyse`, `analyse_calendar`, `suggestion`,
//! `week_suggestion`, `plan_checks`, `plan_checks_generated`, `plan_findings`,
//! `plan_finding_targets`, `dropped_deviations`, `shown_panes`, `without_week_covered`,
//! `display_order`) is the mutually-dependent rules-engine cycle with `realign_rule` and
//! `realigner`, which call back into it; the workout-editing helpers, the injury-reports cluster
//! and the calendar-drafts builder came first, because AwayRule needs [`snapshot`] and
//! [`edited_plan_workout`].

use std::cmp::Ordering;
use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};

use crate::accepted_deviation::AcceptedDeviation;
use crate::analysed_plan::AnalysedPlan;
use crate::analysis_input::AnalysisInput;
use crate::away_rule::AwayRule;
use crate::calendar_math::monday_on_or_before;
use crate::calendar_rules::CalendarRules;
use crate::classified_workout::ClassifiedWorkout;
use crate::date_format::format_short_date;
use crate::fingerprint::fingerprint;
use crate::hard_days::WorkoutKind;
use crate::injury_report::{merge_injury_reports, InjuryReport};
use crate::injury_rules::InjuryRules;
use crate::layoff_rule::LayoffRule;
use crate::limited_rule::LimitedRule;
use crate::plan_deviations::PlanDeviations;
use crate::plan_generator::GeneratedPlan;
use crate::plan_intent::PlanIntent;
use crate::plan_revision;
use crate::plan_workout::PlanWorkout;
use crate::progression_rule::ProgressionBasis;
use crate::quality_rules::QualityRules;
use crate::realign_rule::RealignRule;
use crate::revisable::Revisable;
use crate::rule::Rule;
use crate::rule_draft::{running_volume, RuleDraft};
use crate::rule_ids::RuleIds;
use crate::rule_table::{FindingDetail, PlanFinding, RuleCheck};
use crate::suggestion::Suggestion;
use crate::suggestion_action::SuggestionAction;
use crate::suggestion_diff::{PlanDiffLine, WorkoutSnapshot, INCOMPLETE_STEP};
use crate::training_method::TrainingMethod;
use crate::volume_format::format_volume;
use crate::volume_rules::VolumeRules;
use crate::week_edit::WeekEdit;
use crate::week_spread::shown_volume;
use crate::workout_classifier;
use crate::workout_encoder::{self, EncodeError};
use crate::workout_model::{DistanceUnit, LeafStep, StepNode, WorkoutDoc};
use crate::workout_zones;
use crate::{title_deriver, workout_text_editor};

/// A workout edit as [`edited_workout`] builds it: its `name`, the `text` a card shows, the workout's own
/// description edited line by line (`preview`, None without one), and the text Accept writes (`written`),
/// None when the edit cannot be written and so is advisory.
#[derive(Debug, Clone, PartialEq)]
pub struct EditedWorkout {
    pub name: String,
    pub text: String,
    pub preview: Option<String>,
    pub written: Option<String>,
}

/// `workout` as read, the `before` of a suggestion on it: its own description, which an edit rewrites, or
/// its encoded steps when it has steps but no description.
pub fn snapshot(workout: &PlanWorkout) -> WorkoutSnapshot {
    let description = workout.description.as_deref();
    let text = if description.is_some_and(|d| !d.trim().is_empty()) {
        description.unwrap_or_default().to_string()
    } else if let Some(doc) = workout.doc.as_ref() {
        if workout_classifier::is_fully_encodable(Some(doc)) {
            workout_encoder::encode(&doc.steps, DistanceUnit::MI)
                .expect("a fully encodable doc encodes")
        } else {
            description.unwrap_or_default().to_string()
        }
    } else {
        description.unwrap_or_default().to_string()
    };
    let steps = workout.doc.as_ref().map(|doc| doc.steps.clone());
    WorkoutSnapshot::new(&workout.name, steps, &text)
}

/// `target` edited to `after_steps` as Accept writes it. The read-back steps carry no unit, so the proposed
/// workout is the workout's own description edited line by line, each line keeping its unit, and unchanged
/// lines and steps the encoder cannot write copied as they are ([`EditedWorkout::preview`], SPEC AC 119); a
/// workout with steps but no description has no text to keep. Accept writes the edit, so both the workout
/// read and the proposed steps must encode ([`EditedWorkout::written`], AC 62, 63); any other edit is
/// advisory (AC 8), and the incomplete-step marker of [`steps_text`] is only ever previewed, never written
/// (AC 10). The workout keeps its own name (an external builder's title included) unless the edit changes
/// its title. A title states a distance in the plan's `unit` (QA-6), and the steps an edit inserts write
/// their paces per it where no line beside them says otherwise.
pub fn edited_workout(
    target: &ClassifiedWorkout,
    after_steps: &[StepNode],
    method: &TrainingMethod,
    unit: DistanceUnit,
) -> EditedWorkout {
    let read_back = target.workout.doc.as_ref().map(|doc| &doc.steps);
    let description = target.workout.description.as_deref();
    let preview = match (read_back, description) {
        (Some(steps), Some(d)) if !d.trim().is_empty() => {
            workout_text_editor::edit_in_unit(d, steps, after_steps, unit)
        }
        _ => None,
    };
    let after_doc = WorkoutDoc {
        steps: after_steps.to_vec(),
    };
    let written = preview.clone().filter(|_| {
        target.fully_encodable && workout_classifier::is_fully_encodable(Some(&after_doc))
    });
    let derived = title_deriver::derive(&after_doc, None, method.title_style(), unit)
        .expect("a finite distance to format");
    let read_back_title = read_back.map(|steps| {
        title_deriver::derive(
            &WorkoutDoc {
                steps: steps.to_vec(),
            },
            None,
            method.title_style(),
            unit,
        )
        .expect("a finite distance to format")
    });
    let name = if read_back_title.as_ref() == Some(&derived) {
        target.workout.name.clone()
    } else {
        derived
    };
    // A description that cannot be edited still gets a preview of the proposed steps; it is never written.
    let text = preview
        .clone()
        .unwrap_or_else(|| steps_text(after_steps, unit, workout_encoder::amount));
    EditedWorkout {
        name,
        text,
        preview,
        written,
    }
}

/// `target`'s workout edited to `after_steps` ([`edited_workout`]): named and described as the edit is
/// shown, with `after_steps` as its steps; and the text Accept writes for it, None when the edit can only
/// be previewed.
pub fn edited_plan_workout(
    target: &ClassifiedWorkout,
    after_steps: &[StepNode],
    method: &TrainingMethod,
    unit: DistanceUnit,
) -> (PlanWorkout, Option<String>) {
    let edit = edited_workout(target, after_steps, method, unit);
    (
        PlanWorkout {
            name: edit.name,
            description: Some(edit.text),
            doc: Some(WorkoutDoc {
                steps: after_steps.to_vec(),
            }),
            ..target.workout.clone()
        },
        edit.written,
    )
}

/// An edited `workout` as Accept writes it: with its `written` text; None without one, as the preview text
/// is never written (SPEC AC 62, 63), which leaves what changes it advisory only.
pub fn written_workout(workout: &PlanWorkout, written: Option<&str>) -> Option<PlanWorkout> {
    written.map(|w| PlanWorkout {
        description: Some(w.to_string()),
        ..workout.clone()
    })
}

/// `steps` as workout text, laid out as [`workout_encoder::encode`] does with each step's `amount` and
/// paces per `pace_unit`, marking each step it cannot write.
fn steps_text(
    steps: &[StepNode],
    pace_unit: DistanceUnit,
    amount: fn(&LeafStep) -> Result<String, EncodeError>,
) -> String {
    steps
        .iter()
        .map(|node| match node {
            StepNode::Leaf(leaf) => leaf_text(leaf, amount, pace_unit),
            StepNode::Repeat(block) => {
                let mut lines = vec![format!("{}x", block.reps)];
                lines.extend(
                    block
                        .steps
                        .iter()
                        .map(|leaf| leaf_text(leaf, amount, pace_unit)),
                );
                lines.join("\n")
            }
        })
        .collect::<Vec<String>>()
        .join("\n\n")
}

fn leaf_text(
    leaf: &LeafStep,
    amount: fn(&LeafStep) -> Result<String, EncodeError>,
    pace_unit: DistanceUnit,
) -> String {
    if workout_classifier::is_fully_encodable(Some(&WorkoutDoc {
        steps: vec![StepNode::Leaf(leaf.clone())],
    })) {
        let written = amount(leaf).expect("a fully encodable leaf has an amount");
        workout_encoder::encode_leaf_with_amount(leaf, &written, pace_unit)
            .expect("a fully encodable leaf encodes")
    } else {
        format!(
            "- {} {}",
            leaf.label.as_deref().unwrap_or(""),
            INCOMPLETE_STEP
        )
    }
}

/// By Monday, the volume the plan of `input` is held to each week ending today or later by its own rule 1
/// ([`VolumeRules::week_limits`]): loose calendar workouts beside the applied plan are held to these
/// (DOMAIN "Calendar workouts").
pub fn plan_week_limits(input: &AnalysisInput) -> BTreeMap<NaiveDate, f64> {
    VolumeRules::week_limits(input)
}

/// The calendar workout checks' drafts: rule 8 alone while an injury report is open, as for a plan
/// (AC 31); else rule 0, time away, limited days, rule 1's weekly volume and per-run length, rule 2's
/// long-run share, hard days and paces.
pub fn calendar_drafts(input: &AnalysisInput) -> Vec<RuleDraft> {
    if let Some(report) = active_injury(input) {
        return InjuryRules::rule8(input, &report);
    }
    // Kotlin flattens a list of rule-draft functions over the input; each has the same signature, so they
    // coerce to one fn-pointer type.
    let rules: [fn(&AnalysisInput) -> Vec<RuleDraft>; 9] = [
        LayoffRule::rule0,
        CalendarRules::unavailable_days,
        LimitedRule::drafts,
        VolumeRules::calendar_rule1,
        VolumeRules::per_run_cuts,
        VolumeRules::spike_rules,
        VolumeRules::calendar_rule2,
        CalendarRules::hard_days,
        CalendarRules::paces,
    ];
    let mut drafts = Vec::new();
    for rule in rules {
        drafts.extend(rule(input));
    }
    drafts
}

/// An unresolved RunningCoach report, or a legacy UNAVAILABLE SICK or INJURED span, covering today is
/// active (AC 32, AC 17); a resolved report is excluded even when its inclusive last day is today.
/// Holidays and away periods never count (AC 38).
pub fn active_injury(input: &AnalysisInput) -> Option<InjuryReport> {
    // Kotlin's `maxByOrNull { it.startDate }` keeps the FIRST maximum, so a strict-`>` fold (Rust's
    // `max_by` would keep the last).
    injury_reports(input)
        .into_iter()
        .filter(|report| report.active())
        .reduce(|acc, report| {
            if report.start_date > acc.start_date {
                report
            } else {
                acc
            }
        })
}

/// `input`'s injury reports: its own, with the tagged calendar reports merged over those sharing a start
/// date.
fn injury_reports(input: &AnalysisInput) -> Vec<InjuryReport> {
    let calendar = calendar_reports(input);
    merge_injury_reports(&input.injury_reports, &calendar)
}

/// The calendar spans that are injury reports: a tagged report event starting on or before today, or a
/// span that stops training and covers today.
fn calendar_reports(input: &AnalysisInput) -> Vec<InjuryReport> {
    input
        .calendar_spans
        .iter()
        .filter_map(|span| {
            if span.injury_report_event() && span.first <= input.today {
                Some(InjuryReport {
                    start_date: span.first,
                    note: span.name.clone(),
                    resolved_on: span.injury_resolved_on(),
                    from_calendar: true,
                    calendar_event_id: Some(span.event_id),
                })
            } else if span.stops_training() && span.covers(input.today) {
                Some(InjuryReport {
                    start_date: span.first,
                    note: span.name.clone(),
                    resolved_on: None,
                    from_calendar: true,
                    calendar_event_id: Some(span.event_id),
                })
            } else {
                None
            }
        })
        .collect()
}

/// Display order across rules is the rule table's (AC 29); within one rule, target date then workout
/// id.
pub fn display_order(a: &Suggestion, b: &Suggestion) -> Ordering {
    rule_ordinal(a)
        .cmp(&rule_ordinal(b))
        .then_with(|| nulls_last(a.target_date, b.target_date))
        .then_with(|| nulls_last(a.target_workout_id, b.target_workout_id))
}

/// The rule's position in [`Rule::ALL`] — its Kotlin `ordinal` — or -1 when its id is no rule's.
fn rule_ordinal(suggestion: &Suggestion) -> i32 {
    Rule::of(&suggestion.rule_id)
        .and_then(|rule| {
            Rule::ALL
                .iter()
                .position(|x| *x == rule)
                .map(|position| position as i32)
        })
        .unwrap_or(-1)
}

/// Kotlin's `nullsLast()`: None sorts after Some, else the values compare.
fn nulls_last<T: Ord>(a: Option<T>, b: Option<T>) -> Ordering {
    match (a, b) {
        (None, None) => Ordering::Equal,
        (None, Some(_)) => Ordering::Greater,
        (Some(_), None) => Ordering::Less,
        (Some(a), Some(b)) => a.cmp(&b),
    }
}

/// The suggestions for `input`, ordered for display, with past-dated and rejected ones dropped, and
/// none that would edit a workout a rule 1 week card still shown already changes
/// ([`without_week_covered`]); a finding (`plan_findings`) and a plan check (`plan_checks`) still
/// count each.
pub fn analyse(input: &AnalysisInput) -> Vec<Suggestion> {
    analyse_consolidated(input, true)
}

/// [`analyse`], with the rule 1 and 2 cards a week card covers kept when not `consolidated`, as each
/// rule's check reads them.
fn analyse_consolidated(input: &AnalysisInput, consolidated: bool) -> Vec<Suggestion> {
    let built = drafts(input)
        .into_iter()
        .filter(|draft| {
            draft
                .target
                .as_ref()
                .is_none_or(|target| target.date >= input.today)
        })
        .map(|draft| {
            let suggestion = suggestion(draft.clone(), input, false);
            (draft, suggestion)
        })
        .filter(|(_, suggestion)| {
            !input
                .rejected_fingerprints
                .contains(&suggestion.fingerprint)
        })
        .collect::<Vec<(RuleDraft, Suggestion)>>();
    let built = if consolidated {
        without_week_covered(built)
    } else {
        built
    };
    let mut suggestions = built
        .into_iter()
        .map(|(_, suggestion)| suggestion)
        .collect::<Vec<Suggestion>>();
    // Kotlin's sortedWith is stable, as Rust's sort_by is.
    suggestions.sort_by(display_order);
    suggestions
}

/// The suggestions for the loose calendar workouts of `input`'s plan, a calendar schedule
/// (`CalendarSchedule`, DOMAIN "Calendar workouts"), whose other workouts,
/// [`AnalysisInput::fixed_workout_ids`], count as load and are never edited: the plan rules that
/// need no plan intent, method or race, and [`CalendarRules`]. Each is marked
/// [`Suggestion::calendar_workout`] and its edit is a [`SuggestionAction::CalendarEdit`]. With
/// `with_plan`, a plan applied beside them, only those about a loose workout, or a week card editing
/// loose workouts, are kept: the plan's own analysis says what concerns its weeks. Ordered for
/// display, past-dated and rejected ones dropped, as [`analyse`].
pub fn analyse_calendar(input: &AnalysisInput, with_plan: bool) -> Vec<Suggestion> {
    let built = calendar_drafts(input)
        .into_iter()
        .filter(|draft| {
            let about = draft.about();
            // A rule 1 week card is about the loose workouts it edits, never the plan's
            // (WeekSpreads.spread skips them).
            let fixed =
                about.is_some_and(|about| input.fixed_workout_ids.contains(&about.workout.id));
            !fixed && (!with_plan || about.is_some() || !draft.edits.is_empty())
        })
        .filter(|draft| {
            draft
                .target
                .as_ref()
                .is_none_or(|target| target.date >= input.today)
        })
        .map(|draft| {
            let suggestion = suggestion(draft.clone(), input, true);
            (draft, suggestion)
        })
        .filter(|(_, suggestion)| {
            !input
                .rejected_fingerprints
                .contains(&suggestion.fingerprint)
        })
        .collect::<Vec<(RuleDraft, Suggestion)>>();
    let built = without_week_covered(built);
    let mut suggestions = built
        .into_iter()
        .map(|(_, suggestion)| suggestion)
        .collect::<Vec<Suggestion>>();
    suggestions.sort_by(display_order);
    suggestions
}

/// [`built`] suggestions, each with its draft, without the rule 1 and 2 ones about a workout a rule
/// 1 week card among them already changes ([`RuleDraft::edits`]): the card cuts a long run within its
/// share and, on a calendar schedule, a run to its per-run limit, so their own cards would edit the
/// same workout again; a long run the card can't bring within its share
/// ([`RuleDraft::uncovered`]) keeps its rule 2 card. A rule 9 card that edits a workout a rule 1
/// week card changes is dropped too, so no two cards change one run. Only a week card still shown
/// covers them, so once the athlete dismisses it, the cards it stood in for come back.
fn without_week_covered(built: Vec<(RuleDraft, Suggestion)>) -> Vec<(RuleDraft, Suggestion)> {
    let week_card_edited: BTreeSet<i64> = built
        .iter()
        .filter(|(draft, _)| draft.rule_id == RuleIds::rule(1))
        .flat_map(|(draft, _)| {
            draft
                .edits
                .iter()
                .map(|cut| cut.run.workout.id)
                .collect::<Vec<i64>>()
        })
        .collect();
    // A rule 9 card that would re-edit a run a rule 1 week card changes; it comes back if still due
    // after that.
    let kept = built
        .into_iter()
        .filter(|(draft, _)| {
            !(draft.rule_id == RuleIds::rule(9)
                && draft
                    .edits
                    .iter()
                    .any(|cut| week_card_edited.contains(&cut.run.workout.id)))
        })
        .collect::<Vec<(RuleDraft, Suggestion)>>();
    let edited: BTreeSet<i64> = kept
        .iter()
        .flat_map(|(draft, _)| {
            draft
                .edits
                .iter()
                .map(|cut| cut.run.workout.id)
                .collect::<Vec<i64>>()
        })
        .collect();
    let spike_runs: BTreeSet<i64> = kept
        .iter()
        .filter(|(draft, _)| draft.rule_id == RuleIds::rule(9))
        .flat_map(|(draft, _)| {
            let mut ids: Vec<i64> = draft
                .about()
                .map(|about| about.workout.id)
                .into_iter()
                .collect();
            ids.extend(draft.edits.iter().map(|cut| cut.run.workout.id));
            ids
        })
        .collect();
    if edited.is_empty() && spike_runs.is_empty() {
        return kept;
    }
    // A long run the card can't bring within its share keeps only its rule 2 card (review RR2-2).
    let uncovered: BTreeSet<i64> = kept
        .iter()
        .flat_map(|(draft, _)| draft.uncovered.iter().copied())
        .collect();
    let share_fixed: BTreeSet<i64> = week_card_edited.difference(&uncovered).copied().collect();
    kept.into_iter()
        .filter(|(draft, _)| {
            let about = draft.about().map(|about| about.workout.id);
            let per_run_advisory_id = draft
                .compared_values
                .first()
                .and_then(|value| value.parse::<i64>().ok());
            let covered = draft.edits.is_empty()
                && ((draft.rule_id == RuleIds::rule(1)
                    && (about.as_ref().is_some_and(|id| edited.contains(id))
                        || about.as_ref().is_some_and(|id| spike_runs.contains(id))
                        || per_run_advisory_id
                            .as_ref()
                            .is_some_and(|id| spike_runs.contains(id))))
                    || (draft.rule_id == RuleIds::rule(9)
                        && about.as_ref().is_some_and(|id| edited.contains(id)))
                    || (draft.rule_id == RuleIds::rule(2)
                        && about.as_ref().is_some_and(|id| share_fixed.contains(id))));
            !covered
        })
        .collect()
}

/// Each plan-shape rule ([`Rule::check_name`]) that holds for `plan`'s method and type
/// ([`Rule::checks`]), with its first finding on `plan` as the analysis will read it once written, as
/// of `today` (SPEC AC 115). Only the plan is judged: there is no history, so it is held to its own
/// ceiling and the basis it was built from.
pub fn plan_checks_generated(plan: &GeneratedPlan, today: NaiveDate) -> Vec<RuleCheck> {
    let spec = &plan.spec;
    let written = plan.written();
    let paces = workout_zones::labelled_paces(&written);
    let analysed = workout_classifier::classify(
        &plan.preview_folder(),
        &written,
        &spec.method,
        spec.race_date(),
        &paces,
        Some(spec.start_date),
        false,
        spec.distance_unit,
        false,
    );
    plan_checks(
        &analysed,
        today,
        spec.runs_per_week,
        Some(spec.volume_ceiling),
        spec.race_date(),
        &spec.basis,
        &plan.intent,
    )
}

/// [`plan_checks_generated`] of `plan` already read, as a realigned plan's shifted workouts are
/// (SPEC AC 145): held to the `ceiling`, its race on `race_date`, the `basis` it was built from and
/// its `intent`, at `runs_per_week`.
#[allow(clippy::too_many_arguments)]
pub fn plan_checks(
    plan: &AnalysedPlan,
    today: NaiveDate,
    runs_per_week: i32,
    ceiling: Option<f64>,
    race_date: Option<NaiveDate>,
    basis: &ProgressionBasis,
    intent: &PlanIntent,
) -> Vec<RuleCheck> {
    // Unconsolidated, so a long run a week card also cuts still fails rule 2's check (review COR-W7).
    let mut by_rule: BTreeMap<String, Vec<Suggestion>> = BTreeMap::new();
    for suggestion in analyse_consolidated(
        &plan_input(
            plan,
            today,
            runs_per_week,
            ceiling,
            race_date,
            basis,
            Some(basis.clone()),
            intent,
        ),
        false,
    ) {
        if suggestion.rule_id == RuleIds::rule(9)
            && matches!(
                suggestion.target_kind,
                Some(WorkoutKind::Quality) | Some(WorkoutKind::Race)
            )
        {
            continue;
        }
        by_rule
            .entry(suggestion.rule_id.clone())
            .or_default()
            .push(suggestion);
    }
    Rule::ALL
        .iter()
        .filter(|rule| rule.checks(plan.method.id(), intent.plan_type))
        .map(|rule| RuleCheck {
            rule: *rule,
            finding: by_rule
                .get(rule.id())
                .and_then(|findings| findings.first().cloned()),
            name: rule
                .check_name_for(intent)
                .expect("a checked rule has a check name"),
        })
        .collect()
}

/// Every finding of the plan-check rules on `plan`, judged as [`plan_checks`] judges it, each with
/// its week, so a moved plan's findings can be compared with the current plan's per rule and week
/// (move SPEC AC 56, 57). `plan_basis` is None for an external plan, which rule 1 judges by the
/// athlete's `basis` as the analysis does.
#[allow(clippy::too_many_arguments)]
pub fn plan_findings(
    plan: &AnalysedPlan,
    today: NaiveDate,
    runs_per_week: i32,
    ceiling: Option<f64>,
    race_date: Option<NaiveDate>,
    basis: &ProgressionBasis,
    plan_basis: Option<ProgressionBasis>,
    intent: &PlanIntent,
) -> Vec<PlanFinding> {
    plan_finding_targets(
        plan,
        today,
        runs_per_week,
        ceiling,
        race_date,
        basis,
        plan_basis,
        intent,
        true,
    )
    .into_iter()
    .map(|(finding, _)| finding)
    .collect()
}

/// [`plan_findings`], each with the workouts its suggestions are about ([`RuleDraft::about`]),
/// workout id to date: those a move's accepted deviation of that finding covers (move SPEC AC 110,
/// 120, 122); and the problems they name ([`RuleDraft::problem`]), which a move's warning shows.
/// With `down_weeks_exempt` false, as a user's move is judged, rule 1 holds a down week and the week
/// after it to their levels too (QA-4).
///
/// Findings come in the order first raised, as Kotlin's `linkedMapOf` does; each detail's
/// `workouts` and `problems` are sorted (`BTreeMap`/`BTreeSet`) rather than in insertion order — a
/// documented deviation with no consumer yet, which the MoveCheck batch revisits (DECISIONS.md).
#[allow(clippy::too_many_arguments)]
pub fn plan_finding_targets(
    plan: &AnalysedPlan,
    today: NaiveDate,
    runs_per_week: i32,
    ceiling: Option<f64>,
    race_date: Option<NaiveDate>,
    basis: &ProgressionBasis,
    plan_basis: Option<ProgressionBasis>,
    intent: &PlanIntent,
    down_weeks_exempt: bool,
) -> Vec<(PlanFinding, FindingDetail)> {
    let checked: BTreeSet<Rule> = Rule::ALL
        .iter()
        .copied()
        .filter(|rule| rule.checks(plan.method.id(), intent.plan_type))
        .collect();
    let mut input = plan_input(
        plan,
        today,
        runs_per_week,
        ceiling,
        race_date,
        basis,
        plan_basis,
        intent,
    );
    input.down_weeks_exempt = down_weeks_exempt;
    let mut order: Vec<PlanFinding> = Vec::new();
    let mut workouts: BTreeMap<PlanFinding, BTreeMap<i64, NaiveDate>> = BTreeMap::new();
    let mut problems: BTreeMap<PlanFinding, BTreeSet<String>> = BTreeMap::new();
    let mut reasons: BTreeMap<PlanFinding, Vec<String>> = BTreeMap::new();
    for draft in drafts(&input).into_iter().filter(|draft| {
        draft
            .target
            .as_ref()
            .is_none_or(|target| target.date >= today)
    }) {
        let Some(rule) = Rule::of(&draft.rule_id).filter(|rule| checked.contains(rule)) else {
            continue;
        };
        let finding = PlanFinding::new(
            rule,
            draft
                .target
                .as_ref()
                .map(|target| target.date)
                .or(draft.date)
                .map(monday_on_or_before),
        );
        if !order.contains(&finding) {
            order.push(finding.clone());
            workouts.insert(finding.clone(), BTreeMap::new());
            problems.insert(finding.clone(), BTreeSet::new());
            reasons.insert(finding.clone(), Vec::new());
        }
        if let Some(about) = draft.about() {
            workouts
                .get_mut(&finding)
                .expect("a finding has its workouts")
                .insert(about.workout.id, about.date);
        }
        for cut in &draft.edits {
            workouts
                .get_mut(&finding)
                .expect("a finding has its workouts")
                .insert(cut.run.workout.id, cut.run.date);
        }
        if let Some(problem) = &draft.problem {
            problems
                .get_mut(&finding)
                .expect("a finding has its problems")
                .insert(problem.clone());
        }
        let reason = draft
            .finding
            .clone()
            .unwrap_or_else(|| draft.reason.clone());
        let reasons = reasons
            .get_mut(&finding)
            .expect("a finding has its reasons");
        if !reasons.contains(&reason) {
            reasons.push(reason);
        }
    }
    order
        .into_iter()
        .map(|finding| {
            let detail = FindingDetail {
                workouts: workouts.remove(&finding).unwrap_or_default(),
                problems: problems.remove(&finding).unwrap_or_default(),
                reasons: reasons.remove(&finding).unwrap_or_default(),
            };
            (finding, detail)
        })
        .collect()
}

/// The input [`plan_checks`] and [`plan_findings`] judge `plan` with: the plan alone, with no
/// history.
#[allow(clippy::too_many_arguments)]
fn plan_input(
    plan: &AnalysedPlan,
    today: NaiveDate,
    runs_per_week: i32,
    ceiling: Option<f64>,
    race_date: Option<NaiveDate>,
    basis: &ProgressionBasis,
    plan_basis: Option<ProgressionBasis>,
    intent: &PlanIntent,
) -> AnalysisInput {
    AnalysisInput {
        today,
        plan: Some(plan.clone()),
        method_known: true,
        runs_per_week,
        volume_ceiling: ceiling,
        activities: vec![],
        activities_from: today,
        wellness: vec![],
        injury_reports: vec![],
        anchor_vdot: None,
        threshold_pace_setting: None,
        race_date,
        completed_workouts: vec![],
        rejected_fingerprints: BTreeSet::new(),
        fully_labelled: true,
        calendar_spans: vec![],
        athlete_basis: basis.clone(),
        plan_basis,
        goal_time_sec: None,
        goal_before_layoff: None,
        anchor: None,
        anchor_projected: false,
        anchor_name: None,
        realign_anchor: None,
        realign_anchor_projected: false,
        threshold_settings_id: None,
        threshold_anchor_folder_id: None,
        plan_intent: intent.clone(),
        revisable: Revisable::NotBuiltHere,
        realign_input: None,
        accepted_deviations: vec![],
        down_weeks_exempt: true,
        fixed_workout_ids: BTreeSet::new(),
        judged_weeks: None,
        plan_week_limits: BTreeMap::new(),
        chains_per_run: false,
        race_days: BTreeMap::new(),
    }
}

fn drafts(input: &AnalysisInput) -> Vec<RuleDraft> {
    // An active report overrides every other rule (AC 31); the latest one sets the window.
    if let Some(report) = active_injury(input) {
        return InjuryRules::rule8(input, &report);
    }
    // A finding the athlete accepted as a move's deviation is not raised again while it applies
    // (move SPEC AC 120-126).
    let live: Vec<AcceptedDeviation> = input
        .plan
        .as_ref()
        .map(|plan| PlanDeviations::live(&input.accepted_deviations, plan))
        .unwrap_or_default();
    // Kotlin flattens a list of rule-draft functions over the input; each has the same signature, so
    // they coerce to one fn-pointer type.
    let rules: [fn(&AnalysisInput) -> Vec<RuleDraft>; 13] = [
        InjuryRules::confirm,
        LayoffRule::rule0,
        AwayRule::drafts,
        LimitedRule::drafts,
        RealignRule::drafts,
        VolumeRules::rule1,
        VolumeRules::rule2,
        QualityRules::rule3,
        QualityRules::rule4,
        VolumeRules::rule5,
        QualityRules::rule6,
        InjuryRules::rule7,
        QualityRules::threshold,
    ];
    let mut drafts = Vec::new();
    for rule in rules {
        drafts.extend(rule(input));
    }
    drafts
        .into_iter()
        .filter(|draft| {
            let about = draft.about();
            !Rule::of(&draft.rule_id)
                .map(|rule| {
                    PlanDeviations::acknowledges(
                        &live,
                        &rule,
                        about.map(|about| about.workout.id),
                        about.map(|about| about.date).or(draft.date),
                        Some(&input.plan_intent),
                    )
                })
                .unwrap_or(false)
        })
        .collect()
}

/// A draft's edit of `target` to `after_steps`, in the analysed `plan`.
struct Targeted {
    target: ClassifiedWorkout,
    after_steps: Vec<StepNode>,
    plan: AnalysedPlan,
}

fn suggestion(draft: RuleDraft, input: &AnalysisInput, calendar: bool) -> Suggestion {
    if !draft.edits.is_empty() {
        return week_suggestion(draft, input, calendar);
    }
    let target = draft.target.clone();
    let after_steps = draft.after_steps.clone();
    let before = target.as_ref().map(|target| snapshot(&target.workout));
    let read_back = target
        .as_ref()
        .and_then(|target| target.workout.doc.as_ref())
        .map(|doc| doc.steps.as_slice());
    let method = input.plan.as_ref().map(|plan| &plan.method);
    let targeted = match (&target, &after_steps) {
        (Some(target), Some(after_steps)) => Some(Targeted {
            target: target.clone(),
            after_steps: after_steps.clone(),
            plan: input
                .plan
                .clone()
                .expect("A targeted draft comes from the analysed plan"),
        }),
        _ => None,
    };
    let edit = targeted.as_ref().map(|targeted| {
        edited_workout(
            &targeted.target,
            &targeted.after_steps,
            &targeted.plan.method,
            targeted.plan.distance_unit,
        )
    });
    let preview_text = edit.as_ref().and_then(|edit| edit.preview.as_deref());
    let edited = edit.as_ref().and_then(|edit| edit.written.as_deref());
    // What the fingerprint hashes: the written edit, else the proposed steps with each unwritable
    // step marked, never the preview, so how an advisory edit is shown can change without bringing
    // back a rejected card (AC 65, 66).
    let stable_text = match (&after_steps, &edit) {
        (Some(after_steps), Some(edit)) => edit.written.clone().unwrap_or_else(|| {
            steps_text(
                after_steps,
                targeted
                    .as_ref()
                    .expect("a draft with after steps is targeted")
                    .plan
                    .distance_unit,
                workout_encoder::amount,
            )
        }),
        _ => String::new(),
    };
    let after = edit
        .as_ref()
        .map(|edit| WorkoutSnapshot::new(&edit.name, after_steps.clone(), &edit.text));
    let panes = match (&before, &after, &targeted) {
        (Some(before), Some(after), Some(targeted)) => shown_panes(
            before,
            after,
            read_back,
            preview_text,
            targeted.plan.distance_unit,
        ),
        _ => None,
    };
    let action = draft.action.clone().or_else(|| {
        target.as_ref().map(|_| {
            if calendar {
                SuggestionAction::CalendarEdit
            } else {
                SuggestionAction::WorkoutEdit
            }
        })
    });
    // An edit is only as sound as the zones it was built from, which only a fully labelled plan
    // states. A goal update or a threshold write touches no workout, so it needs neither. A revision
    // is only written for the applied plan built here, for the athlete its record names, and only
    // when every workout it changes can be written (SPEC AC 61, 75).
    let writable = match &action {
        None => false,
        Some(SuggestionAction::WorkoutEdit) => {
            edited.is_some() && input.method_known && input.fully_labelled
        }
        Some(SuggestionAction::StoreGoal { .. })
        | Some(SuggestionAction::WriteThreshold { .. }) => true,
        Some(SuggestionAction::ReviseForAway { .. }) => {
            input.method_known
                && input.fully_labelled
                && input.revisable == Revisable::Yes
                && draft.encodable
        }
        // Only the applied plan built here gets the card, so its proposal alone decides (SPEC AC 145).
        Some(SuggestionAction::Realign { proposal }) => proposal.acceptable(),
        // A calendar workout has no plan labels to trust: it is written once its own text can be
        // edited exactly.
        Some(SuggestionAction::CalendarEdit) => edited.is_some(),
        // A week card's writability is its edits' ([week_suggestion]); one without edits is advice.
        Some(SuggestionAction::TrimWeek) => false,
    };
    let group_id = draft
        .group_key
        .as_ref()
        .map(|key| format!("{}|{}", draft.rule_id, key));
    let mut compared = draft.compared_values.clone();
    if calendar {
        compared.push(CALENDAR_FINGERPRINT.to_string());
    }
    let fingerprint = fingerprint(
        &draft.rule_id,
        target.as_ref().map(|target| target.workout.id),
        &stable_text,
        &compared,
    );
    let dropped = dropped_deviations(action.as_ref(), target.as_ref(), input);
    let dropped = if writable { dropped } else { Vec::new() };
    let mut notes = draft.notes.clone();
    notes.extend(PlanDeviations::dropped_notes(&dropped));
    let advisory_reason = if matches!(action, Some(SuggestionAction::ReviseForAway { .. })) {
        input.revisable.reason().map(str::to_string)
    } else if matches!(action, Some(SuggestionAction::CalendarEdit)) && !writable {
        Some(CALENDAR_UNWRITABLE.to_string())
    } else {
        None
    };
    let volume_unit = method.and_then(|method| after.is_some().then(|| method.volume_unit()));
    let change = (draft
        .change
        .or_else(|| Rule::of(&draft.rule_id).and_then(|rule| rule.change())))
    .filter(|_| after.is_some());
    let mut suggestion = Suggestion::new(
        &draft.rule_id,
        &draft.reason,
        &draft.citation,
        target.as_ref().map(|target| target.workout.id),
        target.as_ref().map(|target| target.date),
        group_id.as_deref(),
        writable,
        panes.as_ref().map(|panes| panes.0.clone()).or(before),
        panes.as_ref().map(|panes| panes.1.clone()).or(after),
        draft.current_value.as_deref(),
        draft.proposed_value.as_deref(),
        &fingerprint,
    );
    suggestion.action = action;
    suggestion.threshold = draft.threshold.clone();
    suggestion.target_kind = target
        .as_ref()
        .map(|target| target.kind)
        .or_else(|| draft.subject.as_ref().map(|subject| subject.kind));
    suggestion.after_volume = targeted
        .as_ref()
        .map(|targeted| running_volume(&targeted.plan, &targeted.target, &targeted.after_steps));
    suggestion.volume_unit = volume_unit;
    suggestion.change = change;
    suggestion.plan_diff = draft.plan_diff.clone();
    suggestion.notes = notes;
    suggestion.advisory_reason = advisory_reason;
    suggestion.walks_counted = targeted
        .as_ref()
        .is_some_and(|targeted| targeted.plan.walks_counted);
    suggestion.problem = draft.problem.clone();
    suggestion.calendar_workout = calendar;
    suggestion.title = draft.title.clone();
    suggestion.subject_workout_id = draft.about().map(|about| about.workout.id);
    suggestion.subject_date = target
        .as_ref()
        .map(|target| target.date)
        .or(draft.date)
        .or_else(|| draft.subject.as_ref().map(|subject| subject.date));
    suggestion.finding_text = draft.finding.clone();
    suggestion
}

/// Rule 1's week card from `draft` (DOMAIN "§6 rule 1"): each of its [`RuleDraft::edits`] as a
/// [`WeekEdit`], writable when its edit can be written exactly and, on a plan, the plan's method is
/// known and its workouts labelled, as a single workout edit is; the card is writable while any is.
/// Its diff rows name each workout's cut, and its notes the ones the athlete must make and what the
/// week comes to without them. Its fingerprint hashes every edit, so a change to any brings a
/// rejected card back.
fn week_suggestion(draft: RuleDraft, input: &AnalysisInput, calendar: bool) -> Suggestion {
    let plan = input
        .plan
        .as_ref()
        .expect("A week card comes from the analysed plan");
    let unit = plan.distance_unit;
    let v = |x: f64| format_volume(&plan.method, x, unit);
    let plan_writable = calendar || (input.method_known && input.fully_labelled);
    let shown = |x: f64| shown_volume(&plan.method, unit, x);
    let built: Vec<(WeekEdit, String)> = draft
        .edits
        .iter()
        .map(|cut| {
            let edit = edited_workout(&cut.run, &cut.steps, &plan.method, unit);
            let stable = edit
                .written
                .clone()
                .unwrap_or_else(|| steps_text(&cut.steps, unit, workout_encoder::amount));
            let mut week_edit = WeekEdit::new(
                cut.run.workout.id,
                cut.run.date,
                cut.run.kind,
                snapshot(&cut.run.workout),
                WorkoutSnapshot::new(&edit.name, Some(cut.steps.clone()), &edit.text),
                cut.cut,
                cut.run.volume - cut.cut,
                plan.method.volume_unit(),
                edit.written.is_some() && plan_writable,
            );
            // Each row's figures as shown, its cut their difference, so the rows add up as the
            // reason's do.
            week_edit.shown_cut = shown(cut.run.volume) - shown(cut.run.volume - cut.cut);
            (week_edit, format!("{}:{}", cut.run.workout.id, stable))
        })
        .collect();
    let edits: Vec<WeekEdit> = built
        .iter()
        .map(|(week_edit, _)| week_edit.clone())
        .collect();
    // A spike card moves what it cuts onto other runs, so it is written whole or not at all: never
    // its additions alone.
    let whole = draft.rule_id == RuleIds::rule(9);
    let writable = if whole {
        edits.iter().all(|week_edit| week_edit.writable)
    } else {
        edits.iter().any(|week_edit| week_edit.writable)
    };
    // Kotlin's associate keeps the last.
    let mut volumes: BTreeMap<i64, f64> = BTreeMap::new();
    for cut in &draft.edits {
        volumes.insert(cut.run.workout.id, cut.run.volume);
    }
    // A cut as its row shows it, −, or + for volume a spike card moves onto an easy run.
    let signed = |cut: f64| {
        if cut < 0.0 {
            format!("+{}", v(-cut))
        } else {
            format!("\u{2212}{}", v(cut))
        }
    };
    let rows: Vec<PlanDiffLine> = edits
        .iter()
        .map(|week_edit| {
            let yourself = if week_edit.writable { "" } else { ", yourself" };
            PlanDiffLine {
                label: format!(
                    "{} \u{00B7} {}",
                    format_short_date(week_edit.date),
                    week_edit.before.name
                ),
                now: v(volumes[&week_edit.workout_id]),
                proposed: Some(format!(
                    "{} ({}{})",
                    v(week_edit.volume_after),
                    signed(week_edit.shown_cut),
                    yourself
                )),
            }
        })
        .collect();
    let by_hand: Vec<WeekEdit> = edits
        .iter()
        .filter(|week_edit| !week_edit.writable)
        .cloned()
        .collect();
    let names: String = by_hand
        .iter()
        .map(|week_edit| {
            format!(
                "{} {}, {}",
                format_short_date(week_edit.date),
                week_edit.before.name,
                signed(week_edit.shown_cut)
            )
        })
        .collect::<Vec<String>>()
        .join("; ");
    let these = if by_hand.len() == 1 {
        "this one"
    } else {
        "these"
    };
    let hand_notes: Vec<String> = if by_hand.is_empty() {
        Vec::new()
    } else if whole {
        vec![format!(
            "RunningCoach can't rewrite {} exactly: {}. Accept can't write the card whole, so make every change in the table yourself in intervals.icu.",
            these, names
        )]
    } else if !writable {
        Vec::new()
    } else {
        vec![format!(
            "RunningCoach can't rewrite {} exactly, so make {} yourself in intervals.icu: {}. Accept applies the rest, {} short of the full cut until you do.",
            these,
            if by_hand.len() == 1 { "it" } else { "them" },
            names,
            v(by_hand.iter().map(|week_edit| week_edit.shown_cut).sum::<f64>())
        )]
    };
    let dropped: Vec<AcceptedDeviation> = if calendar || !writable {
        Vec::new()
    } else {
        let live = PlanDeviations::live(&input.accepted_deviations, plan);
        let mut dropped: Vec<AcceptedDeviation> = Vec::new();
        for week_edit in edits.iter().filter(|week_edit| week_edit.writable) {
            for deviation in PlanDeviations::involving(&live, Some(week_edit.workout_id)) {
                if !dropped.contains(&deviation) {
                    dropped.push(deviation);
                }
            }
        }
        dropped
    };
    let mut compared = draft.compared_values.clone();
    if calendar {
        compared.push(CALENDAR_FINGERPRINT.to_string());
    }
    let fingerprint = fingerprint(
        &draft.rule_id,
        None,
        &built
            .iter()
            .map(|(_, second)| second.as_str())
            .collect::<Vec<&str>>()
            .join("\n"),
        &compared,
    );
    let group_id = draft
        .group_key
        .as_ref()
        .map(|key| format!("{}|{}", draft.rule_id, key));
    let mut notes = draft.notes.clone();
    notes.extend(hand_notes);
    notes.extend(PlanDeviations::dropped_notes(&dropped));
    let advisory_reason = (calendar && !writable).then(|| CALENDAR_UNWRITABLE.to_string());
    let mut suggestion = Suggestion::new(
        &draft.rule_id,
        &draft.reason,
        &draft.citation,
        None,
        None,
        group_id.as_deref(),
        writable,
        None,
        None,
        None,
        None,
        &fingerprint,
    );
    suggestion.action = draft.action.clone();
    suggestion.plan_diff = rows;
    suggestion.notes = notes;
    suggestion.advisory_reason = advisory_reason;
    suggestion.walks_counted = plan.walks_counted;
    suggestion.problem = draft.problem.clone();
    suggestion.calendar_workout = calendar;
    suggestion.title = draft.title.clone();
    suggestion.week_edits = edits;
    suggestion.subject_date = draft.date;
    suggestion.finding_text = draft.finding.clone();
    suggestion
}

/// What a calendar suggestion's fingerprint also hashes, so it never matches a plan workout's
/// suggestion.
const CALENDAR_FINGERPRINT: &str = "calendar event";

/// Why a calendar workout's edit is advisory: its text cannot be rewritten as it reads (DOMAIN
/// "Calendar workouts").
pub const CALENDAR_UNWRITABLE: &str = "RunningCoach can't rewrite this calendar workout's text exactly, so it won't change it; edit it in intervals.icu";

/// The live accepted deviations of the sessions accepting `action` changes, which their record then
/// drops (move SPEC AC 150, 152): a workout edit's `target`'s, or those of the workouts an Away
/// card's revision changes from its first day on, its revised workouts laid out as Accept lays them
/// out.
fn dropped_deviations(
    action: Option<&SuggestionAction>,
    target: Option<&ClassifiedWorkout>,
    input: &AnalysisInput,
) -> Vec<AcceptedDeviation> {
    let Some(plan) = input.plan.as_ref() else {
        return Vec::new();
    };
    match action {
        Some(SuggestionAction::WorkoutEdit) => PlanDeviations::involving(
            &PlanDeviations::live(&input.accepted_deviations, plan),
            target.map(|target| target.workout.id),
        ),
        Some(SuggestionAction::ReviseForAway { ops, .. }) => {
            let first = input.first_changeable_day();
            let dated: Vec<(PlanWorkout, NaiveDate)> = plan
                .workouts
                .iter()
                .map(|workout| (workout.workout.clone(), workout.date))
                .collect();
            let revised = plan_revision::workouts(
                &dated,
                ops,
                first - Duration::days(1),
                monday_on_or_before(first),
            );
            PlanDeviations::carry_default(&input.accepted_deviations, plan, &revised)
                .dropped
                .into_iter()
                .filter(|deviation| deviation.date >= first)
                .collect()
        }
        _ => Vec::new(),
    }
}

/// `before` and `after` with the text the diff shows ([`WorkoutSnapshot::shown`]) rendered alike, so
/// the panes differ only where the steps do (SPEC AC 118); the texts written and compared stay as
/// they are. An edited description (`preview_text`) is shown with each step line as the encoder
/// writes it in that line's unit; proposed steps that are not an edit, against the read-back steps
/// written the same way. Titles stay as they are: a new title is written. None when the read-back
/// steps cannot be rendered so. Steps that are not an edit are written with paces per `unit`.
fn shown_panes(
    before: &WorkoutSnapshot,
    after: &WorkoutSnapshot,
    read_back: Option<&[StepNode]>,
    preview_text: Option<&str>,
    unit: DistanceUnit,
) -> Option<(WorkoutSnapshot, WorkoutSnapshot)> {
    let after_steps = after.steps.as_ref()?;
    let steps = read_back?;
    let texts = if preview_text.is_some() {
        let shown_before = workout_text_editor::normalised(&before.text, steps)?;
        let edited = workout_text_editor::edit_in_unit(&shown_before, steps, after_steps, unit)?;
        (
            shown_before,
            workout_text_editor::normalised(&edited, after_steps)?,
        )
    } else {
        (
            steps_text(steps, unit, workout_encoder::shown_amount),
            steps_text(after_steps, unit, workout_encoder::shown_amount),
        )
    };
    Some((
        WorkoutSnapshot {
            shown: format!("{}\n{}", before.name, texts.0),
            ..before.clone()
        },
        WorkoutSnapshot {
            shown: format!("{}\n{}", after.name, texts.1),
            ..after.clone()
        },
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::availability::Availability;
    use crate::calendar_span::{CalendarSpan, InjuryCalendarReport};
    use crate::plan_intent::PlanIntent;
    use crate::revisable::Revisable;
    use crate::span_kind::SpanKind;
    use std::collections::BTreeSet;

    fn d(y: i32, m: u32, day: u32) -> NaiveDate {
        NaiveDate::from_ymd_opt(y, m, day).expect("a real date")
    }

    fn input(today: NaiveDate, calendar_spans: Vec<CalendarSpan>) -> AnalysisInput {
        AnalysisInput {
            today,
            plan: None,
            method_known: true,
            runs_per_week: 3,
            volume_ceiling: None,
            activities: vec![],
            activities_from: today,
            wellness: vec![],
            injury_reports: vec![],
            anchor_vdot: None,
            threshold_pace_setting: None,
            race_date: None,
            completed_workouts: vec![],
            rejected_fingerprints: BTreeSet::new(),
            fully_labelled: true,
            calendar_spans,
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
        }
    }

    /// An open calendar injury report is the active injury; one resolved on another date is not.
    #[test]
    fn active_injury_reads_open_and_resolved_calendar_reports() {
        let today = d(2027, 3, 10);
        let open = CalendarSpan {
            external_id: Some(InjuryCalendarReport::active_id("evt1")),
            ..CalendarSpan::new(
                1,
                SpanKind::Sick,
                d(2027, 3, 8),
                d(2027, 3, 9),
                "Sick",
                None,
                Availability::Unavailable,
            )
        };
        let report = active_injury(&input(today, vec![open])).expect("the open report is active");
        assert_eq!(report.start_date, d(2027, 3, 8));
        assert!(report.from_calendar);
        assert_eq!(report.calendar_event_id, Some(1));
        assert!(report.active());

        let resolved_id = InjuryCalendarReport::resolved_id(
            Some(InjuryCalendarReport::active_id("evt1").as_str()),
            d(2027, 3, 9),
        )
        .expect("a resolved id");
        let resolved = CalendarSpan {
            external_id: Some(resolved_id),
            ..CalendarSpan::new(
                1,
                SpanKind::Sick,
                d(2027, 3, 8),
                d(2027, 3, 9),
                "Sick",
                None,
                Availability::Unavailable,
            )
        };
        assert!(active_injury(&input(today, vec![resolved])).is_none());
    }

    /// A SICK span that stops training and covers today is an active injury without a report marker.
    #[test]
    fn a_stops_training_span_covering_today_is_an_active_injury() {
        let today = d(2027, 3, 10);
        let span = CalendarSpan::new(
            2,
            SpanKind::Sick,
            d(2027, 3, 9),
            d(2027, 3, 11),
            "Sick",
            None,
            Availability::Unavailable,
        );
        let report = active_injury(&input(today, vec![span])).expect("the sick span is active");
        assert_eq!(report.start_date, d(2027, 3, 9));
        assert!(report.from_calendar);
        assert!(report.resolved_on.is_none());
    }
}
