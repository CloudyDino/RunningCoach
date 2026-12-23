//! The versioned, owner-scoped pending-intent record shared by the browser journal ABI.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::reservation::ResourceSet;

pub const CURRENT_INTENT_SCHEMA: u32 = 1;

/// A durable operation whose resources and upstream outcome are still owned by the journal.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct PendingIntent {
    pub schema_version: u32,
    pub id: String,
    pub operation: String,
    pub details: Value,
    pub resources: ResourceSet,
}

impl PendingIntent {
    pub fn validate(&self) -> Result<(), String> {
        if self.schema_version != CURRENT_INTENT_SCHEMA {
            return Err(format!(
                "pending intent schema version {} is not supported",
                self.schema_version
            ));
        }
        if self.id.trim().is_empty() {
            return Err("pending intent identity is blank".to_string());
        }
        if self.operation.trim().is_empty() {
            return Err("pending intent operation is blank".to_string());
        }
        if self.resources.is_empty() {
            return Err("pending intent has no resources".to_string());
        }
        let details_schema = self
            .details
            .as_object()
            .and_then(|details| details.get("schemaVersion"))
            .and_then(Value::as_u64);
        if !details_schema.is_some_and(|schema| schema > 0 && schema <= u64::from(u32::MAX)) {
            return Err("pending intent details have no schema version".to_string());
        }
        Ok(())
    }

    pub fn decode(text: &str) -> Result<Self, String> {
        let intent: Self = serde_json::from_str(text)
            .map_err(|error| format!("pending intent is invalid: {error}"))?;
        intent.validate()?;
        Ok(intent)
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;
    use crate::reservation::Resource;

    #[test]
    fn a_pending_intent_round_trips_and_validates() {
        let intent = PendingIntent {
            schema_version: CURRENT_INTENT_SCHEMA,
            id: "intent-1".to_string(),
            operation: "plan".to_string(),
            details: json!({"schemaVersion": 1, "folderId": 7}),
            resources: ResourceSet::new([Resource::Folder {
                owner: "owner".to_string(),
                folder: 7,
            }]),
        };
        let encoded = serde_json::to_string(&intent).expect("encode");
        assert_eq!(intent, PendingIntent::decode(&encoded).expect("decode"));
    }

    #[test]
    fn a_pending_intent_rejects_unknown_or_invalid_fields() {
        assert!(PendingIntent::decode(
            r#"{"schemaVersion":1,"id":"intent-1","operation":"plan","details":{"schemaVersion":1},"resources":[]}"#
        )
        .is_err());
        assert!(PendingIntent::decode(
            r#"{"schemaVersion":2,"id":"intent-1","operation":"plan","details":{"schemaVersion":1},"resources":[{"Exclusive":null}],"future":true}"#
        )
        .is_err());
    }
}
