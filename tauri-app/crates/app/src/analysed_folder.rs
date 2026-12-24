//! Immutable review evidence retained by one analysis read.

use chrono::NaiveDate;
use runningcoach_data::preference_records::{AthleteSettings, PlanRecord};
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::training_method::MethodId;
use serde::ser::SerializeStruct;
use serde::Serialize;

use crate::analysis_session::CapturedAnalysisSelection;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AnalyseScope {
    Applied {
        method_hint: Option<MethodId>,
    },
    Folder {
        folder_id: i64,
        method_hint: Option<MethodId>,
    },
}

impl AnalyseScope {
    pub fn applied() -> Self {
        Self::Applied { method_hint: None }
    }

    pub fn applied_with_method(method_hint: MethodId) -> Self {
        Self::Applied {
            method_hint: Some(method_hint),
        }
    }

    pub fn folder(folder_id: i64) -> Self {
        Self::Folder {
            folder_id,
            method_hint: None,
        }
    }

    pub fn folder_with_method(folder_id: i64, method_hint: MethodId) -> Self {
        Self::Folder {
            folder_id,
            method_hint: Some(method_hint),
        }
    }

    pub fn folder_id(&self) -> Option<i64> {
        match self {
            Self::Applied { .. } => None,
            Self::Folder { folder_id, .. } => Some(*folder_id),
        }
    }

    pub fn method_hint(&self) -> Option<MethodId> {
        match self {
            Self::Applied { method_hint } | Self::Folder { method_hint, .. } => *method_hint,
        }
    }
}

impl Serialize for AnalyseScope {
    fn serialize<S>(&self, serializer: S) -> Result<S::Ok, S::Error>
    where
        S: serde::Serializer,
    {
        let mut state = serializer.serialize_struct("AnalyseScope", 3)?;
        match self {
            Self::Applied { method_hint } => {
                state.serialize_field("kind", "applied")?;
                state.serialize_field("folderId", &None::<i64>)?;
                state.serialize_field("methodHint", &method_hint.map(method_name))?;
            }
            Self::Folder {
                folder_id,
                method_hint,
            } => {
                state.serialize_field("kind", "folder")?;
                state.serialize_field("folderId", folder_id)?;
                state.serialize_field("methodHint", &method_hint.map(method_name))?;
            }
        }
        state.end()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysedFolderSummary {
    pub id: i64,
    pub name: String,
    pub start_date: Option<NaiveDate>,
    pub description: Option<String>,
    pub owner_id: Option<String>,
    pub starting_ctl: Option<i32>,
    pub starting_atl: Option<i32>,
}

impl From<&FolderSnapshot> for AnalysedFolderSummary {
    fn from(folder: &FolderSnapshot) -> Self {
        Self {
            id: folder.id,
            name: folder.name.clone(),
            start_date: folder.start_date,
            description: folder.description.clone(),
            owner_id: folder.athlete_id.clone(),
            starting_ctl: folder.starting_ctl,
            starting_atl: folder.starting_atl,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysedWorkout {
    pub id: i64,
    pub folder_id: i64,
    pub day: i32,
    pub name: String,
    pub description: Option<String>,
    pub doc: Option<String>,
    #[serde(skip)]
    pub raw: PlanWorkout,
}

impl From<&PlanWorkout> for AnalysedWorkout {
    fn from(workout: &PlanWorkout) -> Self {
        Self {
            id: workout.id,
            folder_id: workout.folder_id,
            day: workout.day,
            name: workout.name.clone(),
            description: workout.description.clone(),
            doc: workout.doc.as_ref().map(|doc| format!("{doc:?}")),
            raw: workout.clone(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysedFolder {
    pub selection: CapturedAnalysisSelection,
    pub folder: AnalysedFolderSummary,
    pub workouts: Vec<AnalysedWorkout>,
    pub record: Option<PlanRecord>,
    pub settings: AthleteSettings,
    pub today: NaiveDate,
    pub fingerprint: String,
    #[serde(skip)]
    pub raw_folder: FolderSnapshot,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AnalysisReview {
    pub selection: CapturedAnalysisSelection,
    pub scope: AnalyseScope,
    pub folder_id: i64,
    pub fingerprint: String,
}

pub(crate) fn for_accept(mut settings: AthleteSettings) -> AthleteSettings {
    settings.rejected_fingerprints.clear();
    settings
}

pub(crate) fn method_name(method: MethodId) -> &'static str {
    match method {
        MethodId::Daniels => "DANIELS",
        MethodId::Singles => "SINGLES",
    }
}
