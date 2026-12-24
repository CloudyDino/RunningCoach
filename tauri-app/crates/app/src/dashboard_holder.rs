//! Dashboard read inputs from `DashboardHolder.kt`.
//!
//! This batch owns read wiring and leaves publication, preferences, projection and UI composition
//! to later Dashboard batches.

use std::collections::BTreeSet;

use chrono::{Duration, NaiveDate};
use runningcoach_data::dtos::TrainingPlanDto;
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_math::monday_on_or_before;
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::wellness::WellnessRecord;

use crate::app_session::DASHBOARD_WEEKS;
use crate::athlete_reads::{AthleteReadError, AthleteReads};
use crate::selected_athlete_session::SelectionCommitToken;

pub const FITNESS_WEEKS_AHEAD: u8 = 2;
pub const PLANNED_WEEKS_AHEAD: u8 = 4;
pub const UPCOMING_DAYS: u8 = 7;

/// An inclusive upstream read range, in the athlete's local calendar.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DashboardReadRange {
    pub oldest: NaiveDate,
    pub newest: NaiveDate,
}

/// Immutable owner and athlete identity captured before any Dashboard request starts.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DashboardReadScope {
    pub owner_id: String,
    pub athlete_id: String,
    pub selection_epoch: i64,
}

impl DashboardReadScope {
    pub fn capture(reads: &AthleteReads) -> Self {
        let selection = selection_token(reads);
        Self {
            owner_id: reads.owner_id.clone(),
            athlete_id: selection.athlete_id,
            selection_epoch: selection.epoch,
        }
    }

    pub fn selection_token(&self) -> SelectionCommitToken {
        SelectionCommitToken {
            athlete_id: self.athlete_id.clone(),
            epoch: self.selection_epoch,
        }
    }

    fn is_current(&self, reads: &AthleteReads) -> bool {
        self.owner_id == reads.owner_id && self.selection_token() == selection_token(reads)
    }
}

#[derive(Debug)]
pub enum DashboardReadError {
    Read(AthleteReadError),
    StaleSelection,
}

impl std::fmt::Display for DashboardReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Read(error) => error.fmt(f),
            Self::StaleSelection => {
                f.write_str("The selected athlete changed before the Dashboard read completed.")
            }
        }
    }
}

impl std::error::Error for DashboardReadError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Read(error) => Some(error),
            Self::StaleSelection => None,
        }
    }
}

impl From<AthleteReadError> for DashboardReadError {
    fn from(error: AthleteReadError) -> Self {
        Self::Read(error)
    }
}

/// The three fatal, staged reads at the start of `DashboardHolder.refresh`.
#[derive(Debug)]
pub struct DashboardReadInputs {
    pub scope: DashboardReadScope,
    pub plan: TrainingPlanDto,
    pub today: NaiveDate,
    pub activity_range: DashboardReadRange,
    pub wellness_range: DashboardReadRange,
    pub activities: Vec<RunActivity>,
    pub wellness: Vec<WellnessRecord>,
}

/// Plan-context reads. A failed owner-folder read is retained for the holder's matching-local
/// fallback; a failed workout or event read makes this phase unavailable.
#[derive(Debug)]
pub struct DashboardPlanReadInputs {
    pub scope: DashboardReadScope,
    pub plan_id: Option<i64>,
    pub event_range: DashboardReadRange,
    pub events: Vec<CalendarEvent>,
    pub owner_folders: Option<Result<Vec<FolderSnapshot>, AthleteReadError>>,
    pub workouts: Vec<PlanWorkout>,
}

/// Read the training plan, 12-week activity history and 12-week/two-week-ahead wellness window.
///
/// Every athlete-scoped request uses the immutable athlete captured in `scope`. The mutable
/// selection is consulted only to reject a stale result before it is returned.
pub async fn read_dashboard_inputs(
    reads: &AthleteReads,
    scope: DashboardReadScope,
) -> Result<DashboardReadInputs, DashboardReadError> {
    ensure_current(reads, &scope)?;
    let plan = reads.training_plan(&scope.athlete_id).await?;
    let today = reads.today(&plan);
    let activity_range = DashboardReadRange {
        oldest: today - Duration::weeks(i64::from(DASHBOARD_WEEKS)),
        newest: today,
    };
    let wellness_range = DashboardReadRange {
        oldest: activity_range.oldest,
        newest: today + Duration::weeks(i64::from(FITNESS_WEEKS_AHEAD)),
    };
    let activities = reads
        .activities(
            activity_range.oldest,
            activity_range.newest,
            &BTreeSet::new(),
            &scope.athlete_id,
        )
        .await?;
    let wellness = reads
        .wellness(
            wellness_range.oldest,
            wellness_range.newest,
            &scope.athlete_id,
        )
        .await?;
    ensure_current(reads, &scope)?;

    Ok(DashboardReadInputs {
        scope,
        plan,
        today,
        activity_range,
        wellness_range,
        activities,
        wellness,
    })
}

/// Read the Dashboard's applied-plan calendar, owner folders and owner-library workouts.
///
/// The event range matches `DashboardHolder`: this week through the four following weeks, with
/// `AthleteReads::events_with_lookback` widening the request for long-running calendar spans.
pub async fn read_dashboard_plan_inputs(
    reads: &AthleteReads,
    scope: DashboardReadScope,
    plan: &TrainingPlanDto,
    today: NaiveDate,
) -> Result<DashboardPlanReadInputs, DashboardReadError> {
    ensure_current(reads, &scope)?;
    let monday = monday_on_or_before(today);
    let event_range = DashboardReadRange {
        oldest: monday,
        newest: monday + Duration::weeks(i64::from(PLANNED_WEEKS_AHEAD + 1)) - Duration::days(1),
    };
    let plan_id = plan.training_plan_id;
    let owner_folders = match plan_id {
        Some(_) => Some(reads.owner_folders().await),
        None => None,
    };
    let workouts = match plan_id {
        Some(folder_id) => reads.folder_workouts(folder_id).await?,
        None => Vec::new(),
    };
    let events = reads
        .events_with_lookback(event_range.oldest, event_range.newest, &scope.athlete_id)
        .await?;
    ensure_current(reads, &scope)?;

    Ok(DashboardPlanReadInputs {
        scope,
        plan_id,
        event_range,
        events,
        owner_folders,
        workouts,
    })
}

fn selection_token(reads: &AthleteReads) -> SelectionCommitToken {
    SelectionCommitToken {
        athlete_id: reads.selected_athlete_id(),
        epoch: reads.selection_epoch(),
    }
}

fn ensure_current(
    reads: &AthleteReads,
    scope: &DashboardReadScope,
) -> Result<(), DashboardReadError> {
    scope
        .is_current(reads)
        .then_some(())
        .ok_or(DashboardReadError::StaleSelection)
}
