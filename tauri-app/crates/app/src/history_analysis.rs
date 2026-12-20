//! The athlete's fitness anchors and progression basis as of a day, from runs and the athlete's
//! marked efforts, manual results, injuries and calendar spans.
//!
//! Mirrors Kotlin's `HistoryAnalysis.kt`. Where a Kotlin mapping `throw`s (a `LocalDate.parse` in
//! [`dto_mapping::manual_race`] / [`dto_mapping::injury_report`] / [`dto_mapping::away_spans`]),
//! the Rust mirror returns `Result<_, MappingError>`, as the batch-38 mappings do. Kotlin's
//! `internal fun` become `pub` free functions here, as the batch-39 helpers are.

use std::collections::HashSet;

use chrono::NaiveDate;
use runningcoach_data::preference_records::{AthleteSettings, FitnessAnchorRecord};
use runningcoach_domain::anchor::{self, AnchorCandidate};
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_span::EventSpans;
use runningcoach_domain::constants::RUN_TYPES;
use runningcoach_domain::injury_report::{self, InjuryReport};
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::progression_rule::ProgressionBasis;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::workout_model::VolumeUnit;

use crate::dto_mapping;
use crate::names;
use crate::MappingError;

/// The default anchor as of `today` among runs and the athlete's marked efforts and manual
/// results.
pub fn current_anchor(
    runs: &[RunActivity],
    settings: &AthleteSettings,
    today: NaiveDate,
) -> Result<Option<AnchorCandidate>, MappingError> {
    let candidates = anchor_candidates(runs, settings, today)?;
    Ok(anchor::default_anchor(&candidates, today))
}

/// The fitness anchors as of `today` among runs and the athlete's marked efforts and manual
/// results.
pub fn anchor_candidates(
    runs: &[RunActivity],
    settings: &AthleteSettings,
    today: NaiveDate,
) -> Result<Vec<AnchorCandidate>, MappingError> {
    // The domain carries two field-identical `ManualRaceResult` structs: the app mappings read
    // `manual_race_result::ManualRaceResult`, while `anchor::candidates` reads the `anchor`
    // module's own copy (Anchor.kt and ManualRaceResult.kt were ported into that one module).
    // They are identical field for field, so each mapped result copies across; see DECISIONS
    // batch 39.
    let manual: Vec<anchor::ManualRaceResult> = settings
        .manual_race_results
        .iter()
        .map(dto_mapping::manual_race)
        .collect::<Result<Vec<ManualRaceResult>, _>>()?
        .into_iter()
        .map(|race| anchor::ManualRaceResult {
            date: race.date,
            distance_m: race.distance_m,
            time_sec: race.time_sec,
        })
        .collect();
    let hard_effort: HashSet<String> = settings.hard_effort_activity_ids.iter().cloned().collect();
    Ok(anchor::candidates(
        runs,
        &hard_effort,
        manual.as_slice(),
        today,
    ))
}

/// A validated shared plan anchor; None keeps legacy plans on the device-local selection path.
pub fn to_candidate_or_null(record: &FitnessAnchorRecord) -> Option<AnchorCandidate> {
    let source = names::anchor_source_from_name(&record.source)?;
    if !record.distance_meters.is_finite()
        || record.distance_meters <= 0.0
        || !record.time_seconds.is_finite()
        || record.time_seconds <= 0.0
        || !record.vdot.is_finite()
        || record.vdot <= 0.0
        || record
            .activity_id
            .as_ref()
            .is_some_and(|id| id.trim().is_empty())
    {
        return None;
    }
    let date = NaiveDate::parse_from_str(&record.date, "%Y-%m-%d").ok()?;
    let candidate = AnchorCandidate {
        source,
        date,
        distance_m: record.distance_meters,
        time_sec: record.time_seconds,
        activity_id: record.activity_id.clone(),
    };
    if (anchor::anchor_vdot(&candidate) - record.vdot).abs() > 0.000000001 {
        return None;
    }
    Some(candidate)
}

/// The athlete's progression basis as of `today`, including in-app injuries and away periods and
/// calendar spans. `injury_reports` is the shared list a caller computed with
/// [`shared_injury_reports`]; the Kotlin default argument becomes an explicit parameter.
#[allow(clippy::too_many_arguments)]
pub fn history_basis(
    activities: &[RunActivity],
    today: NaiveDate,
    unit: VolumeUnit,
    settings: &AthleteSettings,
    events: &[CalendarEvent],
    injury_reports: &[InjuryReport],
) -> Result<ProgressionBasis, MappingError> {
    let mut spans = EventSpans::spans(events);
    spans.extend(dto_mapping::away_spans(&settings.away_periods)?);
    let runs: Vec<RunActivity> = activities
        .iter()
        .filter(|it| it.r#type.as_deref().is_some_and(|t| RUN_TYPES.contains(&t)))
        .cloned()
        .collect();
    Ok(runningcoach_domain::analytics::volume_basis(
        &runs,
        today,
        unit,
        injury_reports,
        &spans,
    ))
}

/// One report list for analysis, progression history, and plan-change checks.
pub fn shared_injury_reports(
    settings: &AthleteSettings,
    events: &[CalendarEvent],
    today: NaiveDate,
) -> Result<Vec<InjuryReport>, MappingError> {
    let local: Vec<InjuryReport> = settings
        .injury_reports
        .iter()
        .map(dto_mapping::injury_report)
        .collect::<Result<Vec<_>, _>>()?;
    let calendar = injury_report::calendar_injury_reports(&EventSpans::spans(events));
    let merged = injury_report::merge_injury_reports(&local, &calendar);
    Ok(merged
        .into_iter()
        .filter(|it| it.start_date <= today)
        .collect())
}

#[cfg(test)]
mod tests {
    use chrono::NaiveDate;
    use runningcoach_data::preference_records::{
        AthleteSettings, InjuryReportRecord, ManualRaceRecord,
    };
    use runningcoach_domain::anchor::AnchorSource;
    use runningcoach_domain::calendar_event::CalendarEvent;
    use runningcoach_domain::run_activity::RunActivity;
    use runningcoach_domain::workout_model::VolumeUnit;

    use super::*;

    // Mirrors HistoryAnalysisTest.`storedRaceAndInjuryAreIncludedInAnalysis`. Kotlin's
    // `historyBasis(runs, today, unit, settings, events)` relies on its defaulted
    // `injuryReports = sharedInjuryReports(...)`; the Rust mirror states it explicitly.
    #[test]
    fn stored_race_and_injury_are_included_in_analysis() {
        let settings = AthleteSettings {
            manual_race_results: vec![ManualRaceRecord {
                date: "2026-11-29".to_string(),
                distance_meters: 5000.0,
                time_seconds: 1200.0,
            }],
            injury_reports: vec![InjuryReportRecord {
                start_date: "2026-12-01".to_string(),
                note: "synthetic".to_string(),
                resolved_on: None,
            }],
            ..Default::default()
        };
        let today = NaiveDate::from_ymd_opt(2026, 12, 7).expect("a valid date");
        let runs: Vec<RunActivity> = [
            NaiveDate::from_ymd_opt(2026, 11, 10).expect("a valid date"),
            NaiveDate::from_ymd_opt(2026, 11, 17).expect("a valid date"),
            NaiveDate::from_ymd_opt(2026, 11, 24).expect("a valid date"),
        ]
        .into_iter()
        .enumerate()
        .map(|(index, date)| run(index, date))
        .collect();
        assert_eq!(
            current_anchor(&[], &settings, today)
                .expect("the stored race maps")
                .map(|anchor| anchor.source),
            Some(AnchorSource::Manual)
        );
        // The empty week the stored injury covers is left out of current volume.
        let injury_reports = shared_injury_reports(&settings, &[], today).expect("the reports map");
        assert_eq!(
            history_basis(
                &runs,
                today,
                VolumeUnit::DistanceM,
                &settings,
                &[],
                &injury_reports,
            )
            .expect("the basis computes")
            .current_volume,
            Some(10_000.0)
        );
    }

    // Mirrors HistoryAnalysisTest.`NORMAL marked calendar injury excludes its zero week from the
    // shared history basis`.
    #[test]
    fn normal_marked_calendar_injury_excludes_its_zero_week_from_the_shared_history_basis() {
        let today = NaiveDate::from_ymd_opt(2027, 1, 11).expect("a valid date");
        let runs: Vec<RunActivity> = [
            NaiveDate::from_ymd_opt(2026, 12, 22).expect("a valid date"),
            NaiveDate::from_ymd_opt(2026, 12, 29).expect("a valid date"),
            NaiveDate::from_ymd_opt(2027, 1, 5).expect("a valid date"),
        ]
        .into_iter()
        .enumerate()
        .map(|(index, date)| run(index, date))
        .collect();
        let report = CalendarEvent {
            id: 42,
            category: "INJURED".to_string(),
            date: NaiveDate::from_ymd_opt(2026, 12, 14).expect("a valid date"),
            last_date: NaiveDate::from_ymd_opt(2026, 12, 20).expect("a valid date"),
            name: "Old injury".to_string(),
            plan_folder_id: None,
            plan_workout_id: None,
            training_availability: Some("NORMAL".to_string()),
            external_id: Some("runningcoach:injury:v1:active:old-report".to_string()),
            ..CalendarEvent::new(
                42,
                "INJURED",
                NaiveDate::from_ymd_opt(2026, 12, 14).expect("a valid date"),
                "Old injury",
                None,
                None,
            )
        };

        // Kotlin's `historyBasis(...)` computes its `injuryReports` default from the same
        // settings, events and today; the Rust mirror states it, so the report is read twice.
        let injury_reports = shared_injury_reports(
            &AthleteSettings::default(),
            std::slice::from_ref(&report),
            today,
        )
        .expect("the reports map");
        let basis = history_basis(
            &runs,
            today,
            VolumeUnit::DistanceM,
            &AthleteSettings::default(),
            &[report],
            &injury_reports,
        )
        .expect("the basis computes");

        assert_eq!(basis.current_volume, Some(10_000.0));
    }

    // Mirrors HistoryAnalysisTest's local `run(index, date)`. Kotlin's
    // `LocalDateTime(date.year, date.monthNumber, date.dayOfMonth, 6, 0)` becomes a NaiveDateTime
    // at 06:00 on the date.
    fn run(index: usize, date: NaiveDate) -> RunActivity {
        RunActivity {
            id: format!("run-{index}"),
            start_date_local: date.and_hms_opt(6, 0, 0).expect("a valid time"),
            r#type: Some("Run".to_string()),
            distance_m: Some(10_000.0),
            moving_time_sec: Some(3600),
            elapsed_time_sec: Some(3600),
            race: false,
            paired_event_id: None,
            intervals: Vec::new(),
            name: None,
            average_heartrate: None,
            icu_training_load: None,
        }
    }
}
