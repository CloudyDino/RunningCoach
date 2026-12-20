//! The two JSON configurations the Kotlin files name (`Dtos.kt`'s `IntervalsJson` and
//! `PreferenceRecords.kt`'s `PreferencesJson`).
//!
//! Kotlin passes its configured `Json` instance around; the Rust mirror is this enum, because the
//! only thing a caller can vary is which configuration a value is parsed or encoded with. The
//! request/response encoding the client does is plain compact `serde_json` driven by the DTOs'
//! serde attributes — `ignoreUnknownKeys` is serde's default, and `encodeDefaults`/
//! `explicitNulls = false` map to the attributes recorded in DECISIONS batch 37. The enum exists
//! for the pretty-vs-compact choice `retired_basis_fields::canonical_but_retired` and
//! the re-encode checks need.

/// Which JSON configuration a value is parsed or encoded with.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum JsonConfig {
    /// `IntervalsJson`: compact; unknown keys ignored; defaults written; null fields left out.
    Intervals,
    /// `PreferencesJson`: pretty-printed with a four-space indent; unknown keys ignored.
    Preferences,
}

impl JsonConfig {
    /// Parses `text`. Both configurations parse identically — their settings differ only in
    /// encoding and unknown-key handling, and serde ignores unknown keys by default.
    pub fn parse(&self, text: &str) -> Result<serde_json::Value, serde_json::Error> {
        serde_json::from_str(text)
    }

    /// Encodes `value`: [`JsonConfig::Preferences`] pretty-prints with kotlinx's four-space
    /// indent (its `prettyPrintIndent` default, verified in the 1.13.0 source), [`JsonConfig::Intervals`]
    /// is compact. Scalars go through `serde_json`, so a value whose float only Kotlin would
    /// spell with an exponent (`1.0E20`) is the one difference from a Kotlin-written file; no
    /// stored record holds one.
    pub fn encode(&self, value: &serde_json::Value) -> String {
        match self {
            Self::Preferences => {
                let mut out = String::new();
                write_pretty(value, 0, &mut out);
                out
            }
            Self::Intervals => serde_json::to_string(value).expect("a Value always encodes"),
        }
    }
}

const INDENT: &str = "    ";

fn write_pretty(value: &serde_json::Value, level: usize, out: &mut String) {
    match value {
        serde_json::Value::Object(map) => {
            if map.is_empty() {
                out.push_str("{}");
                return;
            }
            out.push_str("{\n");
            for (index, (key, item)) in map.iter().enumerate() {
                if index > 0 {
                    out.push_str(",\n");
                }
                push_indent(out, level + 1);
                out.push_str(&serde_json::to_string(key).expect("a String always encodes"));
                out.push_str(": ");
                write_pretty(item, level + 1, out);
            }
            out.push('\n');
            push_indent(out, level);
            out.push('}');
        }
        serde_json::Value::Array(items) => {
            if items.is_empty() {
                out.push_str("[]");
                return;
            }
            out.push_str("[\n");
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    out.push_str(",\n");
                }
                push_indent(out, level + 1);
                write_pretty(item, level + 1, out);
            }
            out.push('\n');
            push_indent(out, level);
            out.push(']');
        }
        scalar => out.push_str(&serde_json::to_string(scalar).expect("a scalar always encodes")),
    }
}

fn push_indent(out: &mut String, level: usize) {
    for _ in 0..level {
        out.push_str(INDENT);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preferences_encoding_is_pretty_with_the_pinned_fragments() {
        // PreferencesTest pins a stored fragment `\"THURSDAY\": null` — the `": "` separator a
        // pretty-printed file holds — and the four-space indent is kotlinx's default.
        let value = JsonConfig::Preferences
            .parse(r#"{"awayPeriods": [{"first": "2027-04-01"}], "THURSDAY": null}"#)
            .unwrap();
        let encoded = JsonConfig::Preferences.encode(&value);
        assert!(encoded.contains("\"THURSDAY\": null"), "{encoded}");
        assert!(
            encoded.contains("\n    \"awayPeriods\": [\n        {\n            \"first\""),
            "{encoded}"
        );
        // The round trip reads back identically.
        assert_eq!(value, JsonConfig::Preferences.parse(&encoded).unwrap());
        // The intervals configuration is compact, in insertion order (kotlinx's JsonObject keeps
        // it; serde_json's `preserve_order` does too).
        assert_eq!(
            r#"{"awayPeriods":[{"first":"2027-04-01"}],"THURSDAY":null}"#,
            JsonConfig::Intervals.encode(&value),
        );
    }
}
