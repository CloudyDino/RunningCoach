//! Read-only commissioning evidence for the shared availability writer.

use std::collections::BTreeSet;
use std::sync::Arc;

use chrono::Duration;
use runningcoach_data::commissioning::CommissioningRegistry;
use runningcoach_data::commissioning::{CommissioningError, CommissioningProbe, ProbeResult};
use runningcoach_data::dtos::EventDto;
use runningcoach_data::intervals_api_exception::IntervalsApiException;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_domain::calendar_span::{AppSpanMarker, InjuryReportMarker, MAX_REPORT_AGE_DAYS};

use crate::app_session::AppSession;

const FORWARD_WINDOW_DAYS: i64 = 730;
pub const AVAILABILITY_COMMISSIONING_OPERATION: &str = "availability";

pub trait AvailabilityProbeReads: MaybeSend + MaybeSync {
    fn owner_id(&self) -> &str;
    fn athlete_ids(&self) -> Vec<String>;
    fn today(&self) -> chrono::NaiveDate;
    fn events<'a>(
        &'a self,
        athlete_id: &'a str,
        first: &'a str,
        last: &'a str,
    ) -> BoxFuture<'a, Result<Vec<EventDto>, IntervalsApiException>>;
}

impl AvailabilityProbeReads for AppSession {
    fn owner_id(&self) -> &str {
        AppSession::owner_id(self)
    }

    fn athlete_ids(&self) -> Vec<String> {
        self.reads.athlete_ids()
    }

    fn today(&self) -> chrono::NaiveDate {
        self.device_today()
    }

    fn events<'a>(
        &'a self,
        athlete_id: &'a str,
        first: &'a str,
        last: &'a str,
    ) -> BoxFuture<'a, Result<Vec<EventDto>, IntervalsApiException>> {
        let categories = span_categories();
        Box::pin(async move {
            self.reads
                .client()
                .get_events(athlete_id, first, last, &categories)
                .await
        })
    }
}

/// Batch B registers this read-only probe before any Calendar edit capability can use F6.
pub struct AvailabilityCommissioningProbe {
    reads: Arc<dyn AvailabilityProbeReads>,
}

impl AvailabilityCommissioningProbe {
    pub fn new(reads: Arc<dyn AvailabilityProbeReads>) -> Self {
        Self { reads }
    }
}

impl CommissioningProbe for AvailabilityCommissioningProbe {
    fn probe<'a>(
        &'a self,
        owner_id: &'a str,
    ) -> BoxFuture<'a, Result<ProbeResult, CommissioningError>> {
        Box::pin(async move {
            if owner_id.trim().is_empty() || owner_id != self.reads.owner_id() {
                return Err(CommissioningError::new(
                    "availability probe owner does not match the connected account",
                ));
            }

            let last = self
                .reads
                .today()
                .checked_add_signed(Duration::days(FORWARD_WINDOW_DAYS))
                .unwrap_or(chrono::NaiveDate::MAX);
            let first = self
                .reads
                .today()
                .checked_sub_signed(Duration::days(MAX_REPORT_AGE_DAYS))
                .unwrap_or(chrono::NaiveDate::MIN);
            for athlete_id in self.reads.athlete_ids() {
                let events = self
                    .reads
                    .events(&athlete_id, &first.to_string(), &last.to_string())
                    .await
                    .map_err(|_| {
                        CommissioningError::new(
                            "the availability commissioning read could not be completed",
                        )
                    })?;
                if events.iter().any(has_fresh_span_artifact) {
                    return Ok(ProbeResult::ArtifactFound);
                }
            }
            Ok(ProbeResult::NoArtifact)
        })
    }
}

pub fn register_availability(
    registry: &mut CommissioningRegistry,
    enabled: bool,
    probe: Box<dyn CommissioningProbe>,
) -> Result<(), CommissioningError> {
    registry.register_operation(AVAILABILITY_COMMISSIONING_OPERATION, enabled)?;
    registry.register_probe(AVAILABILITY_COMMISSIONING_OPERATION, probe)
}

fn span_categories() -> BTreeSet<String> {
    BTreeSet::from([
        "SICK".to_string(),
        "INJURED".to_string(),
        "HOLIDAY".to_string(),
    ])
}

fn has_fresh_span_artifact(event: &EventDto) -> bool {
    let Some(external_id) = event.external_id.as_deref() else {
        return false;
    };
    if AppSpanMarker::parse(external_id).is_some() {
        return matches!(event.category.as_str(), "SICK" | "INJURED" | "HOLIDAY");
    }
    matches!(event.category.as_str(), "SICK" | "INJURED")
        && InjuryReportMarker::parse(external_id).is_some()
}

#[cfg(test)]
mod tests {
    use std::future::ready;
    use std::sync::Mutex;

    use super::*;

    struct FakeReads {
        events: Mutex<Vec<EventDto>>,
    }

    impl AvailabilityProbeReads for FakeReads {
        fn owner_id(&self) -> &str {
            "owner"
        }

        fn athlete_ids(&self) -> Vec<String> {
            vec!["owner".to_string()]
        }

        fn today(&self) -> chrono::NaiveDate {
            chrono::NaiveDate::from_ymd_opt(2026, 12, 7).unwrap()
        }

        fn events<'a>(
            &'a self,
            _athlete_id: &'a str,
            _first: &'a str,
            _last: &'a str,
        ) -> BoxFuture<'a, Result<Vec<EventDto>, IntervalsApiException>> {
            Box::pin(ready(Ok(self.events.lock().unwrap().clone())))
        }
    }

    fn event(category: &str, external_id: &str) -> EventDto {
        EventDto {
            id: 1,
            category: category.to_string(),
            start_date_local: "2026-12-07T00:00:00".to_string(),
            name: Some("Synthetic span".to_string()),
            plan_folder_id: None,
            plan_workout_id: None,
            end_date_local: None,
            description: None,
            training_availability: Some("UNAVAILABLE".to_string()),
            max_training_time: None,
            can_train_sports: None,
            r#type: None,
            distance: None,
            distance_target: None,
            external_id: Some(external_id.to_string()),
            workout_doc: None,
        }
    }

    #[test]
    fn probe_finds_fresh_markers_but_not_legacy_or_wrong_category_tags() {
        let uuid = "123e4567-e89b-12d3-a456-426614174000";
        for (category, marker) in [
            ("SICK", format!("rc:injury:v1:active:{uuid}")),
            (
                "INJURED",
                format!("rc:injury:v1:resolved:2026-12-06:{uuid}"),
            ),
            ("HOLIDAY", format!("rc:span:v1:{uuid}")),
        ] {
            assert!(has_fresh_span_artifact(&event(category, &marker)));
        }
        assert!(!has_fresh_span_artifact(&event(
            "HOLIDAY",
            &format!("rc:injury:v1:active:{uuid}"),
        )));
        assert!(!has_fresh_span_artifact(&event(
            "INJURED",
            &format!("runningcoach:injury:v1:active:{uuid}"),
        )));
    }

    #[tokio::test]
    async fn probe_refuses_a_foreign_owner_and_returns_read_only_artifact_evidence() {
        let probe = AvailabilityCommissioningProbe::new(Arc::new(FakeReads {
            events: Mutex::new(vec![event(
                "HOLIDAY",
                "rc:span:v1:123e4567-e89b-12d3-a456-426614174000",
            )]),
        }));
        for _ in 0..100 {
            assert!(probe.probe("other").await.is_err());
            assert_eq!(
                ProbeResult::ArtifactFound,
                probe.probe("owner").await.unwrap()
            );
        }
    }

    #[tokio::test]
    async fn registered_availability_probe_is_required_and_read_only() {
        for _ in 0..100 {
            let mut missing = CommissioningRegistry::new();
            missing
                .register_operation(AVAILABILITY_COMMISSIONING_OPERATION, true)
                .unwrap();
            assert!(missing.require_enabled_probes().is_err());
            let mut registry = CommissioningRegistry::new();
            register_availability(
                &mut registry,
                true,
                Box::new(AvailabilityCommissioningProbe::new(Arc::new(FakeReads {
                    events: Mutex::new(Vec::new()),
                }))),
            )
            .expect("register operation and probe");
            registry.require_enabled_probes().expect("probe registered");
            assert!(!registry.probe_all("owner").await.expect("probe read"));
        }
    }
}
