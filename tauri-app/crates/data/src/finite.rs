//! `serialize_with` helpers that refuse a non-finite `f64`, as kotlinx's encoder does (its
//! `allowSpecialFloatingPointValues` is false by default). `serde_json` would otherwise write NaN
//! and the infinities as `null`, which a required field can never read back.

use std::hash::Hash;

use indexmap::IndexMap;
use serde::{Serialize, Serializer};

fn non_finite<E: serde::ser::Error>() -> E {
    E::custom("non-finite floating-point value cannot be encoded as JSON")
}

/// One `f64` that encodes only when finite.
struct Finite(f64);

impl Serialize for Finite {
    fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        value(&self.0, serializer)
    }
}

pub(crate) fn value<S: Serializer>(value: &f64, serializer: S) -> Result<S::Ok, S::Error> {
    if value.is_finite() {
        serializer.serialize_f64(*value)
    } else {
        Err(non_finite())
    }
}

pub(crate) fn option<S: Serializer>(value: &Option<f64>, serializer: S) -> Result<S::Ok, S::Error> {
    match value {
        Some(number) => serializer.serialize_some(&Finite(*number)),
        None => serializer.serialize_none(),
    }
}

pub(crate) fn seq<S: Serializer>(values: &[f64], serializer: S) -> Result<S::Ok, S::Error> {
    serializer.collect_seq(values.iter().map(|number| Finite(*number)))
}

pub(crate) fn map<K, S>(values: &IndexMap<K, f64>, serializer: S) -> Result<S::Ok, S::Error>
where
    K: Serialize + Hash + Eq,
    S: Serializer,
{
    serializer.collect_map(values.iter().map(|(key, number)| (key, Finite(*number))))
}

pub(crate) fn option_map<K, S>(
    values: &Option<IndexMap<K, f64>>,
    serializer: S,
) -> Result<S::Ok, S::Error>
where
    K: Serialize + Hash + Eq,
    S: Serializer,
{
    struct FiniteMap<'a, K>(&'a IndexMap<K, f64>);
    impl<K: Serialize + Hash + Eq> Serialize for FiniteMap<'_, K> {
        fn serialize<S: Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
            map(self.0, serializer)
        }
    }
    match values {
        Some(values) => serializer.serialize_some(&FiniteMap(values)),
        None => serializer.serialize_none(),
    }
}
