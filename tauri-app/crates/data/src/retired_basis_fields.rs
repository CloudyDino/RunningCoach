//! Progression-basis fields a plan record written before 2026-12-15 holds and nothing reads
//! since regain was removed (`RetiredBasisFields.kt`): established volume and whether a recent
//! injury turned regain off. Every reader drops them, and a strict reader that re-encodes what
//! it read takes a record that is canonical but for them, so the next write stores it without
//! them.
//!
//! Kotlin's `internal object` becomes free functions in a `pub` module: the crate boundary
//! replaces Kotlin's module boundary, so the app layer (which composes the data and domain
//! crates) can reach them.

use serde_json::{Map, Value};

use crate::json_config::JsonConfig;

/// The retired field names, in the order a legacy record holds them.
pub const NAMES: [&str; 2] = ["establishedVolume", "recentInjury"];

const BASIS: &str = "basis";

fn is_retired(key: &str) -> bool {
    NAMES.contains(&key)
}

/// `basis` without the retired fields.
pub fn strip(basis: &Map<String, Value>) -> Map<String, Value> {
    if basis.keys().any(|key| is_retired(key)) {
        basis
            .iter()
            .filter(|(key, _)| !is_retired(key))
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect()
    } else {
        basis.clone()
    }
}

/// `element` with the retired fields dropped from every object held under a `basis` key, at any
/// depth.
pub fn strip_all(element: &Value) -> Value {
    strip_all_inner(element, None)
}

fn strip_all_inner(element: &Value, key: Option<&str>) -> Value {
    match element {
        Value::Object(map) => {
            let stripped = if key == Some(BASIS) {
                strip(map)
            } else {
                map.clone()
            };
            Value::Object(
                stripped
                    .iter()
                    .map(|(key, value)| (key.clone(), strip_all_inner(value, Some(key))))
                    .collect(),
            )
        }
        Value::Array(items) => Value::Array(
            items
                .iter()
                .map(|item| strip_all_inner(item, None))
                .collect(),
        ),
        other => other.clone(),
    }
}

/// Whether `payload` is `canonical`, the `json` encoding of the value read from it, but for
/// retired fields its basis objects still hold, each in its place: an older record that is
/// otherwise exactly canonical. False when `payload` holds no retired field or does not parse.
///
/// The `json` configuration only shapes the re-encode of the restored tree, which every caller
/// writes compactly (their `Json { encodeDefaults = true }` and both crate configs agree on a
/// `JsonElement`), so the comparison is byte-exact.
pub fn canonical_but_retired(json: &JsonConfig, canonical: &Value, payload: &str) -> bool {
    let original = match json.parse(payload) {
        Ok(value) => value,
        // Kotlin catches `SerializationException` and returns false.
        Err(_) => return false,
    };
    if strip_all(&original) == original {
        return false;
    }
    json.encode(&restore(canonical, &original, None)) == payload
}

/// `canonical` with the retired fields of `original`'s basis objects put back where they were.
fn restore(canonical: &Value, original: &Value, key: Option<&str>) -> Value {
    match (canonical, original) {
        (Value::Object(canonical_map), Value::Object(original_map)) if key == Some(BASIS) => {
            // Only the retired fields may be missing, and the rest must be in canonical order.
            let mut filtered: Vec<&str> = Vec::new();
            for (key, _) in original_map.iter() {
                if !is_retired(key) || canonical_map.contains_key(key) {
                    filtered.push(key.as_str());
                }
            }
            let canonical_keys: Vec<&str> = canonical_map.keys().map(|key| key.as_str()).collect();
            if filtered != canonical_keys {
                canonical.clone()
            } else {
                Value::Object(
                    original_map
                        .iter()
                        .map(|(key, value)| {
                            let restored = match canonical_map.get(key) {
                                Some(canonical_value) => restore(canonical_value, value, Some(key)),
                                None => value.clone(),
                            };
                            (key.clone(), restored)
                        })
                        .collect(),
                )
            }
        }
        (Value::Object(canonical_map), Value::Object(original_map)) => Value::Object(
            canonical_map
                .iter()
                .map(|(key, value)| {
                    let restored = match original_map.get(key) {
                        Some(original_value) => restore(value, original_value, Some(key)),
                        None => value.clone(),
                    };
                    (key.clone(), restored)
                })
                .collect(),
        ),
        (Value::Array(canonical_items), Value::Array(original_items))
            if canonical_items.len() == original_items.len() =>
        {
            Value::Array(
                canonical_items
                    .iter()
                    .zip(original_items)
                    .map(|(canonical_item, original_item)| {
                        restore(canonical_item, original_item, None)
                    })
                    .collect(),
            )
        }
        _ => canonical.clone(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn strip_drops_the_retired_fields_and_leaves_a_clean_basis_alone() {
        let basis = json!({
            "currentVolume": 16000.0,
            "establishedVolume": 20000.0,
            "recentInjury": false,
            "recentLongestRun": 6000.0
        });
        assert_eq!(
            json!({"currentVolume": 16000.0, "recentLongestRun": 6000.0}),
            Value::Object(strip(basis.as_object().unwrap())),
        );
        let clean = json!({"currentVolume": 16000.0});
        assert_eq!(clean, Value::Object(strip(clean.as_object().unwrap())));
    }

    #[test]
    fn strip_all_drops_retired_fields_from_every_basis_at_any_depth() {
        let element = json!({
            "plans": {"700": {"basis": {"currentVolume": 16000.0, "establishedVolume": 20000.0}}},
            "elsewhere": {"basis": {"currentVolume": 1.0, "recentInjury": true}},
            "notABasis": {"establishedVolume": 5.0}
        });
        assert_eq!(
            json!({
                "plans": {"700": {"basis": {"currentVolume": 16000.0}}},
                "elsewhere": {"basis": {"currentVolume": 1.0}},
                "notABasis": {"establishedVolume": 5.0}
            }),
            strip_all(&element),
        );
    }

    #[test]
    fn canonical_but_retired_accepts_only_the_exact_legacy_form() {
        // Mirrors BrowserRecordStoreTest.`preferencesWrittenWithRetiredBasisFieldsLoadAndAreRewrittenWithoutThem`:
        // the canonical basis, the legacy text that adds the retired fields in place, and the
        // near-misses the store must reject.
        let json = JsonConfig::Intervals;
        let canonical_text = r#"{"basis":{"currentVolume":16000.0,"recentLongestRun":6000.0}}"#;
        let canonical: Value = json.parse(canonical_text).unwrap();
        let legacy = r#"{"basis":{"currentVolume":16000.0,"establishedVolume":20000.0,"recentInjury":false,"recentLongestRun":6000.0}}"#;

        assert!(canonical_but_retired(&json, &canonical, legacy));
        // A changed number is no longer canonical.
        assert!(!canonical_but_retired(
            &json,
            &canonical,
            &legacy.replace("16000.0", "16000")
        ));
        // A changed separator is no longer canonical.
        assert!(!canonical_but_retired(
            &json,
            &canonical,
            &legacy.replace(",\"recentInjury\":false", ",\"recentInjury\":false ")
        ));
        // A payload holding no retired field is not "canonical but retired".
        assert!(!canonical_but_retired(&json, &canonical, canonical_text));
        // Malformed JSON is not canonical-but-retired either.
        assert!(!canonical_but_retired(&json, &canonical, "{\"basis\":"));
    }
}
