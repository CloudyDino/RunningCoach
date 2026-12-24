//! Connection-scoped, shared Form display selection.

use runningcoach_data::maybe_send::{MaybeSend, MaybeSync};
use runningcoach_data::preference_records::DisplayPrefs;
use serde::{Deserialize, Serialize};

use crate::connected_session::{OwnerProfile, ReadStatus};

pub const EFFECTIVE_FORM_SCHEMA: u32 = 1;

/// Shared read seam for Dashboard and Plan projections.
pub trait EffectiveFormRead: MaybeSend + MaybeSync {
    fn as_percent(&self) -> bool;
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum FormDisplay {
    FollowIntervals,
    PercentOfFitness,
    Absolute,
}

impl FormDisplay {
    pub fn from_stored(value: &str) -> Self {
        match value {
            "PERCENT_OF_FITNESS" => Self::PercentOfFitness,
            "ABSOLUTE" => Self::Absolute,
            _ => Self::FollowIntervals,
        }
    }

    pub fn effective(self, owner_form_as_percent: bool) -> bool {
        match self {
            Self::FollowIntervals => owner_form_as_percent,
            Self::PercentOfFitness => true,
            Self::Absolute => false,
        }
    }
}

/// A read-side cache. It must be shared by Dashboard and plan projection holders.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct EffectiveForm {
    connection_generation: Option<u64>,
    owner_form_as_percent: bool,
    owner_read_failed: bool,
}

impl EffectiveForm {
    pub fn refresh(
        &mut self,
        connection_generation: u64,
        owner: &OwnerProfile,
        display: &DisplayPrefs,
    ) -> EffectiveFormView {
        if self.connection_generation != Some(connection_generation) {
            self.connection_generation = Some(connection_generation);
            self.owner_form_as_percent = false;
            self.owner_read_failed = false;
        }

        match &owner.form_as_percent {
            ReadStatus::Value(value) => {
                self.owner_form_as_percent = *value;
                self.owner_read_failed = false;
            }
            ReadStatus::Missing => {
                self.owner_form_as_percent = false;
                self.owner_read_failed = false;
            }
            ReadStatus::Error(_) => {
                // A failed read refreshes no value. The previous value survives only while the
                // connection is unchanged; the generation transition above resets it.
                self.owner_read_failed = true;
            }
        }

        let display = FormDisplay::from_stored(&display.form_display);
        EffectiveFormView {
            display,
            owner_form_as_percent: self.owner_form_as_percent,
            form_as_percent: display.effective(self.owner_form_as_percent),
            owner_read_failed: self.owner_read_failed,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EffectiveFormView {
    pub display: FormDisplay,
    pub owner_form_as_percent: bool,
    pub form_as_percent: bool,
    pub owner_read_failed: bool,
}

impl EffectiveFormRead for EffectiveFormView {
    fn as_percent(&self) -> bool {
        self.form_as_percent
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EffectiveFormV1 {
    pub schema_version: u32,
    pub display: FormDisplay,
    pub form_as_percent: bool,
    pub owner_read_failed: bool,
}

impl From<EffectiveFormView> for EffectiveFormV1 {
    fn from(value: EffectiveFormView) -> Self {
        Self {
            schema_version: EFFECTIVE_FORM_SCHEMA,
            display: value.display,
            form_as_percent: value.form_as_percent,
            owner_read_failed: value.owner_read_failed,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::connected_session::{SessionReadError, SessionReadErrorKind};

    #[test]
    fn same_connection_retains_owner_value_after_error_even_with_override() {
        let mut form = EffectiveForm::default();
        let prefs = DisplayPrefs {
            form_display: "ABSOLUTE".to_string(),
            ..Default::default()
        };
        let first = form.refresh(
            7,
            &OwnerProfile {
                form_as_percent: ReadStatus::Value(true),
            },
            &prefs,
        );
        assert!(!first.form_as_percent);
        assert!(first.owner_form_as_percent);

        let failure = SessionReadError {
            kind: SessionReadErrorKind::Unavailable,
            status: None,
            message: "Owner profile is unavailable.",
        };
        let retained = form.refresh(
            7,
            &OwnerProfile {
                form_as_percent: ReadStatus::Error(failure),
            },
            &DisplayPrefs {
                form_display: "FOLLOW_INTERVALS".to_string(),
                ..Default::default()
            },
        );
        assert!(retained.owner_form_as_percent);
        assert!(retained.form_as_percent);
        assert!(retained.owner_read_failed);
    }

    #[test]
    fn connection_change_resets_follow_to_absolute_default() {
        let mut form = EffectiveForm::default();
        let owner_true = OwnerProfile {
            form_as_percent: ReadStatus::Value(true),
        };
        let prefs = DisplayPrefs::default();
        assert!(form.refresh(1, &owner_true, &prefs).form_as_percent);

        let changed = form.refresh(
            2,
            &OwnerProfile {
                form_as_percent: ReadStatus::Missing,
            },
            &prefs,
        );
        assert!(!changed.form_as_percent);
        assert!(!changed.owner_form_as_percent);
    }
}
