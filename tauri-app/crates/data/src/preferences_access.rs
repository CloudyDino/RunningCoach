//! Asynchronous access to one account's preferences (`PreferencesAccess.kt`).
//!
//! Kotlin's `PreferencesAccess` and `ScopedPreferencesAccess` interfaces, the `loadScoped` /
//! `updateScoped` extension functions that dispatch on them, the `PreferenceResources` object and
//! the `PreferencesAccessException` class. Deviations, recorded in `docs/DECISIONS.md`:
//!
//! - Kotlin's `suspend fun`s that may throw map to `Result`s whose error is
//!   [`PreferencesAccessException`]; Rust's async has no exceptions.
//! - Kotlin's `ScopedPreferencesAccess` marker and the extension functions' runtime `is` dispatch
//!   collapse into the [`PreferencesAccess::load_scoped`] / [`PreferencesAccess::update_scoped`]
//!   methods. Since slice 11 K4 (C13) those methods are **required** and take a typed
//!   [`ResourceSet`]: the unscoped fallback default is gone, so a scoped call always reaches a
//!   scoped implementation and can never silently become a whole-state read or write.
//!
//! The Kotlin file has no dedicated tests of its own; its behaviour is exercised by app-layer tests
//! (`SharedDetailsBaselineTest`, deferred) that use these as fakes. The tests below pin the seam's
//! shape — the same one those fakes use — so the deferred batch can rely on it.

use std::future::Future;

use crate::preference_records::AppPreferences;
use crate::reservation::{Resource, ResourceSet};

/// Asynchronous access to one account's preferences; updates must not overwrite a concurrent change.
pub trait PreferencesAccess {
    /// Reads the account's preferences.
    fn load<'a>(
        &'a self,
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a;

    /// Reads the account's preferences, applies `transform` and writes the result, without
    /// overwriting a concurrent change.
    fn update<'a>(
        &'a self,
        transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a;

    /// Kotlin's `PreferencesAccess.loadScoped` extension: reads only the named safety partitions
    /// and remote resources; callers must not use other partitions. Required since K4 — there is no
    /// unscoped fallback, so every implementation reads the typed [`ResourceSet`] it is given.
    fn load_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a;

    /// Kotlin's `PreferencesAccess.updateScoped` extension: updates only the named partitions,
    /// after checking their overlapping reservations. Required since K4 — there is no unscoped
    /// fallback, so every implementation writes the typed [`ResourceSet`] it is given.
    fn update_scoped<'a>(
        &'a self,
        resources: &'a ResourceSet,
        transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a;
}

/// The resources [`PreferencesAccess::load_scoped`] / [`PreferencesAccess::update_scoped`] name
/// (Kotlin's `PreferenceResources` object), now typed [`Resource`]s rather than name strings.
pub struct PreferenceResources;

impl PreferenceResources {
    /// The named athlete's safety partitions and remote resources.
    pub fn athlete(id: &str) -> Resource {
        require_not_blank(id);
        Resource::AthletePrefs {
            athlete: id.to_string(),
        }
    }

    /// The named plan's safety partitions and remote resources.
    pub fn plan(id: &str) -> Resource {
        require_not_blank(id);
        Resource::PlanPrefs {
            plan: id.to_string(),
        }
    }

    /// The app's display preferences.
    pub const DISPLAY: Resource = Resource::DisplayPrefs;
}

/// Kotlin's `require(id.isNotBlank())`: a blank id is a programmer error, so it panics where
/// `require` threw `IllegalArgumentException`.
fn require_not_blank(id: &str) {
    assert!(
        !id.trim().is_empty(),
        "requirement failed: the resource id must not be blank"
    );
}

/// Safety history is unavailable or changed concurrently; the operation must be reviewed again.
///
/// Kotlin's class extends `Exception(message, cause)`; the Rust mirror carries the message and the
/// `missing` flag as fields and the cause as [`std::error::Error::source`], as
/// [`IntervalsApiException`](crate::intervals_api_exception::IntervalsApiException) does.
#[derive(Debug)]
pub struct PreferencesAccessException {
    pub message: String,
    /// Kotlin's `missing`: the safety history is unavailable, as opposed to changed concurrently.
    pub missing: bool,
    /// Kotlin's `Throwable.cause`: the failure this wraps, or `None` when there is none.
    pub cause: Option<crate::maybe_send::DynError>,
}

impl PreferencesAccessException {
    /// Kotlin's constructor; `cause` defaults to `null` and `missing` to `false`, which Rust
    /// spells as explicit arguments.
    pub fn new(message: String, cause: Option<crate::maybe_send::DynError>, missing: bool) -> Self {
        Self {
            message,
            cause,
            missing,
        }
    }

    /// Kotlin's convenience constructor without a cause.
    pub fn without_cause(message: &str, missing: bool) -> Self {
        Self::new(message.to_string(), None, missing)
    }
}

impl std::fmt::Display for PreferencesAccessException {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for PreferencesAccessException {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        self.cause
            .as_deref()
            .map(|cause| cause as &(dyn std::error::Error + 'static))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::task::{Context, Poll, Waker};

    /// Drives a future that never suspends, as the fakes' do.
    fn block_on<F: Future>(fut: F) -> F::Output {
        let cx = &mut Context::from_waker(Waker::noop());
        let mut fut = std::pin::pin!(fut);
        match fut.as_mut().poll(cx) {
            Poll::Ready(value) => value,
            Poll::Pending => panic!("the fake suspends, which it must not"),
        }
    }

    /// A scoped-only implementation: reads and writes only the named typed partitions, and refuses
    /// the unscoped calls outright — there is no fallback to them.
    struct ScopedAccess;

    impl PreferencesAccess for ScopedAccess {
        fn load<'a>(
            &'a self,
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(Err(PreferencesAccessException::without_cause(
                "unscoped read",
                false,
            )))
        }

        fn update<'a>(
            &'a self,
            _transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(Err(PreferencesAccessException::without_cause(
                "read only",
                false,
            )))
        }

        fn load_scoped<'a>(
            &'a self,
            resources: &'a ResourceSet,
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(Ok(AppPreferences {
                owner_athlete_id: Some(resources.len().to_string()),
                ..Default::default()
            }))
        }

        fn update_scoped<'a>(
            &'a self,
            resources: &'a ResourceSet,
            _transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(Ok(AppPreferences {
                owner_athlete_id: Some(resources.len().to_string()),
                ..Default::default()
            }))
        }
    }

    /// The resources are the typed scoped partitions the Kotlin object names.
    #[test]
    fn resource_names_are_the_scoped_partitions() {
        assert_eq!(
            PreferenceResources::athlete("i900002"),
            Resource::AthletePrefs {
                athlete: "i900002".to_string()
            }
        );
        assert_eq!(
            PreferenceResources::plan("720"),
            Resource::PlanPrefs {
                plan: "720".to_string()
            }
        );
        assert_eq!(PreferenceResources::DISPLAY, Resource::DisplayPrefs);
    }

    /// Kotlin's `require(id.isNotBlank())`: a blank id is a programmer error.
    #[test]
    #[should_panic]
    fn a_blank_athlete_id_is_rejected() {
        let _ = PreferenceResources::athlete("   ");
    }

    /// Kotlin's `require(id.isNotBlank())`: a blank id is a programmer error.
    #[test]
    #[should_panic]
    fn a_blank_plan_id_is_rejected() {
        let _ = PreferenceResources::plan("");
    }

    /// The exception carries its message, `missing` flag and cause, as Kotlin's class does.
    #[test]
    fn the_exception_carries_its_message_missing_flag_and_cause() {
        let cause = std::io::Error::other("disk gone");
        let error =
            PreferencesAccessException::new("gone".to_string(), Some(Box::new(cause)), true);
        assert_eq!("gone", error.message);
        assert!(error.missing);
        assert_eq!("gone", error.to_string());
        assert!(std::error::Error::source(&error).is_some());
        let plain = PreferencesAccessException::without_cause("read only", false);
        assert!(!plain.missing);
        assert!(std::error::Error::source(&plain).is_none());
    }

    /// The seam is scoped-only: `load_scoped` / `update_scoped` are required and typed, and a
    /// scoped-only implementation has **no unscoped fallback** — the unscoped calls refuse rather
    /// than being silently reached by a scoped call, which is the guarantee K4 (C13) adds.
    #[test]
    fn the_seam_is_scoped_only_with_no_unscoped_fallback() {
        let scoped = ScopedAccess;
        let resources = ResourceSet::new([
            PreferenceResources::athlete("i900002"),
            PreferenceResources::plan("42"),
        ]);
        // The scoped calls reach the typed set, which the fake echoes by size.
        assert_eq!(
            Some("2".to_string()),
            block_on(scoped.load_scoped(&resources))
                .expect("the scoped read")
                .owner_athlete_id
        );
        assert_eq!(
            Some("2".to_string()),
            block_on(scoped.update_scoped(&resources, &|prefs| AppPreferences {
                owner_athlete_id: Some("changed".into()),
                ..prefs
            }))
            .expect("the scoped update")
            .owner_athlete_id
        );
        // The unscoped calls refuse: a scoped call can never fall back to them.
        assert!(block_on(scoped.load()).is_err());
        assert!(
            block_on(scoped.update(&|prefs| prefs)).is_err(),
            "the read-only update refuses"
        );
    }
}
