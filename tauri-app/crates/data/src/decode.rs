//! Path-tracking JSON decoding (`IntervalsClient.kt`'s `parseOrThrow` / `jsonLocation`).
//!
//! Kotlin decodes with kotlinx.serialization. A failure is a `RuntimeException` whose message
//! either carries a JSON path (`at path: $[0].id`, matched only at the end so a quoted value
//! cannot supply it) or names no path at all; `parseOrThrow` turns the two into
//! `"… returned an unreadable body at $location"` and `"… returned an unreadable body:
//! ${e::class.simpleName}"`. A `.jsonObject` cast on a non-object throws
//! `IllegalArgumentException` (kotlinx 1.13.0, verified by javap on the binary jar and a live
//! gradle run — the sources jar's `error("JsonObject")` resolves to a private helper, not
//! `kotlin.error`).
//!
//! Rust has no exception classes, so this module hands the client a [`ParseFailure`]:
//! [`ParseFailure::Path`] for a kotlinx `SerializationException` (its location string, a
//! `MissingFieldException`'s joined `$.field` names included) and [`ParseFailure::NoPath`] for
//! a non-serialization exception, carrying the Kotlin simple name the client would print.
//!
//! The path is tracked by a custom [`serde::de::Deserializer`] over a [`serde_json::Value`]:
//! the root is `$`, an array element is `$[i]`, an object field is `.key`. A struct's
//! `deserialize_struct` records a visitor-reported missing field as `struct path + "." + field`;
//! a mistyped value's deserializer records its own path. `serde_json`'s own errors carry only a
//! line/column, which is why a tracker is needed rather than reading the message back.

use serde::de::{self, Deserialize, Deserializer, MapAccess, SeqAccess, Visitor};
use serde_json::Value;

/// A decode failure, in the shape `parseOrThrow` needs: either the JSON location a
/// kotlinx `SerializationException` reports, or the simple name of a non-serialization
/// exception (which the client prints after a colon).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ParseFailure {
    /// A kotlinx `SerializationException`'s location: a JSON path (`$[0].id`), or a
    /// `MissingFieldException`'s missing fields joined onto the path they sit at.
    Path(String),
    /// An exception that names no path; the Kotlin simple name (`IllegalArgumentException`,
    /// `JsonDecodingException`, `NoSuchElementException`).
    NoPath(&'static str),
}

impl std::fmt::Display for ParseFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ParseFailure::Path(location) => write!(f, "at path: {location}"),
            ParseFailure::NoPath(name) => f.write_str(name),
        }
    }
}

impl std::error::Error for ParseFailure {}

/// The deserializer's internal error. `path` is `None` until the enclosing structure records
/// it: a visitor's `missing_field` knows only the field, and only `deserialize_struct` knows
/// the struct's path; a mistyped value's deserializer knows its own path immediately.
#[derive(Debug)]
enum DecodeError {
    MissingField {
        field: &'static str,
        path: Option<String>,
    },
    InvalidType {
        path: Option<String>,
    },
    WrongShape,
    Custom(String),
}

impl std::fmt::Display for DecodeError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            DecodeError::MissingField { field, .. } => write!(f, "missing field `{field}`"),
            DecodeError::InvalidType { .. } => f.write_str("invalid type"),
            DecodeError::WrongShape => f.write_str("unexpected JSON shape"),
            DecodeError::Custom(message) => f.write_str(message),
        }
    }
}

impl std::error::Error for DecodeError {}

impl de::Error for DecodeError {
    fn custom<T: std::fmt::Display>(msg: T) -> Self {
        DecodeError::Custom(msg.to_string())
    }

    fn missing_field(field: &'static str) -> Self {
        DecodeError::MissingField { field, path: None }
    }

    fn invalid_type(unexp: de::Unexpected, exp: &dyn de::Expected) -> Self {
        // The deserializer's own methods record the path; a visitor-raised one does not, and
        // `decode_with_path` then reports it without a location, as kotlinx reports a
        // `SerializationException` that names none.
        let _ = (unexp, exp);
        DecodeError::InvalidType { path: None }
    }
}

/// Decodes `T` from a [`Value`] whose root is `$`, recording the JSON path of the first
/// failure. This is the whole of the path tracker: every nested value is deserialized through
/// `ValueDeserializer`, which extends the path as it descends.
pub fn decode_with_path<T: for<'de> Deserialize<'de>>(value: &Value) -> Result<T, ParseFailure> {
    T::deserialize(ValueDeserializer {
        value,
        path: "$".to_string(),
    })
    .map_err(to_parse_failure)
}

/// Decodes `T` from `text`. Malformed JSON is a kotlinx `JsonDecodingException` (a
/// `SerializationException` that names no path); a decoded failure carries its path.
pub fn decode_str<T: for<'de> Deserialize<'de>>(text: &str) -> Result<T, ParseFailure> {
    let value: Value =
        serde_json::from_str(text).map_err(|_| ParseFailure::NoPath("JsonDecodingException"))?;
    decode_with_path(&value)
}

fn to_parse_failure(error: DecodeError) -> ParseFailure {
    match error {
        DecodeError::MissingField { field, path } => {
            // `jsonLocation` joins each missing field onto the path it sits at, defaulting to
            // the root when the exception names none.
            ParseFailure::Path(format!(
                "{}.{}",
                path.unwrap_or_else(|| "$".to_string()),
                field
            ))
        }
        DecodeError::InvalidType { path } => match path {
            Some(path) => ParseFailure::Path(path),
            None => ParseFailure::NoPath("SerializationException"),
        },
        DecodeError::WrongShape => ParseFailure::NoPath("IllegalArgumentException"),
        DecodeError::Custom(_) => ParseFailure::NoPath("SerializationException"),
    }
}

/// A [`Value`] plus the JSON path of the value it holds. One lifetime on purpose: the value
/// and every structure read from it share `'de`, so the nested accessors need no `'a: 'de`
/// bound.
struct ValueDeserializer<'de> {
    value: &'de Value,
    path: String,
}

impl<'de> ValueDeserializer<'de> {
    fn invalid_type(&self) -> DecodeError {
        DecodeError::InvalidType {
            path: Some(self.path.clone()),
        }
    }
}

impl<'de> Deserializer<'de> for ValueDeserializer<'de> {
    type Error = DecodeError;

    fn deserialize_any<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Null => visitor.visit_unit(),
            Value::Bool(b) => visitor.visit_bool(*b),
            Value::Number(n) => match n.as_i64() {
                Some(i) => visitor.visit_i64(i),
                None => visitor.visit_f64(n.as_f64().unwrap_or_default()),
            },
            Value::String(s) => visitor.visit_str(s),
            Value::Array(items) => {
                let mut seq = PathSeqAccess {
                    items: items.iter(),
                    path: self.path.clone(),
                    index: 0,
                };
                visitor.visit_seq(&mut seq)
            }
            Value::Object(map) => {
                let entries: Vec<(&String, &Value)> = map.iter().collect();
                let mut map_access = PathMapAccess {
                    entries,
                    index: 0,
                    path: self.path.clone(),
                };
                visitor.visit_map(&mut map_access)
            }
        }
    }

    fn deserialize_bool<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Bool(b) => visitor.visit_bool(*b),
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_i8<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_i64(visitor)
    }

    fn deserialize_i16<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_i64(visitor)
    }

    fn deserialize_i32<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_i64(visitor)
    }

    fn deserialize_i64<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Number(n) => match n.as_i64() {
                Some(i) => visitor.visit_i64(i),
                None => Err(self.invalid_type()),
            },
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_i128<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_i64(visitor)
    }

    fn deserialize_u8<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_u64(visitor)
    }

    fn deserialize_u16<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_u64(visitor)
    }

    fn deserialize_u32<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_u64(visitor)
    }

    fn deserialize_u64<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Number(n) => match n.as_u64() {
                Some(u) => visitor.visit_u64(u),
                None => Err(self.invalid_type()),
            },
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_u128<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_u64(visitor)
    }

    fn deserialize_f32<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_f64(visitor)
    }

    fn deserialize_f64<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Number(n) => match n.as_f64() {
                Some(f) => visitor.visit_f64(f),
                None => Err(self.invalid_type()),
            },
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_char<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::String(s) => {
                let mut chars = s.chars();
                match (chars.next(), chars.next()) {
                    (Some(c), None) => visitor.visit_char(c),
                    _ => Err(self.invalid_type()),
                }
            }
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_str<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::String(s) => visitor.visit_str(s),
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_string<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_str(visitor)
    }

    fn deserialize_bytes<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_any(visitor)
    }

    fn deserialize_byte_buf<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_any(visitor)
    }

    fn deserialize_option<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        // kotlinx reads an explicit JSON null as a null value; an absent field never reaches
        // here (the struct visitor defaults it), so only `Value::Null` is `None`.
        match self.value {
            Value::Null => visitor.visit_none(),
            _ => visitor.visit_some(ValueDeserializer {
                value: self.value,
                path: self.path.clone(),
            }),
        }
    }

    fn deserialize_unit<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Null => visitor.visit_unit(),
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_unit_struct<V>(
        self,
        _name: &'static str,
        visitor: V,
    ) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_unit(visitor)
    }

    fn deserialize_newtype_struct<V>(
        self,
        _name: &'static str,
        visitor: V,
    ) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        visitor.visit_newtype_struct(self)
    }

    fn deserialize_seq<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Array(items) => {
                let mut seq = PathSeqAccess {
                    items: items.iter(),
                    path: self.path.clone(),
                    index: 0,
                };
                visitor.visit_seq(&mut seq)
            }
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_tuple<V>(self, _len: usize, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_seq(visitor)
    }

    fn deserialize_tuple_struct<V>(
        self,
        _name: &'static str,
        _len: usize,
        visitor: V,
    ) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_seq(visitor)
    }

    fn deserialize_map<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Object(map) => {
                let entries: Vec<(&String, &Value)> = map.iter().collect();
                let mut map_access = PathMapAccess {
                    entries,
                    index: 0,
                    path: self.path.clone(),
                };
                visitor.visit_map(&mut map_access)
            }
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_struct<V>(
        self,
        _name: &'static str,
        _fields: &'static [&'static str],
        visitor: V,
    ) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        match self.value {
            Value::Object(map) => {
                let entries: Vec<(&String, &Value)> = map.iter().collect();
                let map_access = PathMapAccess {
                    entries,
                    index: 0,
                    path: self.path.clone(),
                };
                // A visitor-reported missing field knows only the field name; this is the
                // first point that knows the struct's path, so it records it here.
                match visitor.visit_map(map_access) {
                    Ok(value) => Ok(value),
                    Err(DecodeError::MissingField { field, path: None }) => {
                        Err(DecodeError::MissingField {
                            field,
                            path: Some(self.path.clone()),
                        })
                    }
                    Err(other) => Err(other),
                }
            }
            _ => Err(DecodeError::WrongShape),
        }
    }

    fn deserialize_enum<V>(
        self,
        _name: &'static str,
        _variants: &'static [&'static str],
        visitor: V,
    ) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        // The only enum the DTOs carry (`AvailabilityCategory`) is write-only; a stored record
        // never holds one. A string value is read as the variant name, as kotlinx does.
        match self.value {
            Value::String(s) => visitor.visit_enum(EnumAccess { name: s }),
            _ => Err(self.invalid_type()),
        }
    }

    fn deserialize_identifier<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_str(visitor)
    }

    fn deserialize_ignored_any<V>(self, visitor: V) -> Result<V::Value, Self::Error>
    where
        V: Visitor<'de>,
    {
        self.deserialize_any(visitor)
    }
}

/// Reads one object's entries in insertion order (`preserve_order`), extending the path with
/// `.key` for each value — the same convention kotlinx's path tracker uses for a field.
struct PathMapAccess<'de> {
    entries: Vec<(&'de String, &'de Value)>,
    index: usize,
    path: String,
}

impl<'de> MapAccess<'de> for PathMapAccess<'de> {
    type Error = DecodeError;

    fn next_key_seed<K>(&mut self, seed: K) -> Result<Option<K::Value>, Self::Error>
    where
        K: de::DeserializeSeed<'de>,
    {
        match self.entries.get(self.index) {
            Some((key, _)) => seed
                .deserialize(de::value::BorrowedStrDeserializer::new(key.as_str()))
                .map(Some),
            None => Ok(None),
        }
    }

    fn next_value_seed<V>(&mut self, seed: V) -> Result<V::Value, Self::Error>
    where
        V: de::DeserializeSeed<'de>,
    {
        match self.entries.get(self.index) {
            Some((key, value)) => {
                self.index += 1;
                seed.deserialize(ValueDeserializer {
                    value,
                    path: format!("{}.{}", self.path, key),
                })
            }
            None => Err(DecodeError::Custom("expected a value".to_string())),
        }
    }

    fn size_hint(&self) -> Option<usize> {
        Some(self.entries.len() - self.index)
    }
}

/// Reads one array's elements, extending the path with `[i]` for each.
struct PathSeqAccess<'de> {
    items: std::slice::Iter<'de, Value>,
    path: String,
    index: usize,
}

impl<'de> SeqAccess<'de> for PathSeqAccess<'de> {
    type Error = DecodeError;

    fn next_element_seed<T>(&mut self, seed: T) -> Result<Option<T::Value>, Self::Error>
    where
        T: de::DeserializeSeed<'de>,
    {
        match self.items.next() {
            Some(value) => {
                let index = self.index;
                self.index += 1;
                seed.deserialize(ValueDeserializer {
                    value,
                    path: format!("{}[{index}]", self.path),
                })
                .map(Some)
            }
            None => Ok(None),
        }
    }

    fn size_hint(&self) -> Option<usize> {
        Some(self.items.len())
    }
}

/// Reads an enum's variant name; the only supported form is a string.
struct EnumAccess<'de> {
    name: &'de str,
}

impl<'de> de::EnumAccess<'de> for EnumAccess<'de> {
    type Error = DecodeError;
    type Variant = UnitOnlyVariant;

    fn variant_seed<V>(self, seed: V) -> Result<(V::Value, Self::Variant), Self::Error>
    where
        V: de::DeserializeSeed<'de>,
    {
        let variant = seed.deserialize(de::value::BorrowedStrDeserializer::new(self.name))?;
        Ok((variant, UnitOnlyVariant))
    }
}

/// Every enum the DTOs carry has unit variants only, so no variant data is read.
struct UnitOnlyVariant;

impl<'de> de::VariantAccess<'de> for UnitOnlyVariant {
    type Error = DecodeError;

    fn unit_variant(self) -> Result<(), DecodeError> {
        Ok(())
    }

    fn newtype_variant_seed<T>(self, _seed: T) -> Result<T::Value, DecodeError>
    where
        T: de::DeserializeSeed<'de>,
    {
        Err(DecodeError::Custom("expected a unit variant".to_string()))
    }

    fn tuple_variant<V>(self, _len: usize, _visitor: V) -> Result<V::Value, DecodeError>
    where
        V: Visitor<'de>,
    {
        Err(DecodeError::Custom("expected a unit variant".to_string()))
    }

    fn struct_variant<V>(
        self,
        _fields: &'static [&'static str],
        _visitor: V,
    ) -> Result<V::Value, DecodeError>
    where
        V: Visitor<'de>,
    {
        Err(DecodeError::Custom("expected a unit variant".to_string()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Deserialize;

    #[derive(Deserialize, Debug, PartialEq)]
    struct FolderLike {
        id: i64,
        name: String,
    }

    #[derive(Deserialize, Debug, PartialEq)]
    struct AthleteLike {
        id: String,
        #[serde(rename = "sport_settings")]
        sport_settings: Vec<String>,
    }

    #[test]
    fn a_missing_field_in_a_list_element_is_named_with_its_path() {
        // IntervalsClientTest.`a missing or mistyped field is named with the method and endpoint path`
        let error = decode_str::<Vec<FolderLike>>(r#"[{"name":"Plan A"}]"#).unwrap_err();
        assert_eq!(ParseFailure::Path("$[0].id".to_string()), error);
        let error =
            decode_str::<Vec<FolderLike>>(r#"[{"id":"eleven","name":"Plan A"}]"#).unwrap_err();
        assert_eq!(ParseFailure::Path("$[0].id".to_string()), error);
    }

    #[test]
    fn a_missing_field_at_the_root_is_named_with_the_root_path() {
        // IntervalsClientTest.`a profile missing its id names the field at the root of the athlete endpoint`
        let error = decode_str::<AthleteLike>(r#"{"sport_settings":[]}"#).unwrap_err();
        assert_eq!(ParseFailure::Path("$.id".to_string()), error);
    }

    #[test]
    fn a_mistyped_value_that_reads_like_a_path_is_not_reflected() {
        // IntervalsClientTest.`a mistyped value that itself reads like a path is not reflected into the message`:
        // the tracker never reads a message, so a quoted "at path: $…" value cannot leak.
        let body = r#"[{"id":"a1","distance":"at path: $SECRET-BODY-VALUE-123"}]"#;
        let error = decode_str::<Vec<ActivityLike>>(body).unwrap_err();
        assert_eq!(ParseFailure::Path("$[0].distance".to_string()), error);
    }

    // The test asserts on the decode failure, never on a decoded value, so the fields are
    // written but never read — exactly what the Kotlin test's payload requires.
    #[derive(Deserialize, Debug)]
    #[allow(dead_code)]
    struct ActivityLike {
        id: String,
        distance: Option<f64>,
    }

    #[test]
    fn a_non_object_root_is_an_illegal_argument_with_no_path() {
        // IntervalsClientTest.`a body that is not the expected JSON shape names the failure type when no path is reported`
        let error = decode_str::<AthleteLike>(r#"[{"id":"x"}]"#).unwrap_err();
        assert_eq!(ParseFailure::NoPath("IllegalArgumentException"), error);
    }

    #[test]
    fn malformed_json_is_a_json_decoding_exception_with_no_path() {
        // The truncated-athlete-payload case: a parse failure names no path.
        let error = decode_str::<AthleteLike>(r#"{"id":"x","name":"""#).unwrap_err();
        assert_eq!(ParseFailure::NoPath("JsonDecodingException"), error);
    }
}
