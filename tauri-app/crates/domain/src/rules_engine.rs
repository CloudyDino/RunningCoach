//! The workout-editing helpers of RulesEngine.kt — the workout text a suggestion or an Away card shows
//! and the text Accept writes — plus the injury-reports cluster and the calendar-drafts builder.
//!
//! The analysis and suggestion layer (`analyse`, `analyseCalendar`, `suggestion`, `weekSuggestion`,
//! `planChecks`, `planFindingTargets`, `droppedDeviations`, `shownPanes`, `withoutWeekCovered`,
//! `displayOrder`) and the Realigner/RealignRule cycle are pending; see `docs/MIGRATION.md`. AwayRule
//! needs [`snapshot`] and [`edited_plan_workout`], so this helper cluster is ported first and the
//! engine proper follows.

use std::collections::BTreeMap;

use chrono::NaiveDate;

use crate::analysis_input::AnalysisInput;
use crate::calendar_rules::CalendarRules;
use crate::classified_workout::ClassifiedWorkout;
use crate::injury_report::{merge_injury_reports, InjuryReport};
use crate::injury_rules::InjuryRules;
use crate::layoff_rule::LayoffRule;
use crate::limited_rule::LimitedRule;
use crate::plan_workout::PlanWorkout;
use crate::rule_draft::RuleDraft;
use crate::suggestion_diff::{WorkoutSnapshot, INCOMPLETE_STEP};
use crate::training_method::TrainingMethod;
use crate::volume_rules::VolumeRules;
use crate::workout_classifier;
use crate::workout_encoder::{self, EncodeError};
use crate::workout_model::{DistanceUnit, LeafStep, StepNode, WorkoutDoc};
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
