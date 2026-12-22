//! Asynchronous access to one account's preferences (`PreferencesAccess.kt`).
//!
//! Kotlin's `PreferencesAccess` and `ScopedPreferencesAccess` interfaces, the `loadScoped` /
//! `updateScoped` extension functions that dispatch on them, the `PreferenceResources` object and
//! the `PreferencesAccessException` class. Two deviations, both recorded in `docs/DECISIONS.md`:
//!
//! - Kotlin's `suspend fun`s that may throw map to `Result`s whose error is
//!   [`PreferencesAccessException`]; Rust's async has no exceptions.
//! - Kotlin's `ScopedPreferencesAccess` marker and the extension functions' runtime `is` dispatch
//!   collapse into the default [`PreferencesAccess::load_scoped`] /
//!   [`PreferencesAccess::update_scoped`] methods: a scoped implementation overrides them and reads
//!   or writes only the named partitions, and any other implementation falls back to
//!   [`load`](PreferencesAccess::load) / [`update`](PreferencesAccess::update), exactly as the
//!   extension functions did. Rust has no runtime `is` dispatch for trait objects, and a
//!   sub-trait re-declaring the scoped methods would make every call ambiguous.
//!
//! The Kotlin file has no dedicated tests of its own; its behaviour is exercised by app-layer tests
//! (`SharedDetailsBaselineTest`, deferred) that use these as fakes. The tests below pin the seam's
//! shape — the same one those fakes use — so the deferred batch can rely on it.

use std::collections::BTreeSet;
use std::future::Future;

use crate::preference_records::AppPreferences;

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
    /// and remote resources; callers must not use other partitions. A scoped implementation
    /// overrides this; any other falls back to [`load`](Self::load), as the extension function's
    /// `is` dispatch did.
    fn load_scoped<'a>(
        &'a self,
        _resources: &'a BTreeSet<String>,
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        self.load()
    }

    /// Kotlin's `PreferencesAccess.updateScoped` extension: updates only the named partitions,
    /// after checking their overlapping reservations. A scoped implementation overrides this; any
    /// other falls back to [`update`](Self::update).
    fn update_scoped<'a>(
        &'a self,
        _resources: &'a BTreeSet<String>,
        transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
    ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
        self.update(transform)
    }
}

/// The resource names [`PreferencesAccess::load_scoped`] / [`PreferencesAccess::update_scoped`]
/// name (Kotlin's `PreferenceResources` object).
pub struct PreferenceResources;

impl PreferenceResources {
    /// The named athlete's safety partitions and remote resources.
    pub fn athlete(id: &str) -> String {
        require_not_blank(id);
        format!("preferences:athlete:{id}")
    }

    /// The named plan's safety partitions and remote resources.
    pub fn plan(id: &str) -> String {
        require_not_blank(id);
        format!("preferences:plan:{id}")
    }

    /// The app's display preferences.
    pub const DISPLAY: &'static str = "preferences:display";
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

    /// An in-memory [`PreferencesAccess`], as the store is on desktop and the fakes are in the
    /// deferred app-layer tests.
    struct InMemoryAccess {
        stored: std::sync::Mutex<AppPreferences>,
    }

    impl PreferencesAccess for InMemoryAccess {
        fn load<'a>(
            &'a self,
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(
                self.stored
                    .lock()
                    .map(|stored| stored.clone())
                    .map_err(|_| PreferencesAccessException::without_cause("locked", false)),
            )
        }

        fn update<'a>(
            &'a self,
            transform: &'a (dyn Fn(AppPreferences) -> AppPreferences + 'a),
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(
                self.stored
                    .lock()
                    .map(|mut stored| {
                        let updated = transform(stored.clone());
                        *stored = updated.clone();
                        updated
                    })
                    .map_err(|_| PreferencesAccessException::without_cause("locked", false)),
            )
        }
    }

    /// A scoped implementation: reads and writes only the named partitions, and refuses the rest.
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
            resources: &'a BTreeSet<String>,
        ) -> impl Future<Output = Result<AppPreferences, PreferencesAccessException>> + 'a {
            std::future::ready(Ok(AppPreferences {
                owner_athlete_id: Some(resources.len().to_string()),
                ..Default::default()
            }))
        }
    }

    /// The resource names are the scoped partitions the Kotlin object builds.
    #[test]
    fn resource_names_are_the_scoped_partitions() {
        assert_eq!(
            PreferenceResources::athlete("i900002"),
            "preferences:athlete:i900002"
        );
        assert_eq!(PreferenceResources::plan("720"), "preferences:plan:720");
        assert_eq!(PreferenceResources::DISPLAY, "preferences:display");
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

    /// The seam: a non-scoped implementation's `load_scoped` / `update_scoped` fall back to
    /// `load` / `update`, and a scoped implementation's overrides are used — exactly the
    /// extension functions' `is` dispatch.
    #[test]
    fn the_seam_falls_back_when_not_scoped_and_scopes_when_overridden() {
        let stored = AppPreferences {
            owner_athlete_id: Some("owner".into()),
            ..Default::default()
        };
        let access = InMemoryAccess {
            stored: std::sync::Mutex::new(stored.clone()),
        };
        let resources: BTreeSet<String> = BTreeSet::from([PreferenceResources::plan("42")]);
        assert_eq!(stored, block_on(access.load()).expect("the store reads"));
        let updated = block_on(access.update(&|prefs| AppPreferences {
            owner_athlete_id: Some("changed".into()),
            ..prefs
        }))
        .expect("the store writes");
        assert_eq!(Some("changed".to_string()), updated.owner_athlete_id);
        // Not scoped: the scoped calls fall back to the plain ones.
        assert_eq!(
            updated,
            block_on(access.load_scoped(&resources)).expect("the fallback reads")
        );

        // Scoped: the overrides are used, and the plain calls refuse.
        let scoped = ScopedAccess;
        assert_eq!(
            Some("1".to_string()),
            block_on(scoped.load_scoped(&resources))
                .expect("the scoped read")
                .owner_athlete_id
        );
        assert!(block_on(scoped.load()).is_err());
        assert!(
            block_on(scoped.update(&|prefs| prefs)).is_err(),
            "the read-only update refuses"
        );
    }
}
