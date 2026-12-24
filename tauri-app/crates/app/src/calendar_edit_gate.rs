use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use serde::{Deserialize, Serialize};

use crate::calendar_state::CalendarStateRevisionV1;
use crate::write_coordinator::WriteAccess;
use std::sync::Arc;

pub const CALENDAR_METHODS: &[&str] = &["DANIELS", "SINGLES"];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarPrepareEditRequestV1 {
    pub entry_key: String,
    pub revision: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CalendarChooseMethodRequestV1 {
    pub reference: String,
    pub revision: u64,
    pub method: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum CalendarEditCapabilityV1 {
    Loading,
    Ready {
        reference: String,
        method: Option<String>,
    },
    NeedsMethod {
        reference: String,
        methods: Vec<String>,
    },
    MissingPlanContext {
        code: String,
        message: String,
    },
    StorageUnavailable {
        code: String,
        message: String,
    },
}

impl CalendarEditCapabilityV1 {
    pub fn missing_context(code: &str, message: &str) -> Self {
        Self::MissingPlanContext {
            code: code.to_string(),
            message: message.to_string(),
        }
    }

    pub fn storage_unavailable(code: &str, message: &str) -> Self {
        Self::StorageUnavailable {
            code: code.to_string(),
            message: message.to_string(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CalendarEditStorageStatus {
    Ready,
    Uninitialized,
    LostOrUnreadable,
    Busy,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CalendarEditReadinessError;

pub trait CalendarEditReadiness: MaybeSend + MaybeSync {
    fn inspect<'a>(
        &'a self,
        athlete_id: &'a str,
        revision: CalendarStateRevisionV1,
    ) -> BoxFuture<'a, Result<CalendarEditStorageStatus, CalendarEditReadinessError>>;
}

pub struct NativeCalendarEditReadiness {
    writes: Arc<dyn WriteAccess>,
}

#[derive(Debug, Default)]
pub struct AlwaysReadyCalendarEditReadiness;

impl NativeCalendarEditReadiness {
    pub fn new(writes: Arc<dyn WriteAccess>) -> Self {
        Self { writes }
    }
}

impl CalendarEditReadiness for NativeCalendarEditReadiness {
    fn inspect(
        &self,
        athlete_id: &str,
        _revision: CalendarStateRevisionV1,
    ) -> BoxFuture<'_, Result<CalendarEditStorageStatus, CalendarEditReadinessError>> {
        let status = if self.writes.in_flight().contains(athlete_id) {
            CalendarEditStorageStatus::Busy
        } else {
            CalendarEditStorageStatus::Ready
        };
        Box::pin(std::future::ready(Ok(status)))
    }
}

impl CalendarEditReadiness for AlwaysReadyCalendarEditReadiness {
    fn inspect<'a>(
        &'a self,
        _athlete_id: &'a str,
        _revision: CalendarStateRevisionV1,
    ) -> BoxFuture<'a, Result<CalendarEditStorageStatus, CalendarEditReadinessError>> {
        Box::pin(std::future::ready(Ok(CalendarEditStorageStatus::Ready)))
    }
}
