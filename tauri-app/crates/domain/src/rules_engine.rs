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

use crate::num::KotlinSum;
use std::cmp::Ordering;
use std::collections::{BTreeMap, BTreeSet};

use chrono::{Duration, NaiveDate};
use indexmap::IndexMap;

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
/// Findings come in the order first raised, as Kotlin's `linkedMapOf` does; each detail's `problems`
/// keep the order first named (Kotlin's `linkedSetOf`), so a move's warning reads them in the
/// oracle's order. Its `workouts` keep the order first named too (Kotlin's `mutableMapOf`): a
/// move's violation lists them, and a delete stores its finding for the first.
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
    let mut workouts: BTreeMap<PlanFinding, IndexMap<i64, NaiveDate>> = BTreeMap::new();
    let mut problems: BTreeMap<PlanFinding, indexmap::IndexSet<String>> = BTreeMap::new();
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
            workouts.insert(finding.clone(), IndexMap::new());
            problems.insert(finding.clone(), indexmap::IndexSet::new());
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
            v(by_hand.iter().map(|week_edit| week_edit.shown_cut).kotlin_sum())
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
    use crate::anchor::{self, AnchorCandidate, AnchorSource};
    use crate::availability::Availability;
    use crate::calendar_span::{CalendarSpan, InjuryCalendarReport};
    use crate::constants::{FIVE_K_M, LOOKBACK_WEEKS, METERS_PER_MILE};
    use crate::move_check;
    use crate::num;
    use crate::plan_intent::PlanIntent;
    use crate::revisable::Revisable;
    use crate::rule_fixtures;
    use crate::run_activity::RunActivity;
    use crate::span_kind::SpanKind;
    use crate::suggestion_diff::Change;
    use crate::threshold_basis::ThresholdBasis;
    use crate::vdot::{pace_sec_per_mi, ZonePoint};
    use crate::week_cards;
    use crate::wellness::WellnessRecord;
    use crate::workout_model::{step_labels, PaceBand, RepeatBlock, StepIntensity};
    use chrono::{Datelike, NaiveDateTime, NaiveTime, Weekday};
    use std::collections::{BTreeSet, HashMap, HashSet};
    use std::sync::LazyLock;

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
            external_id: Some(InjuryCalendarReport::active_id(
                "00000000-0000-0000-0000-000000000001",
            )),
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
            Some(InjuryCalendarReport::active_id("00000000-0000-0000-0000-000000000001").as_str()),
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

    /// The Kotlin test's own restatement of the calendar source suffix (`injury_rules`' is private;
    /// mirroring Kotlin is faithful).
    const CALENDAR_SOURCE: &str = " (from your intervals.icu calendar)";
    /// The Kotlin companion's `SETTINGS_ID`.
    const SETTINGS_ID: i64 = 42;
    /// The Kotlin companion's `SETTING_OFFSET_SEC`.
    const SETTING_OFFSET_SEC: f64 = 20.0;
    /// The Kotlin companion's `RACE_GPS_M` and `RACE_SEC`: a 5K run over 5.06 km by GPS in 28:07.
    const RACE_GPS_M: f64 = 5060.0;
    const RACE_SEC: f64 = 1687.0;

    /// The Kotlin `hillDescription` (trimIndent: no trailing newline), byte for byte.
    const HILL_DESCRIPTION: &str = r#"Keep it conversational.

- easy 3mi 9:20/mi-9:40/mi Pace intensity=active

6x
- hill sprints 10s 6:00/mi-6:30/mi Pace intensity=interval
- walk back 90s 12:00/mi-14:00/mi Pace intensity=rest

- easy 1mi 9:20/mi-9:40/mi Pace intensity=active"#;

    /// The Kotlin `longDescription` (trimIndent: no trailing newline), byte for byte.
    const LONG_DESCRIPTION: &str = r#"- long 10mi 9:00/mi-9:30/mi Pace intensity=active

4x
- strides 20s 6:00/mi-6:30/mi Pace intensity=active
- walk back 60s 12:00/mi-14:00/mi Pace intensity=rest"#;

    /// The AC 64 `shown` distance regex: a whole distance with one decimal, as the panes show every
    /// amount alike (COORD-3). `fancy_regex` carries the Kotlin pattern's lookaround verbatim.
    static SHOWN_DISTANCE: LazyLock<fancy_regex::Regex> = LazyLock::new(|| {
        fancy_regex::Regex::new(r"(?<= )(\d+)(mi|km)(?= )").expect("a valid regex")
    });

    /// Kotlin's `List<Suggestion>.single()`.
    fn single(suggestions: &[Suggestion]) -> Suggestion {
        assert_eq!(1, suggestions.len(), "expected exactly one suggestion");
        suggestions[0].clone()
    }

    /// Kotlin's `List<Suggestion>.single { pred }`.
    fn single_by(suggestions: &[Suggestion], pred: impl Fn(&Suggestion) -> bool) -> Suggestion {
        let matches: Vec<Suggestion> = suggestions.iter().filter(|s| pred(s)).cloned().collect();
        assert_eq!(1, matches.len(), "expected exactly one matching suggestion");
        matches.into_iter().next().expect("one match")
    }

    /// Kotlin's `List<Suggestion>.keys()`.
    fn keys(suggestions: &[Suggestion]) -> Vec<(String, Option<i64>)> {
        suggestions
            .iter()
            .map(|s| (s.rule_id.clone(), s.target_workout_id))
            .collect()
    }

    /// The Kotlin `span` helper: a "Calf strain" span, `canTrainSports` defaulting to null.
    fn span(
        kind: SpanKind,
        first: NaiveDate,
        last: NaiveDate,
        availability: Availability,
        sports: Option<Vec<String>>,
    ) -> CalendarSpan {
        CalendarSpan {
            can_train_sports: sports,
            ..CalendarSpan::new(70, kind, first, last, "Calf strain", None, availability)
        }
    }

    /// Kotlin's `List<Suggestion>.withoutCalendarSource()`.
    fn without_calendar_source(suggestions: &[Suggestion]) -> Vec<Suggestion> {
        suggestions
            .iter()
            .map(|s| {
                let mut copy = s.clone();
                if let Some(stripped) = copy.reason.strip_suffix(CALENDAR_SOURCE) {
                    copy.reason = stripped.to_string();
                }
                copy
            })
            .collect()
    }

    /// The Kotlin `mixed`: a five-workout plan (easy runs on days 0 and 4, a T session over its cap on
    /// day 1, an I session as a second quality day on day 3, an 8 mi long run on day 6).
    fn mixed() -> AnalysedPlan {
        let workouts = vec![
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
                rule_fixtures::session(4, rule_fixtures::t_rep(1.0)),
                "Run 2",
            ),
            rule_fixtures::workout(
                3,
                3,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 3",
            ),
            rule_fixtures::workout(
                4,
                4,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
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
        ];
        rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None)
    }

    /// The Kotlin `mixedInput`: the fixture input over [`mixed`] with a 25 mi ceiling, the fixture VDOT
    /// and, with `with_wellness`, one wellness record.
    fn mixed_input(with_wellness: bool) -> AnalysisInput {
        let mut input = rule_fixtures::input(Some(mixed()), rule_fixtures::start());
        input.volume_ceiling = Some(rule_fixtures::mi(25.0));
        input.anchor_vdot = Some(rule_fixtures::VDOT);
        input.wellness = if with_wellness {
            vec![WellnessRecord {
                date: rule_fixtures::start() - Duration::days(1),
                values: HashMap::from([("injury".to_string(), 3.0)]),
            }]
        } else {
            vec![]
        };
        input
    }

    /// The AC 64 `shown`: each line without the encoder's default intensity token, and a whole distance
    /// with one decimal, as the panes show every amount alike (COORD-3).
    fn shown(text: &str) -> Vec<String> {
        text.lines()
            .map(|line| {
                let stripped = line.replace(" intensity=active", "");
                SHOWN_DISTANCE
                    .replace_all(&stripped, |caps: &fancy_regex::Captures| {
                        format!("{}.0{}", &caps[1], &caps[2])
                    })
                    .into_owned()
            })
            .collect()
    }

    /// Mirrors `RulesEngineTest.kt`'s `analysing identical inputs twice gives equal suggestions in
    /// equal order (AC 28)`.
    #[test]
    fn analysing_identical_inputs_twice_gives_equal_suggestions_in_equal_order_ac_28() {
        let first = analyse(&mixed_input(true));

        assert!(!first.is_empty());
        assert_eq!(first, analyse(&mixed_input(true)));
    }

    /// Mirrors `RulesEngineTest.kt`'s `suggestions run confirm, rule 8, rule 0, Away, Limited, rules 1
    /// to 7, threshold, by date then id, undated last (AC 29)`.
    #[test]
    fn suggestions_run_confirm_rule_8_rule_0_away_limited_rules_1_to_7_threshold_by_date_then_id_undated_last_ac_29(
    ) {
        assert_eq!(
            vec![
                (RuleIds::INJURY_CONFIRM.to_string(), None),
                (RuleIds::rule(1), None),
                (RuleIds::rule(3), Some(2)),
                (RuleIds::rule(6), Some(3)),
                (RuleIds::THRESHOLD.to_string(), None),
            ],
            keys(&analyse(&mixed_input(true))),
        );
        // Rule 1's one card for the week trims both easy runs, in date order.
        assert_eq!(
            vec![1, 4],
            week_cards::week_edit_ids(&analyse(&mixed_input(true)))
        );

        // Two runs on one day, each trimmed on its own, run by id, and rule 1's undated week card after them.
        let same_day = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    7,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 7",
                ),
                rule_fixtures::workout(
                    6,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 6",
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
        let mut limited_input =
            rule_fixtures::input(Some(same_day.clone()), rule_fixtures::start());
        limited_input.calendar_spans = vec![rule_fixtures::limited_days(2, 2, 3.0)];
        let limited = analyse(&limited_input);
        assert_eq!(
            vec![Some(6), Some(7)],
            limited
                .iter()
                .filter(|s| s.rule_id == RuleIds::LIMITED)
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );
        let mut rule1_input = rule_fixtures::input(Some(same_day), rule_fixtures::start());
        rule1_input.volume_ceiling = Some(rule_fixtures::mi(4.0));
        rule1_input.calendar_spans = vec![rule_fixtures::limited_days(2, 2, 3.0)];
        let rule1 = analyse(&rule1_input);
        assert_eq!(
            vec![
                (RuleIds::LIMITED.to_string(), Some(6)),
                (RuleIds::LIMITED.to_string(), Some(7)),
                (RuleIds::rule(1), None),
            ],
            keys(&rule1)
                .into_iter()
                .filter(|(first, _)| first != RuleIds::AWAY)
                .collect::<Vec<_>>(),
        );

        // An Away card and a Limited card follow rule 0's place (SPEC AC 61, 80).
        let spans = vec![
            span(
                SpanKind::Away,
                rule_fixtures::start() + Duration::days(3),
                rule_fixtures::start() + Duration::days(3),
                Availability::Unavailable,
                None,
            ),
            span(
                SpanKind::Away,
                rule_fixtures::start() + Duration::days(6),
                rule_fixtures::start() + Duration::days(6),
                Availability::Limited,
                None,
            ),
        ];
        let mut spans_input = mixed_input(true);
        spans_input.calendar_spans = spans.clone();
        let mut seen = HashSet::new();
        let distinct: Vec<String> = analyse(&spans_input)
            .iter()
            .map(|s| s.rule_id.clone())
            .filter(|id| seen.insert(id.clone()))
            .collect();
        assert_eq!(
            vec![
                RuleIds::INJURY_CONFIRM.to_string(),
                RuleIds::AWAY.to_string(),
                RuleIds::LIMITED.to_string(),
                RuleIds::rule(1),
                RuleIds::rule(3),
                RuleIds::rule(6),
                RuleIds::THRESHOLD.to_string(),
            ],
            distinct,
        );
        // After an 11-day layoff ending yesterday, rule 0's cards come before them.
        let run_days = [Weekday::Mon, Weekday::Wed, Weekday::Fri, Weekday::Sun];
        let cutoff = rule_fixtures::start() - Duration::days(11);
        let mut runs = Vec::new();
        let mut date = rule_fixtures::start() - Duration::weeks(LOOKBACK_WEEKS as i64);
        while date < cutoff {
            if run_days.contains(&date.weekday()) {
                runs.push(RunActivity {
                    id: format!("a{date}"),
                    start_date_local: NaiveDateTime::new(
                        date,
                        NaiveTime::from_hms_opt(7, 0, 0).expect("a real time"),
                    ),
                    r#type: Some("Run".to_string()),
                    distance_m: Some(rule_fixtures::mi(5.0)),
                    moving_time_sec: Some(3000),
                    elapsed_time_sec: Some(3000),
                    race: false,
                    paired_event_id: None,
                    intervals: vec![],
                    name: None,
                    average_heartrate: None,
                    icu_training_load: None,
                });
            }
            date += Duration::days(1);
        }
        let mut layoff_input = mixed_input(true);
        layoff_input.calendar_spans = spans;
        layoff_input.activities = runs;
        let mut seen_layoff = HashSet::new();
        let with_layoff: Vec<String> = analyse(&layoff_input)
            .iter()
            .map(|s| s.rule_id.clone())
            .filter(|id| seen_layoff.insert(id.clone()))
            .collect();
        assert_eq!(
            vec![
                RuleIds::INJURY_CONFIRM.to_string(),
                RuleIds::rule(0),
                RuleIds::AWAY.to_string(),
                RuleIds::LIMITED.to_string(),
            ],
            with_layoff.iter().take(4).cloned().collect::<Vec<_>>(),
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `every suggestion has a reason, a known rule id and a book
    /// citation with a chapter (AC 30)`.
    #[test]
    fn every_suggestion_has_a_reason_a_known_rule_id_and_a_book_citation_with_a_chapter_ac_30() {
        // Kotlin's `Regex.matches` is a whole-string match, so the pattern is anchored here.
        let rule_id = fancy_regex::Regex::new(r"^(?:§6 rule [0-8]|§6 rule 8 confirm|threshold)$")
            .expect("a valid regex");
        let books = [
            "Daniels' Running Formula",
            "The Norwegian Singles Method",
            "Run Faster",
        ];
        let mut all = analyse(&mixed_input(true));
        let mut injured_input = mixed_input(true);
        injured_input.injury_reports =
            vec![InjuryReport::new(rule_fixtures::start(), "sore foot", None)];
        all.extend(analyse(&injured_input));

        assert!(all.len() > 6);
        for s in &all {
            assert!(!s.reason.trim().is_empty(), "empty reason: {s:?}");
            assert!(
                rule_id.is_match(&s.rule_id).expect("a valid regex"),
                "rule id {}",
                s.rule_id
            );
            assert!(
                s.citation.contains("ch.") && books.iter().any(|b| s.citation.contains(*b)),
                "citation {}",
                s.citation
            );
        }
    }

    /// Mirrors `RulesEngineTest.kt`'s `an unresolved injury report leaves only rule 8 suggestions,
    /// even over the ceiling (AC 31)`.
    #[test]
    fn an_unresolved_injury_report_leaves_only_rule_8_suggestions_even_over_the_ceiling_ac_31() {
        let mut input = mixed_input(true);
        input.injury_reports = vec![InjuryReport::new(rule_fixtures::start(), "sore foot", None)];
        let result = analyse(&input);

        assert!(!result.is_empty());
        assert!(
            result.iter().all(|s| s.rule_id == RuleIds::rule(8)),
            "{:?}",
            keys(&result)
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `an INJURED or SICK span covering today overrides like an open
    /// report from its first day, naming the calendar (§0b AC 32)`.
    #[test]
    fn an_injured_or_sick_span_covering_today_overrides_like_an_open_report_from_its_first_day_naming_the_calendar_sec_0b_ac_32(
    ) {
        // Begun earlier and running on, ending today, and a one-day event for today alone (no end date).
        let ranges = [
            (
                rule_fixtures::start() - Duration::days(2),
                rule_fixtures::start() + Duration::days(3),
            ),
            (
                rule_fixtures::start() - Duration::days(2),
                rule_fixtures::start(),
            ),
            (rule_fixtures::start(), rule_fixtures::start()),
        ];
        for kind in [SpanKind::Injured, SpanKind::Sick] {
            for (first, last) in ranges {
                let mut span_input = mixed_input(true);
                span_input.calendar_spans =
                    vec![span(kind, first, last, Availability::Unavailable, None)];
                let from_span = analyse(&span_input);
                let mut report_input = mixed_input(true);
                report_input.injury_reports = vec![InjuryReport::new(first, "sore calf", None)];
                let from_report = analyse(&report_input);

                assert!(
                    !from_span.is_empty()
                        && from_span.iter().all(|s| s.rule_id == RuleIds::rule(8)),
                    "{kind:?} {first} {last} {:?}",
                    keys(&from_span)
                );
                assert!(from_span
                    .iter()
                    .all(|s| s.reason.ends_with(CALENDAR_SOURCE)));
                assert_eq!(from_report, without_calendar_source(&from_span));
            }
        }
    }

    /// Mirrors `RulesEngineTest.kt`'s `an INJURED span that started 120 days ago and covers today
    /// gives the same override (§0b AC 149)`.
    #[test]
    fn an_injured_span_that_started_120_days_ago_and_covers_today_gives_the_same_override_sec_0b_ac_149(
    ) {
        let first = rule_fixtures::start() - Duration::days(120);
        let mut span_input = mixed_input(true);
        span_input.calendar_spans = vec![span(
            SpanKind::Injured,
            first,
            rule_fixtures::start() + Duration::days(10),
            Availability::Unavailable,
            None,
        )];
        let from_span = analyse(&span_input);
        let mut report_input = mixed_input(true);
        report_input.injury_reports = vec![InjuryReport::new(first, "sore calf", None)];
        let from_report = analyse(&report_input);

        assert_eq!(vec![(RuleIds::rule(8), Some(5))], keys(&from_span));
        assert_eq!(from_report, without_calendar_source(&from_span));
    }

    /// Mirrors `RulesEngineTest.kt`'s `an in-app report starting within an INJURED span gives exactly
    /// one rule 8 suggestion, from the report (§0b AC 35)`.
    #[test]
    fn an_in_app_report_starting_within_an_injured_span_gives_exactly_one_rule_8_suggestion_from_the_report_sec_0b_ac_35(
    ) {
        // Only the long run changes under rule 8 here, so one report gives one suggestion.
        let easy_week = rule_fixtures::plan(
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
                    5,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 5",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let injured = span(
            SpanKind::Injured,
            rule_fixtures::start() - Duration::days(3),
            rule_fixtures::start() + Duration::days(3),
            Availability::Unavailable,
            None,
        );
        let report = InjuryReport::new(
            rule_fixtures::start() - Duration::days(1),
            "sore calf",
            None,
        );

        let mut input = rule_fixtures::input(Some(easy_week), rule_fixtures::start());
        input.injury_reports = vec![report.clone()];
        input.calendar_spans = vec![injured];
        let result = analyse(&input);

        let only = single(&result);
        assert_eq!(RuleIds::rule(8), only.rule_id);
        assert!(!only.reason.ends_with(CALENDAR_SOURCE));
        assert!(only.reason.contains(&format_short_date(report.start_date)));
    }

    /// Mirrors `RulesEngineTest.kt`'s `a resolved in-app report never stops an INJURED span that
    /// still covers today (§0b AC 35)`.
    #[test]
    fn a_resolved_in_app_report_never_stops_an_injured_span_that_still_covers_today_sec_0b_ac_35() {
        let easy_week = rule_fixtures::plan(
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
                    5,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 5",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let injured = span(
            SpanKind::Injured,
            rule_fixtures::start() - Duration::days(3),
            rule_fixtures::start() + Duration::days(3),
            Availability::Unavailable,
            None,
        );
        let resolved = InjuryReport::new(
            rule_fixtures::start() - Duration::days(2),
            "sore calf",
            Some(rule_fixtures::start() - Duration::days(1)),
        );

        let mut input = rule_fixtures::input(Some(easy_week.clone()), rule_fixtures::start());
        input.injury_reports = vec![resolved];
        input.calendar_spans = vec![injured.clone()];
        let result = analyse(&input);
        let mut span_only_input = rule_fixtures::input(Some(easy_week), rule_fixtures::start());
        span_only_input.calendar_spans = vec![injured];
        let span_only = analyse(&span_only_input);

        assert!(
            !result.is_empty()
                && result
                    .iter()
                    .all(|s| s.rule_id == RuleIds::rule(8) && s.reason.ends_with(CALENDAR_SOURCE)),
            "{result:?}"
        );
        assert_eq!(span_only, result);
    }

    /// Mirrors `RulesEngineTest.kt`'s `a NORMAL or LIMITED INJURED or SICK span covering today gives
    /// no rule 8, a LIMITED one without running does (AC 17)`.
    #[test]
    fn a_normal_or_limited_injured_or_sick_span_covering_today_gives_no_rule_8_a_limited_one_without_running_does_ac_17(
    ) {
        let plain = analyse(&mixed_input(true));
        for kind in [SpanKind::Injured, SpanKind::Sick] {
            for availability in [Availability::Normal, Availability::Limited] {
                let covering = span(
                    kind,
                    rule_fixtures::start() - Duration::days(2),
                    rule_fixtures::start() + Duration::days(3),
                    availability,
                    None,
                );
                let mut input = mixed_input(true);
                input.calendar_spans = vec![covering];
                let result = analyse(&input);

                // A NORMAL span changes nothing; a LIMITED span's days are limited days, whose Limited
                // cards are its only change (SPEC AC 80, 81, 83).
                if availability == Availability::Limited {
                    assert!(
                        result.iter().any(|s| s.rule_id == RuleIds::LIMITED),
                        "{kind:?} {:?}",
                        keys(&result)
                    );
                    assert_eq!(
                        plain,
                        result
                            .iter()
                            .filter(|s| s.rule_id != RuleIds::LIMITED)
                            .cloned()
                            .collect::<Vec<_>>(),
                        "{kind:?} {availability:?}"
                    );
                } else {
                    assert_eq!(plain, result, "{kind:?} {availability:?}");
                }
            }
            let ride_only = span(
                kind,
                rule_fixtures::start() - Duration::days(2),
                rule_fixtures::start() + Duration::days(3),
                Availability::Limited,
                Some(vec!["Ride".to_string()]),
            );
            let mut input = mixed_input(true);
            input.calendar_spans = vec![ride_only];
            let result = analyse(&input);
            assert!(
                !result.is_empty() && result.iter().all(|s| s.rule_id == RuleIds::rule(8)),
                "{kind:?} {:?}",
                keys(&result)
            );
        }
        assert!(plain.iter().any(|s| s.rule_id != RuleIds::rule(8)));
    }

    /// Mirrors `RulesEngineTest.kt`'s parameterized `an UNAVAILABLE HOLIDAY span or away period
    /// covering today gives no rule 8 and only its Away card (§0b AC 38, SPEC AC 61)` over its two
    /// `@EnumSource` rows.
    #[test]
    fn an_unavailable_holiday_span_or_away_period_covering_today_gives_no_rule_8_and_only_its_away_card_sec_0b_ac_38_spec_ac_61(
    ) {
        for kind in [SpanKind::Holiday, SpanKind::Away] {
            let mut input = mixed_input(true);
            input.calendar_spans = vec![span(
                kind,
                rule_fixtures::start() - Duration::days(2),
                rule_fixtures::start() + Duration::days(3),
                Availability::Unavailable,
                None,
            )];
            let result = analyse(&input);

            // Its days are away days, whose Away card is its only change (SPEC AC 61).
            assert_eq!(
                analyse(&mixed_input(true)),
                result
                    .iter()
                    .filter(|s| s.rule_id != RuleIds::AWAY)
                    .cloned()
                    .collect::<Vec<_>>()
            );
            assert_eq!(
                1,
                result.iter().filter(|s| s.rule_id == RuleIds::AWAY).count()
            );
        }
    }

    /// Mirrors `RulesEngineTest.kt`'s `a suggestion on a fully encodable workout of a known method is
    /// writable (AC 62)`.
    #[test]
    fn a_suggestion_on_a_fully_encodable_workout_of_a_known_method_is_writable_ac_62() {
        let card = single(&week_cards::week_cards(&analyse(&mixed_input(true))));

        assert!(card.writable);
        let workout_one: Vec<_> = card
            .week_edits
            .iter()
            .filter(|e| e.workout_id == 1)
            .collect();
        assert_eq!(
            1,
            workout_one.len(),
            "expected exactly one week edit for workout 1"
        );
        assert!(workout_one[0].writable);
    }

    /// Mirrors `RulesEngineTest.kt`'s `a suggestion is not writable with a pace-less step, an
    /// amount-less step or an unknown method (AC 63)`.
    #[test]
    fn a_suggestion_is_not_writable_with_a_pace_less_step_an_amount_less_step_or_an_unknown_method_ac_63(
    ) {
        let no_pace = LeafStep::new(
            Some("drill"),
            Some(60),
            None,
            None,
            None,
            StepIntensity::Active,
        );
        let no_amount = LeafStep::new(
            Some(step_labels::EASY),
            None,
            None,
            None,
            Some(rule_fixtures::d_bands().e),
            StepIntensity::Active,
        );
        let mut w1 = rule_fixtures::workout(
            1,
            0,
            vec![
                StepNode::Leaf(rule_fixtures::easy_mi(6.0, step_labels::EASY)),
                StepNode::Leaf(no_pace),
            ],
            "Run 1",
        );
        w1.description = Some("raw text 1".to_string());
        let w2 = rule_fixtures::workout(
            2,
            1,
            vec![
                StepNode::Leaf(rule_fixtures::easy_mi(6.0, step_labels::EASY)),
                StepNode::Leaf(no_amount),
            ],
            "Run 2",
        );
        let w3 = rule_fixtures::workout(
            3,
            2,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            "Run 3",
        );
        let w4 = rule_fixtures::workout(
            4,
            6,
            vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
            "Run 4",
        );
        let plan = rule_fixtures::plan(&[w1, w2, w3, w4], rule_fixtures::danjels(), None);
        let mut known_input = rule_fixtures::input(Some(plan.clone()), rule_fixtures::start());
        known_input.volume_ceiling = Some(rule_fixtures::mi(20.0));
        let known = week_cards::week_edits(&analyse(&known_input));

        // The long run is cut to its share of the week too, and is written as the easy run is.
        let writable: BTreeMap<i64, bool> =
            known.iter().map(|e| (e.workout_id, e.writable)).collect();
        assert_eq!(
            BTreeMap::from([(1, false), (2, false), (3, true), (4, true)]),
            writable
        );
        assert_eq!(
            "raw text 1",
            known
                .iter()
                .find(|e| e.workout_id == 1)
                .expect("a week edit for workout 1")
                .before
                .text
        );

        let mut unknown_input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        unknown_input.volume_ceiling = Some(rule_fixtures::mi(20.0));
        unknown_input.method_known = false;
        let unknown = analyse(&unknown_input);
        assert!(
            !unknown.is_empty()
                && unknown.iter().all(|s| !s.writable)
                && week_cards::week_edits(&unknown).iter().all(|e| !e.writable)
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `a workout with no or a blank description is advisory, its
    /// proposal only previewed (AC 8)`.
    #[test]
    fn a_workout_with_no_or_a_blank_description_is_advisory_its_proposal_only_previewed_ac_8() {
        let mut read_back = rule_fixtures::easy_mi(6.0, step_labels::EASY);
        read_back.duration_sec = Some(6 * 600);
        let mut w1 = rule_fixtures::workout(1, 0, vec![StepNode::Leaf(read_back)], "Run 1");
        w1.description = None;
        let mut w2 = rule_fixtures::workout(
            2,
            1,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            "Run 2",
        );
        w2.description = None;
        let mut w3 = rule_fixtures::workout(
            3,
            2,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            "Run 3",
        );
        w3.description = Some("  ".to_string());
        let w4 = rule_fixtures::workout(
            4,
            6,
            vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
            "Run 4",
        );
        let plan = rule_fixtures::plan(&[w1, w2, w3, w4], rule_fixtures::danjels(), None);
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.volume_ceiling = Some(rule_fixtures::mi(20.0));
        let known = week_cards::week_edits(&analyse(&input));

        // The long run, written as the app writes it, is cut to its share of the week and can be written.
        let writable: BTreeMap<i64, bool> =
            known.iter().map(|e| (e.workout_id, e.writable)).collect();
        assert_eq!(
            BTreeMap::from([(1, false), (2, false), (3, false), (4, true)]),
            writable
        );
        assert!(
            known.iter().all(|e| !e.after.text.trim().is_empty()),
            "{known:?}"
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `a proposal with an amount-less step is not writable, and its
    /// marker is never in a write payload (AC 10)`.
    #[test]
    fn a_proposal_with_an_amount_less_step_is_not_writable_and_its_marker_is_never_in_a_write_payload_ac_10(
    ) {
        let no_amount = LeafStep::new(
            Some(step_labels::EASY),
            None,
            None,
            None,
            Some(rule_fixtures::d_bands().e),
            StepIntensity::Active,
        );
        let encoded = workout_encoder::encode(
            &[StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            DistanceUnit::MI,
        )
        .expect("a fully encodable doc encodes");
        let mut w1 = rule_fixtures::workout(
            1,
            0,
            vec![
                StepNode::Leaf(rule_fixtures::easy_mi(6.0, step_labels::EASY)),
                StepNode::Leaf(no_amount),
            ],
            "Run 1",
        );
        w1.description = Some(encoded);
        let w2 = rule_fixtures::workout(
            2,
            1,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            "Run 2",
        );
        let w3 = rule_fixtures::workout(
            3,
            2,
            vec![StepNode::Leaf(rule_fixtures::easy_mi(
                6.0,
                step_labels::EASY,
            ))],
            "Run 3",
        );
        let w4 = rule_fixtures::workout(
            4,
            6,
            vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
            "Run 4",
        );
        let plan = rule_fixtures::plan(&[w1, w2, w3, w4], rule_fixtures::danjels(), None);
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.volume_ceiling = Some(rule_fixtures::mi(20.0));
        let edits = week_cards::week_edits(&analyse(&input));
        let incomplete: Vec<_> = edits.iter().filter(|e| e.workout_id == 1).collect();
        assert_eq!(
            1,
            incomplete.len(),
            "expected exactly one week edit for workout 1"
        );
        let incomplete = incomplete[0];
        let payloads: Vec<String> = edits
            .iter()
            .filter(|e| e.writable)
            .map(|e| e.after.text.clone())
            .collect();

        assert!(!incomplete.writable);
        assert!(
            incomplete.after.text.contains(INCOMPLETE_STEP),
            "{}",
            incomplete.after.text
        );
        assert!(
            !payloads.is_empty() && payloads.iter().all(|p| !p.contains(INCOMPLETE_STEP)),
            "{payloads:?}"
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `a targeted suggestion diffs title and text line by line, an
    /// advisory has no diff but both values (AC 64)`.
    #[test]
    fn a_targeted_suggestion_diffs_title_and_text_line_by_line_an_advisory_has_no_diff_but_both_values_ac_64(
    ) {
        let strides = StepNode::Repeat(RepeatBlock {
            reps: 6,
            steps: vec![
                LeafStep::new(
                    Some(step_labels::STRIDES),
                    Some(20),
                    None,
                    None,
                    Some(rule_fixtures::d_bands().r.expect("the Daniels R band")),
                    StepIntensity::Active,
                ),
                LeafStep::new(
                    Some(step_labels::WALK_BACK),
                    Some(60),
                    None,
                    None,
                    Some(rule_fixtures::d_bands().rest),
                    StepIntensity::Rest,
                ),
            ],
        });
        let plan = rule_fixtures::plan(
            &[
                rule_fixtures::workout(
                    1,
                    0,
                    vec![
                        StepNode::Leaf(rule_fixtures::easy_mi(6.0, step_labels::EASY)),
                        strides,
                    ],
                    "Run 1",
                ),
                rule_fixtures::workout(
                    2,
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        // A limited day trims the easy run on its own, a single-workout edit.
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.calendar_spans = vec![rule_fixtures::limited_days(0, 0, 3.0)];
        input.anchor_vdot = Some(rule_fixtures::VDOT);
        let result = analyse(&input);
        let s = result
            .iter()
            .find(|s| s.target_workout_id == Some(1))
            .expect("a suggestion targeting workout 1");
        let diff = s.diff();
        let before = s.before.as_ref().expect("a before snapshot");
        let after = s.after.as_ref().expect("an after snapshot");

        // The diff shows lines without the encoder's default intensity token (SPEC AC 119), and a
        // whole distance with one decimal, as the panes show every amount alike (COORD-3).
        let lines: Vec<(String, Change)> =
            diff.iter().map(|l| (l.text.clone(), l.change)).collect();
        assert!(lines.contains(&("6x".to_string(), Change::Same)));
        let removed = shown(
            &workout_encoder::encode_leaf(
                &rule_fixtures::easy_mi(6.0, step_labels::EASY),
                DistanceUnit::MI,
            )
            .expect("a fully encodable leaf encodes"),
        );
        assert_eq!(1, removed.len());
        assert!(lines.contains(&(removed[0].clone(), Change::Removed)));
        let after_leaves = rule_fixtures::after_leaves(s);
        let added = shown(
            &workout_encoder::encode_leaf(
                after_leaves.first().expect("a leaf step"),
                DistanceUnit::MI,
            )
            .expect("a fully encodable leaf encodes"),
        );
        assert_eq!(1, added.len());
        assert!(lines.contains(&(added[0].clone(), Change::Added)));
        assert_eq!(
            shown(&format!("{}\n{}", before.name, before.text)),
            diff.iter()
                .filter(|l| l.change != Change::Added)
                .map(|l| l.text.clone())
                .collect::<Vec<_>>()
        );
        assert_eq!(
            shown(&format!("{}\n{}", after.name, after.text)),
            diff.iter()
                .filter(|l| l.change != Change::Removed)
                .map(|l| l.text.clone())
                .collect::<Vec<_>>()
        );

        let advisory = result
            .iter()
            .find(|s| s.rule_id == RuleIds::THRESHOLD)
            .expect("a threshold advisory");
        assert!(advisory.target_workout_id.is_none());
        assert!(advisory.diff().is_empty());
        assert!(advisory.current_value.is_some());
        assert!(advisory.proposed_value.is_some());
    }

    /// Mirrors `RulesEngineTest.kt`'s `a rejected fingerprint hides its suggestion, and fingerprints
    /// ignore today (AC 65)`.
    #[test]
    fn a_rejected_fingerprint_hides_its_suggestion_and_fingerprints_ignore_today_ac_65() {
        let first = analyse(&mixed_input(false));
        let mut shifted_input = mixed_input(false);
        shifted_input.today = rule_fixtures::start() - Duration::days(2);
        let shifted = analyse(&shifted_input);

        assert_eq!(
            first
                .iter()
                .map(|s| s.fingerprint.clone())
                .collect::<Vec<_>>(),
            shifted
                .iter()
                .map(|s| s.fingerprint.clone())
                .collect::<Vec<_>>()
        );
        for s in &first {
            let target = s
                .target_workout_id
                .map(|id| id.to_string())
                .unwrap_or_else(|| "-".to_string());
            assert!(s
                .fingerprint
                .starts_with(&format!("{}|{}|", s.rule_id, target)));
        }

        let rejected = first[1].fingerprint.clone();
        let mut after_input = mixed_input(false);
        after_input.rejected_fingerprints = BTreeSet::from([rejected]);
        let after = analyse(&after_input);
        let expected: Vec<Suggestion> = first
            .iter()
            .enumerate()
            .filter(|(i, _)| *i != 1)
            .map(|(_, s)| s.clone())
            .collect();
        assert_eq!(expected, after);
    }

    /// Mirrors `RulesEngineTest.kt`'s `a rejected rule 1 suggestion comes back with a new fingerprint
    /// when the ceiling changes (AC 66)`.
    #[test]
    fn a_rejected_rule_1_suggestion_comes_back_with_a_new_fingerprint_when_the_ceiling_changes_ac_66(
    ) {
        let rejected: BTreeSet<String> = analyse(&mixed_input(true))
            .iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .map(|s| s.fingerprint.clone())
            .collect();
        let mut same_input = mixed_input(true);
        same_input.rejected_fingerprints = rejected.clone();
        let same = analyse(&same_input);
        let mut lowered_input = mixed_input(true);
        lowered_input.rejected_fingerprints = rejected.clone();
        lowered_input.volume_ceiling = Some(rule_fixtures::mi(24.0));
        let lowered = analyse(&lowered_input);

        assert!(!rejected.is_empty());
        assert!(same.iter().all(|s| s.rule_id != RuleIds::rule(1)));
        let back: Vec<Suggestion> = lowered
            .iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .cloned()
            .collect();
        assert!(!back.is_empty() && back.iter().all(|s| !rejected.contains(&s.fingerprint)));
    }

    /// Mirrors `RulesEngineTest.kt`'s `one rule action over 3 workouts gives 3 single-target
    /// suggestions sharing a group id (AC 67)`.
    #[test]
    fn one_rule_action_over_3_workouts_gives_3_single_target_suggestions_sharing_a_group_id_ac_67()
    {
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
                    2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 2",
                ),
                rule_fixtures::workout(
                    3,
                    4,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        5.0,
                        step_labels::EASY,
                    ))],
                    "Run 3",
                ),
                rule_fixtures::workout(
                    4,
                    6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(5.0))],
                    "Run 4",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.volume_ceiling = Some(rule_fixtures::mi(15.0));
        let rule1: Vec<Suggestion> = analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(1))
            .collect();

        // One week card covers all three workouts, grouped by its week; the long run is within its
        // share and untouched.
        let card = single(&rule1);
        assert!(card.target_workout_id.is_none());
        assert_eq!(
            vec![1, 2, 3],
            card.week_edits
                .iter()
                .map(|e| e.workout_id)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            Some(format!("{}|{}", RuleIds::rule(1), rule_fixtures::start())),
            card.group_id
        );
        assert_eq!(Some(SuggestionAction::TrimWeek), card.action);
    }

    /// The Kotlin `sprint`: the Daniels R band.
    fn sprint() -> PaceBand {
        rule_fixtures::d_bands().r.expect("the Daniels R band")
    }

    /// The Kotlin `readBack`: a step DtoMapping reads back — a distance AND a duration, whichever one
    /// the description wrote, so no unit. The Kotlin `intensity` defaults to ACTIVE.
    fn read_back(label: &str, seconds: i32, pace: PaceBand, intensity: StepIntensity) -> LeafStep {
        LeafStep::new(
            Some(label),
            Some(seconds),
            Some(seconds as f64 / pace.mid_sec_per_mi() * METERS_PER_MILE),
            None,
            Some(pace),
            intensity,
        )
    }

    /// The Kotlin `readBackMi`: [`read_back`] at the E band's mid pace, with the distance set to
    /// `miles`.
    fn read_back_mi(label: &str, miles: f64) -> LeafStep {
        let mut step = read_back(
            label,
            num::kotlin_round(miles * rule_fixtures::d_bands().e.mid_sec_per_mi()) as i32,
            rule_fixtures::d_bands().e,
            StepIntensity::Active,
        );
        step.distance_m = Some(rule_fixtures::mi(miles));
        step
    }

    /// The Kotlin `hillSteps`.
    fn hill_steps() -> Vec<StepNode> {
        vec![
            StepNode::Leaf(read_back_mi(step_labels::EASY, 3.0)),
            StepNode::Repeat(RepeatBlock {
                reps: 6,
                steps: vec![
                    read_back(
                        step_labels::HILL_SPRINTS,
                        10,
                        sprint(),
                        StepIntensity::Interval,
                    ),
                    read_back(
                        step_labels::WALK_BACK,
                        90,
                        rule_fixtures::d_bands().rest,
                        StepIntensity::Rest,
                    ),
                ],
            }),
            StepNode::Leaf(read_back_mi(step_labels::EASY, 1.0)),
        ]
    }

    /// The Kotlin `longSteps`.
    fn long_steps() -> Vec<StepNode> {
        vec![
            StepNode::Leaf(read_back_mi(step_labels::LONG, 10.0)),
            StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: vec![
                    read_back(step_labels::STRIDES, 20, sprint(), StepIntensity::Active),
                    read_back(
                        step_labels::WALK_BACK,
                        60,
                        rule_fixtures::d_bands().rest,
                        StepIntensity::Rest,
                    ),
                ],
            }),
        ]
    }

    /// The Kotlin `injured`: the read-back hill and long runs under an open injury report.
    fn injured(hill_description: &str) -> Vec<Suggestion> {
        let mut w1 = rule_fixtures::workout(1, 0, hill_steps(), "Run 1");
        w1.description = Some(hill_description.to_string());
        let mut w2 = rule_fixtures::workout(2, 6, long_steps(), "Run 2");
        w2.description = Some(LONG_DESCRIPTION.to_string());
        let plan = rule_fixtures::plan(&[w1, w2], rule_fixtures::danjels(), None);
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.injury_reports = vec![InjuryReport::new(rule_fixtures::start(), "sore calf", None)];
        analyse(&input)
    }

    /// Mirrors `RulesEngineTest.kt`'s `an edit to a read-back workout rewrites only the edited lines
    /// of its description, distance steps staying distance`.
    #[test]
    fn an_edit_to_a_read_back_workout_rewrites_only_the_edited_lines_of_its_description_distance_steps_staying_distance(
    ) {
        let suggestions = injured(HILL_DESCRIPTION);
        let hills = single_by(&suggestions, |s| s.target_workout_id == Some(1));
        let long = single_by(&suggestions, |s| s.target_workout_id == Some(2));

        assert!(hills.writable && long.writable, "{suggestions:?}");
        assert_eq!(
            HILL_DESCRIPTION,
            hills.before.as_ref().expect("a before snapshot").text
        );
        assert_eq!(
            r#"Keep it conversational.

- easy 3mi 9:20/mi-9:40/mi Pace intensity=active

- easy 1mi 9:20/mi-9:40/mi Pace intensity=active"#,
            hills.after.as_ref().expect("an after snapshot").text
        );
        assert_eq!(
            fingerprint(
                &hills.rule_id,
                Some(1),
                &hills.after.as_ref().expect("an after snapshot").text,
                &[rule_fixtures::start().to_string(), "2.0 mi".to_string()],
            ),
            hills.fingerprint
        );

        // The long run loses the cut in miles, and its strides keep their lines.
        let long_lines: Vec<&str> = long
            .after
            .as_ref()
            .expect("an after snapshot")
            .text
            .lines()
            .collect();
        assert!(
            long_lines
                .first()
                .expect("a line")
                .starts_with("- long 7mi "),
            "{long_lines:?}"
        );
        assert!(
            LONG_DESCRIPTION
                .lines()
                .skip(1)
                .all(|line| long_lines.contains(&line)),
            "{long_lines:?}"
        );
        let added: Vec<&str> = long_lines
            .iter()
            .filter(|line| line.contains(workout_classifier::INJURY_CUT_LABEL))
            .cloned()
            .collect();
        assert_eq!(1, added.len(), "expected exactly one cut line");
        let miles_re = fancy_regex::Regex::new(r"\s1mi\s").expect("a valid regex");
        assert!(
            miles_re.is_match(added[0]).expect("a valid regex"),
            "{}",
            added[0]
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `an edit to a read-back workout whose description does not line
    /// up with its steps is advisory`.
    #[test]
    fn an_edit_to_a_read_back_workout_whose_description_does_not_line_up_with_its_steps_is_advisory(
    ) {
        let hand_written = HILL_DESCRIPTION.replace("6x\n", "Six hill sprints:\n");

        let hills = single_by(&injured(&hand_written), |s| s.target_workout_id == Some(1));

        assert!(!hills.writable);
        assert_eq!(
            hand_written,
            hills.before.as_ref().expect("a before snapshot").text
        );
        assert!(hills.after.is_some());
    }

    /// Mirrors `RulesEngineTest.kt`'s `an edit to a workout with pace-less strides is writable
    /// (AC 9)`.
    #[test]
    fn an_edit_to_a_workout_with_pace_less_strides_is_writable_ac_9() {
        let strides = "- strides 20s intensity=active";
        let description = LONG_DESCRIPTION
            .lines()
            .map(|line| {
                if line.contains(step_labels::STRIDES) {
                    strides
                } else {
                    line
                }
            })
            .collect::<Vec<_>>()
            .join("\n");
        let steps = vec![
            StepNode::Leaf(read_back_mi(step_labels::LONG, 10.0)),
            StepNode::Repeat(RepeatBlock {
                reps: 4,
                steps: vec![
                    LeafStep::new(
                        Some(step_labels::STRIDES),
                        Some(20),
                        None,
                        None,
                        None,
                        StepIntensity::Active,
                    ),
                    read_back(
                        step_labels::WALK_BACK,
                        60,
                        rule_fixtures::d_bands().rest,
                        StepIntensity::Rest,
                    ),
                ],
            }),
        ];
        let mut w = rule_fixtures::workout(2, 6, steps, "Run 2");
        w.description = Some(description);
        let plan = rule_fixtures::plan(&[w], rule_fixtures::danjels(), None);
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.injury_reports = vec![InjuryReport::new(rule_fixtures::start(), "sore calf", None)];
        let long = single_by(&analyse(&input), |s| s.target_workout_id == Some(2));

        assert!(long.writable, "{long:?}");
    }

    /// Mirrors `RulesEngineTest.kt`'s `an edit keeps the workout's own name unless it changes the
    /// derived title (AC 6)`.
    #[test]
    fn an_edit_keeps_the_workout_s_own_name_unless_it_changes_the_derived_title_ac_6() {
        let name = "Track 3 x 1 km";
        // An ACTIVE rep is not the block's work step, so re-pacing it to T leaves the derived title as it was.
        let mut untitled_rep = rule_fixtures::i_rep(1.0);
        untitled_rep.intensity = StepIntensity::Active;
        let untitled = rule_fixtures::workout(1, 9, rule_fixtures::session(3, untitled_rep), name);
        let titled = rule_fixtures::workout(
            2,
            10,
            rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
            name,
        );
        let plan = rule_fixtures::plan(
            &[
                untitled,
                titled,
                rule_fixtures::workout(
                    3,
                    4,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    "Run 3",
                ),
            ],
            rule_fixtures::danjels(),
            None,
        );
        let mut input = rule_fixtures::input(Some(plan), rule_fixtures::start());
        input.race_date = Some(rule_fixtures::start() + Duration::days(28));
        let rule4: BTreeMap<Option<i64>, Suggestion> = analyse(&input)
            .into_iter()
            .filter(|s| s.rule_id == RuleIds::rule(4))
            .map(|s| (s.target_workout_id, s))
            .collect();

        assert_eq!(
            name,
            rule4
                .get(&Some(1))
                .expect("a rule 4 card for workout 1")
                .after
                .as_ref()
                .expect("an after snapshot")
                .name
        );
        let renamed = rule4
            .get(&Some(2))
            .expect("a rule 4 card for workout 2")
            .after
            .as_ref()
            .expect("an after snapshot")
            .name
            .clone();
        assert!(
            renamed != name && renamed.contains("Threshold"),
            "{renamed}"
        );
    }

    /// The Kotlin `thresholdCard`: the threshold card from `anchor` (the fixture VDOT without one),
    /// 20 s/mi off the setting, with Run record `settings_id`.
    fn threshold_card(
        anchor: Option<&AnchorCandidate>,
        settings_id: Option<i64>,
        plan: Option<AnalysedPlan>,
    ) -> Suggestion {
        let vdot = anchor
            .map(anchor::anchor_vdot)
            .unwrap_or(rule_fixtures::VDOT);
        let mut input = rule_fixtures::input(plan, rule_fixtures::start());
        input.anchor_vdot = Some(vdot);
        input.threshold_pace_setting =
            Some(pace_sec_per_mi(vdot, ZonePoint::T) + SETTING_OFFSET_SEC);
        input.anchor = anchor.cloned();
        input.anchor_name =
            anchor.and_then(|a| a.activity_id.as_ref().map(|_| "Parkrun".to_string()));
        input.threshold_settings_id = settings_id;
        single_by(&analyse(&input), |s| s.rule_id == RuleIds::THRESHOLD)
    }

    /// The Kotlin `race`: an anchor candidate `days_ago` before start, from `source`. The Kotlin
    /// `source` defaults to RACE.
    fn race(days_ago: i64, source: AnchorSource) -> AnchorCandidate {
        AnchorCandidate {
            source,
            date: rule_fixtures::start() - Duration::days(days_ago),
            distance_m: RACE_GPS_M,
            time_sec: RACE_SEC,
            activity_id: (source != AnchorSource::Manual).then(|| "a1".to_string()),
        }
    }

    /// The Kotlin `selectedRace`: the default anchor on start when the only effort is a race
    /// `days_ago` days before, as the analysis selects it.
    fn selected_race(days_ago: i64) -> Option<AnchorCandidate> {
        let date = rule_fixtures::start() - Duration::days(days_ago);
        let activity = RunActivity {
            id: "a1".to_string(),
            start_date_local: NaiveDateTime::new(
                date,
                NaiveTime::from_hms_opt(9, 0, 0).expect("a real time"),
            ),
            r#type: Some("Run".to_string()),
            distance_m: Some(RACE_GPS_M),
            moving_time_sec: Some(RACE_SEC as i32),
            elapsed_time_sec: Some(RACE_SEC as i32),
            race: true,
            paired_event_id: None,
            intervals: vec![],
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        };
        let candidates =
            anchor::candidates(&[activity], &HashSet::new(), &[], rule_fixtures::start());
        anchor::default_anchor(&candidates, rule_fixtures::start())
    }

    /// The Kotlin `Suggestion.writeSettingsId`.
    fn write_settings_id(s: &Suggestion) -> Option<i64> {
        match &s.action {
            Some(SuggestionAction::WriteThreshold { settings_id, .. }) => Some(*settings_id),
            _ => None,
        }
    }

    /// The Kotlin `accepted`: [rule]'s check accepted as a move's deviation for workout [id] on
    /// [day], in that day's week.
    fn accepted(id: i64, day: i32, rule: Rule, label: Option<&str>) -> AcceptedDeviation {
        let date = rule_fixtures::start() + Duration::days(day as i64);
        AcceptedDeviation {
            workout_id: id,
            date,
            label: label
                .map(str::to_string)
                .unwrap_or_else(|| rule.check_name().expect("a check name").to_string()),
            week_monday: Some(monday_on_or_before(date)),
            reason: format!("Accepted for {id}"),
            targets: BTreeMap::new(),
        }
    }

    /// The Kotlin `acceptedFor`: [rule]'s check accepted for the moved session [id] on [day], its
    /// rule targeting the workouts [targets] on their days.
    fn accepted_for(
        id: i64,
        day: i32,
        rule: Rule,
        targets: &[(i64, i32)],
        label: Option<&str>,
    ) -> AcceptedDeviation {
        AcceptedDeviation {
            targets: targets
                .iter()
                .map(|(w, on)| (*w, rule_fixtures::start() + Duration::days(*on as i64)))
                .collect(),
            ..accepted(id, day, rule, label)
        }
    }

    /// The Kotlin `AnalysisInput.targets`: the target workout ids of [rule]'s suggestions once
    /// [deviations] are accepted.
    fn targets(
        input: &AnalysisInput,
        rule: Rule,
        deviations: &[AcceptedDeviation],
    ) -> Vec<Option<i64>> {
        let mut with = input.clone();
        with.accepted_deviations = deviations.to_vec();
        analyse(&with)
            .into_iter()
            .filter(|s| s.rule_id == rule.id())
            .map(|s| s.target_workout_id)
            .collect()
    }

    /// The Kotlin `AnalysisInput.weekEditIds`: the workouts rule 1's week cards change once
    /// [deviations] are accepted.
    fn week_edit_ids_with(input: &AnalysisInput, deviations: &[AcceptedDeviation]) -> Vec<i64> {
        let mut with = input.clone();
        with.accepted_deviations = deviations.to_vec();
        week_cards::week_edit_ids(&analyse(&with))
    }

    /// Mirrors `RulesEngineTest.kt`'s `the threshold card shows its normalised anchor, VDOT, T pace,
    /// the plan's T pace and the setting (§0d AC 87)`.
    #[test]
    fn the_threshold_card_shows_its_normalised_anchor_vdot_t_pace_the_plan_s_t_pace_and_the_setting_sec_0d_ac_87(
    ) {
        let anchor = race(10, AnchorSource::Race);
        let vdot = anchor::anchor_vdot(&anchor);
        let t = pace_sec_per_mi(vdot, ZonePoint::T);

        let card = threshold_card(
            Some(&anchor),
            Some(SETTINGS_ID),
            Some(rule_fixtures::plan(
                &[rule_fixtures::workout(
                    1,
                    1,
                    rule_fixtures::session(4, rule_fixtures::t_rep(1.0)),
                    "Run 1",
                )],
                rule_fixtures::danjels(),
                None,
            )),
        );

        assert_eq!(
            ThresholdBasis {
                anchor_name: "Parkrun".to_string(),
                anchor_date: rule_fixtures::start() - Duration::days(10),
                distance_m: FIVE_K_M,
                time_sec: num::kotlin_round(RACE_SEC * FIVE_K_M / RACE_GPS_M) as i32,
                vdot,
                t_pace_sec_per_mi: t,
                plan_t_pace: rule_fixtures::d_bands().t,
                setting_sec_per_mi: Some(t + SETTING_OFFSET_SEC),
            },
            card.threshold.expect("a threshold basis"),
        );
        assert_eq!(
            Some(SuggestionAction::WriteThreshold {
                settings_id: SETTINGS_ID,
                t_pace_sec_per_mi: t,
                anchor: anchor.clone(),
                setting_sec_per_mi: Some(t + SETTING_OFFSET_SEC),
                anchor_folder_id: None,
            }),
            card.action
        );
        assert!(card.writable);
    }

    /// Mirrors `RulesEngineTest.kt`'s `the threshold card's plan T band is the analysed plan's own,
    /// none without a plan or T-labelled steps`.
    #[test]
    fn the_threshold_card_s_plan_t_band_is_the_analysed_plan_s_own_none_without_a_plan_or_t_labelled_steps(
    ) {
        let anchor = race(10, AnchorSource::Race);

        assert_eq!(
            rule_fixtures::d_bands().t,
            threshold_card(
                Some(&anchor),
                Some(SETTINGS_ID),
                Some(rule_fixtures::plan(
                    &[rule_fixtures::workout(
                        1,
                        1,
                        rule_fixtures::session(4, rule_fixtures::t_rep(1.0)),
                        "Run 1",
                    )],
                    rule_fixtures::danjels(),
                    None,
                )),
            )
            .threshold
            .expect("a threshold basis")
            .plan_t_pace
        );
        assert_eq!(
            None,
            threshold_card(Some(&anchor), Some(SETTINGS_ID), None)
                .threshold
                .expect("a threshold basis")
                .plan_t_pace
        );
        let easy_only = rule_fixtures::plan(
            &[rule_fixtures::workout(
                1,
                1,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    5.0,
                    step_labels::EASY,
                ))],
                "Run 1",
            )],
            rule_fixtures::danjels(),
            None,
        );
        assert_eq!(
            None,
            threshold_card(Some(&anchor), Some(SETTINGS_ID), Some(easy_only))
                .threshold
                .expect("a threshold basis")
                .plan_t_pace
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `the threshold card can be accepted only for a race or marked
    /// hard effort within the lookback (§0d AC 91)`.
    #[test]
    fn the_threshold_card_can_be_accepted_only_for_a_race_or_marked_hard_effort_within_the_lookback_sec_0d_ac_91(
    ) {
        let window = (LOOKBACK_WEEKS * 7) as i64;

        assert_eq!(
            Some(SETTINGS_ID),
            write_settings_id(&threshold_card(
                selected_race(window).as_ref(),
                Some(SETTINGS_ID),
                None
            ))
        );
        assert_eq!(
            Some(SETTINGS_ID),
            write_settings_id(&threshold_card(
                Some(&race(10, AnchorSource::HardEffort)),
                Some(SETTINGS_ID),
                None
            ))
        );
        // The lookback window is the anchor selection's: a race a day past it is never the card's anchor, so the card
        // offers nothing to write.
        assert!(selected_race(window + 1).is_none());
        let old = threshold_card(selected_race(window + 1).as_ref(), Some(SETTINGS_ID), None);
        assert!(old.action.is_none());
        assert!(!old.writable);
        let manual = threshold_card(
            Some(&race(10, AnchorSource::Manual)),
            Some(SETTINGS_ID),
            None,
        );
        assert!(manual.threshold.is_some());
        assert!(manual.action.is_none());
        assert!(!manual.writable);
        assert_eq!(
            "Entered by hand",
            manual.threshold.expect("a threshold basis").anchor_name
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `without a Run sport-settings record or a known anchor the
    /// threshold card stays advisory`.
    #[test]
    fn without_a_run_sport_settings_record_or_a_known_anchor_the_threshold_card_stays_advisory() {
        let no_record = threshold_card(Some(&race(10, AnchorSource::Race)), None, None);
        assert!(no_record.action.is_none());
        assert!(!no_record.writable);
        let bare = threshold_card(None, Some(SETTINGS_ID), None);
        assert!(bare.threshold.is_none());
        assert!(!bare.writable);
    }

    /// Mirrors `RulesEngineTest.kt`'s `move AC 152 a Rule 4 card that rewrites a workout lists each
    /// live deviation of it the edit drops, and no other`.
    #[test]
    fn move_ac_152_a_rule_4_card_that_rewrites_a_workout_lists_each_live_deviation_of_it_the_edit_drops_and_no_other(
    ) {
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
            rule_fixtures::workout(
                4,
                4,
                rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                "Run 4",
            ),
        ];
        let w = rule_fixtures::start() + Duration::days(9);
        let spacing = AcceptedDeviation {
            workout_id: 2,
            date: w,
            label: "Back-to-back hard days".to_string(),
            week_monday: None,
            reason: "Club night moved".to_string(),
            targets: BTreeMap::new(),
        };
        let elsewhere = AcceptedDeviation {
            workout_id: 4,
            date: rule_fixtures::start() + Duration::days(4),
            label: "Limited day".to_string(),
            week_monday: None,
            reason: "Short lunch run".to_string(),
            targets: BTreeMap::new(),
        };
        let lapsed = AcceptedDeviation {
            workout_id: 2,
            date: w + Duration::days(1),
            label: "Limited day".to_string(),
            week_monday: None,
            reason: "Moved since".to_string(),
            targets: BTreeMap::new(),
        };
        let mut base = rule_fixtures::input(
            Some(rule_fixtures::plan(
                &sessions,
                rule_fixtures::danjels(),
                None,
            )),
            rule_fixtures::start(),
        );
        base.race_date = Some(rule_fixtures::start() + Duration::days(28));

        let rule4 = |deviations: &[AcceptedDeviation]| {
            let mut input = base.clone();
            input.accepted_deviations = deviations.to_vec();
            single_by(&analyse(&input), |s| s.rule_id == RuleIds::rule(4))
        };

        let card = rule4(&[spacing.clone(), elsewhere.clone(), lapsed.clone()]);
        assert_eq!(Some(2), card.target_workout_id);
        assert!(card.writable);
        assert_eq!(
            vec!["Dropped accepted deviation: Back-to-back hard days — Club night moved"],
            card.notes
        );
        assert!(rule4(&[elsewhere, lapsed]).notes.is_empty());
    }

    /// Mirrors `RulesEngineTest.kt`'s `move AC 120, 125 and 126 an accepted long-run share
    /// deviation hides rule 2 for its workout alone, while it applies`.
    #[test]
    fn move_ac_120_125_and_126_an_accepted_long_run_share_deviation_hides_rule_2_for_its_workout_alone_while_it_applies(
    ) {
        // Weeks 0-3 hold a 6 mi long run over 35%: weeks 1 and 3 are flagged, their long runs 13 and 33.
        let mut workouts = Vec::new();
        for w in 0..=4 {
            workouts.push(rule_fixtures::workout(
                (10 * w + 1) as i64,
                7 * w + 1,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 1),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 2) as i64,
                7 * w + 3,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 2),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 3) as i64,
                7 * w + 6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(if w < 4 {
                    6.0
                } else {
                    3.0
                }))],
                &format!("Run {}", 10 * w + 3),
            ));
        }
        let analysis = rule_fixtures::input(
            Some(rule_fixtures::plan(
                &workouts,
                rule_fixtures::danjels(),
                None,
            )),
            rule_fixtures::start(),
        );

        assert_eq!(vec![Some(13), Some(33)], targets(&analysis, Rule::R2, &[]));
        assert_eq!(
            vec![Some(33)],
            targets(&analysis, Rule::R2, &[accepted(13, 13, Rule::R2, None)])
        );
        // Another rule's deviation, or one whose workout has left its date, hides nothing.
        assert_eq!(
            vec![Some(13), Some(33)],
            targets(&analysis, Rule::R2, &[accepted(13, 13, Rule::R3, None)])
        );
        assert_eq!(
            vec![Some(13), Some(33)],
            targets(&analysis, Rule::R2, &[accepted(13, 12, Rule::R2, None)])
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `move AC 121 an accepted weekly volume deviation hides rule 1
    /// for the workouts of its week, not another week's`.
    #[test]
    fn move_ac_121_an_accepted_weekly_volume_deviation_hides_rule_1_for_the_workouts_of_its_week_not_another_week_s(
    ) {
        let week = |w: i32| {
            vec![
                rule_fixtures::workout(
                    (10 * w + 1) as i64,
                    7 * w,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        6.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 10 * w + 1),
                ),
                rule_fixtures::workout(
                    (10 * w + 2) as i64,
                    7 * w + 1,
                    rule_fixtures::session(2, rule_fixtures::t_rep(1.0)),
                    &format!("Run {}", 10 * w + 2),
                ),
                rule_fixtures::workout(
                    (10 * w + 3) as i64,
                    7 * w + 2,
                    vec![StepNode::Leaf(rule_fixtures::easy_mi(
                        3.0,
                        step_labels::EASY,
                    ))],
                    &format!("Run {}", 10 * w + 3),
                ),
                rule_fixtures::workout(
                    (10 * w + 4) as i64,
                    7 * w + 6,
                    vec![StepNode::Leaf(rule_fixtures::long_mi(8.0))],
                    &format!("Run {}", 10 * w + 4),
                ),
            ]
        };
        let weeks =
            rule_fixtures::plan(&[week(0), week(1)].concat(), rule_fixtures::danjels(), None);
        let mut analysis = rule_fixtures::input(Some(weeks.clone()), rule_fixtures::start());
        analysis.volume_ceiling = Some(weeks.week_volume(0) - rule_fixtures::mi(3.0));

        // Each week's card trims its easy runs and cuts its long run to its share.
        assert_eq!(
            vec![1, 3, 4, 11, 13, 14],
            week_edit_ids_with(&analysis, &[])
        );
        // Accepted for the long run, it covers its whole week.
        assert_eq!(
            vec![11, 13, 14],
            week_edit_ids_with(&analysis, &[accepted(4, 6, Rule::R1, None)])
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `move AC 122 an accepted zone-cap or session-count deviation
    /// hides that rule for its workout only`.
    #[test]
    fn move_ac_122_an_accepted_zone_cap_or_session_count_deviation_hides_that_rule_for_its_workout_only(
    ) {
        let capped = rule_fixtures::plan(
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
        let capped_input = rule_fixtures::input(Some(capped.clone()), rule_fixtures::start());
        assert_eq!(vec![Some(2)], targets(&capped_input, Rule::R3, &[]));
        assert_eq!(
            Vec::<Option<i64>>::new(),
            targets(&capped_input, Rule::R3, &[accepted(2, 1, Rule::R3, None)])
        );

        let crowded = rule_fixtures::plan(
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
        let crowded_input = rule_fixtures::input(Some(crowded), rule_fixtures::start());
        assert_eq!(
            vec![Some(2), Some(3)],
            targets(&crowded_input, Rule::R6, &[])
        );
        assert_eq!(
            vec![Some(2)],
            targets(&crowded_input, Rule::R6, &[accepted(3, 4, Rule::R6, None)])
        );
        assert_eq!(
            vec![Some(2), Some(3)],
            targets(&crowded_input, Rule::R6, &[accepted(3, 4, Rule::R3, None)])
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `move C COR-2 a deviation accepted for an easy run's move
    /// hides rule 2 for the long run its week targets, while both stay`.
    #[test]
    fn move_c_cor_2_a_deviation_accepted_for_an_easy_run_s_move_hides_rule_2_for_the_long_run_its_week_targets_while_both_stay(
    ) {
        // Weeks 0-3 hold a 6 mi long run over 35%: weeks 1 and 3 are flagged, their long runs 13 and 33.
        let mut workouts = Vec::new();
        for w in 0..=4 {
            workouts.push(rule_fixtures::workout(
                (10 * w + 1) as i64,
                7 * w + 1,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 1),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 2) as i64,
                7 * w + 3,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 2),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 3) as i64,
                7 * w + 6,
                vec![StepNode::Leaf(rule_fixtures::long_mi(if w < 4 {
                    6.0
                } else {
                    3.0
                }))],
                &format!("Run {}", 10 * w + 3),
            ));
        }
        let analysis = rule_fixtures::input(
            Some(rule_fixtures::plan(
                &workouts,
                rule_fixtures::danjels(),
                None,
            )),
            rule_fixtures::start(),
        );
        // Accepted for the move of easy run 21, now on day 15, which left week 1's long run 13 over its share.
        let share = accepted_for(21, 15, Rule::R2, &[(13, 13)], None);

        assert_eq!(vec![Some(33)], targets(&analysis, Rule::R2, &[share]));
        // Rule-specific: the same acceptance for rule 3 hides no rule 2 card.
        assert_eq!(
            vec![Some(13), Some(33)],
            targets(
                &analysis,
                Rule::R2,
                &[accepted_for(21, 15, Rule::R3, &[(13, 13)], None)]
            )
        );
        // It lapses once either workout it involves leaves its date.
        assert_eq!(
            vec![Some(13), Some(33)],
            targets(
                &analysis,
                Rule::R2,
                &[accepted_for(21, 16, Rule::R2, &[(13, 13)], None)]
            )
        );
        assert_eq!(
            vec![Some(13), Some(33)],
            targets(
                &analysis,
                Rule::R2,
                &[accepted_for(21, 15, Rule::R2, &[(13, 12)], None)]
            )
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `move C COR-2 a deviation hides rule 3 for the session and
    /// rule 6 for the later session its rule targets, not the moved one`.
    #[test]
    fn move_c_cor_2_a_deviation_hides_rule_3_for_the_session_and_rule_6_for_the_later_session_its_rule_targets_not_the_moved_one(
    ) {
        let capped = rule_fixtures::plan(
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
        let capped_input = rule_fixtures::input(Some(capped.clone()), rule_fixtures::start());
        // Easy run 3 moved, raising session 2's zone share.
        assert_eq!(
            Vec::<Option<i64>>::new(),
            targets(
                &capped_input,
                Rule::R3,
                &[accepted_for(3, 3, Rule::R3, &[(2, 1)], None)]
            )
        );
        assert_eq!(
            vec![Some(2)],
            targets(
                &capped_input,
                Rule::R3,
                &[accepted_for(3, 3, Rule::R6, &[(2, 1)], None)]
            )
        );

        let crowded = rule_fixtures::plan(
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
        let crowded_input = rule_fixtures::input(Some(crowded), rule_fixtures::start());
        // Session 1 moved onto Monday, ahead of the week's others: rule 6 targets the later session 3.
        assert_eq!(
            vec![Some(2)],
            targets(
                &crowded_input,
                Rule::R6,
                &[accepted_for(1, 0, Rule::R6, &[(3, 4)], None)]
            )
        );
        assert_eq!(
            vec![Some(2), Some(3)],
            targets(
                &crowded_input,
                Rule::R6,
                &[accepted_for(1, 0, Rule::R3, &[(3, 4)], None)]
            )
        );
    }

    /// Mirrors `RulesEngineTest.kt`'s `move C COR-3 rule 2 and rule 3 advisories about a workout a
    /// live deviation covers are hidden too`.
    #[test]
    fn move_c_cor_3_rule_2_and_rule_3_advisories_about_a_workout_a_live_deviation_covers_are_hidden_too(
    ) {
        // Week 1's long run 13 holds no top-level easy running to cut, so rule 2 can only advise on it.
        let mut workouts = Vec::new();
        for w in 0..=4 {
            let long = if w == 1 {
                vec![StepNode::Repeat(RepeatBlock {
                    reps: 2,
                    steps: vec![rule_fixtures::long_mi(3.0)],
                })]
            } else {
                vec![StepNode::Leaf(rule_fixtures::long_mi(if w < 4 {
                    6.0
                } else {
                    3.0
                }))]
            };
            workouts.push(rule_fixtures::workout(
                (10 * w + 1) as i64,
                7 * w + 1,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 1),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 2) as i64,
                7 * w + 3,
                vec![StepNode::Leaf(rule_fixtures::easy_mi(
                    3.0,
                    step_labels::EASY,
                ))],
                &format!("Run {}", 10 * w + 2),
            ));
            workouts.push(rule_fixtures::workout(
                (10 * w + 3) as i64,
                7 * w + 6,
                long,
                &format!("Run {}", 10 * w + 3),
            ));
        }
        let weeks = rule_fixtures::plan(&workouts, rule_fixtures::danjels(), None);

        let rule2 = |deviations: &[AcceptedDeviation]| {
            let mut input = rule_fixtures::input(Some(weeks.clone()), rule_fixtures::start());
            input.accepted_deviations = deviations.to_vec();
            analyse(&input)
                .into_iter()
                .filter(|s| s.rule_id == Rule::R2.id())
                .collect::<Vec<_>>()
        };
        let advisory = single_by(&rule2(&[]), |s| s.target_workout_id.is_none());
        assert!(
            advisory.reason.contains(&format!(
                "on {}",
                format_short_date(rule_fixtures::start() + Duration::days(13))
            )),
            "{}",
            advisory.reason
        );
        assert_eq!(
            vec![Some(33)],
            rule2(&[accepted_for(21, 15, Rule::R2, &[(13, 13)], None)])
                .iter()
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );
        assert_eq!(
            vec![Some(33)],
            rule2(&[accepted(13, 13, Rule::R2, None)])
                .iter()
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );

        // One 4 mi T rep is over the week's T cap whatever the reps, so rule 3 can only advise on session 2.
        let capped = rule_fixtures::plan(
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
                    rule_fixtures::session(1, rule_fixtures::t_rep(4.0)),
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

        let rule3 = |deviations: &[AcceptedDeviation]| {
            let mut input = rule_fixtures::input(Some(capped.clone()), rule_fixtures::start());
            input.accepted_deviations = deviations.to_vec();
            analyse(&input)
                .into_iter()
                .filter(|s| s.rule_id == Rule::R3.id())
                .collect::<Vec<_>>()
        };
        assert_eq!(
            vec![None],
            rule3(&[])
                .iter()
                .map(|s| s.target_workout_id)
                .collect::<Vec<_>>()
        );
        assert!(rule3(&[accepted(2, 1, Rule::R3, None)]).is_empty());
        assert!(rule3(&[accepted_for(3, 3, Rule::R3, &[(2, 1)], None)]).is_empty());
        assert_eq!(1, rule3(&[accepted(2, 1, Rule::R6, None)]).len());
    }

    /// Mirrors `RulesEngineTest.kt`'s `move AC 145 and 146 an accepted race taper deviation hides
    /// rule 4 for its workout on every analysis, not for another`.
    #[test]
    fn move_ac_145_and_146_an_accepted_race_taper_deviation_hides_rule_4_for_its_workout_on_every_analysis_not_for_another(
    ) {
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
            rule_fixtures::workout(
                3,
                11,
                rule_fixtures::session(3, rule_fixtures::i_rep(1.0)),
                "Run 3",
            ),
        ];
        let mut analysis = rule_fixtures::input(
            Some(rule_fixtures::plan(
                &sessions,
                rule_fixtures::danjels(),
                None,
            )),
            rule_fixtures::start(),
        );
        analysis.race_date = Some(rule_fixtures::start() + Duration::days(28));
        let taper = accepted(2, 9, Rule::R4, Some(move_check::RACE_TAPER));

        assert_eq!(vec![Some(2), Some(3)], targets(&analysis, Rule::R4, &[]));
        assert_eq!(
            vec![Some(3)],
            targets(&analysis, Rule::R4, std::slice::from_ref(&taper))
        );
        // Nothing is used up: the same analysis again hides it again.
        assert_eq!(vec![Some(3)], targets(&analysis, Rule::R4, &[taper]));
    }
}
