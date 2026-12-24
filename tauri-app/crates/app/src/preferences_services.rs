//! Shared scoped preference reads and patches for every app service.

use std::sync::Arc;

use runningcoach_data::preference_records::AppPreferences;
use runningcoach_data::preferences_access::{
    PreferencesAccess, PreferencesAccessException, SharedPreferencesTransform,
};
use runningcoach_data::reservation::ResourceSet;

/// The failed call named by a write result when preferences fail after a remote write.
pub const PREFERENCES_CALL: &str = "preferences";

/// A scoped preference operation failed.
///
/// The access layer owns platform parsing and I/O classification. Preserving its typed error here
/// keeps store-specific messages and the missing-safety-history flag visible without retrying or
/// falling back to another store.
#[derive(Debug)]
pub struct PreferencesException {
    pub missing: bool,
    source: PreferencesAccessException,
}

impl PreferencesException {
    fn from_access(source: PreferencesAccessException) -> Self {
        Self {
            missing: source.missing,
            source,
        }
    }
}

impl std::fmt::Display for PreferencesException {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        self.source.fmt(f)
    }
}

impl std::error::Error for PreferencesException {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        Some(&self.source)
    }
}

/// One platform-backed scoped preference service.
///
/// Callers never open a desktop file or browser IndexedDB store directly. A read and a patch are
/// both bound to the same access implementation, so a screen cannot accidentally mix stores.
#[derive(Clone)]
pub struct PreferencesServices {
    preferences: Arc<dyn PreferencesAccess>,
}

impl std::fmt::Debug for PreferencesServices {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("PreferencesServices")
    }
}

impl PreferencesServices {
    pub fn new(preferences: Arc<dyn PreferencesAccess>) -> Self {
        Self { preferences }
    }

    pub fn preferences(&self) -> &dyn PreferencesAccess {
        self.preferences.as_ref()
    }

    /// Read all named partitions from one store revision.
    pub async fn read(
        &self,
        resources: &ResourceSet,
    ) -> Result<AppPreferences, PreferencesException> {
        self.preferences
            .load_scoped(resources)
            .await
            .map_err(PreferencesException::from_access)
    }

    /// Patch exactly the named partition with the store's CAS semantics.
    pub async fn patch(
        &self,
        resources: &ResourceSet,
        transform: SharedPreferencesTransform,
    ) -> Result<AppPreferences, PreferencesException> {
        self.preferences
            .update_scoped(resources, transform)
            .await
            .map_err(PreferencesException::from_access)
    }
}

#[cfg(test)]
mod tests {
    use std::future::Future;
    use std::task::{Context, Poll, Waker};

    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_data::preferences_access::PreferenceResources;

    use super::*;

    fn block_on<F: Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let mut context = Context::from_waker(Waker::noop());
        match future.as_mut().poll(&mut context) {
            Poll::Ready(output) => output,
            Poll::Pending => panic!("the preference fake must not suspend"),
        }
    }

    #[derive(Clone)]
    struct FakeAccess {
        value: AppPreferences,
        fail: Option<bool>,
    }

    impl PreferencesAccess for FakeAccess {
        fn load_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            let result = self
                .fail
                .map(|missing| {
                    Err(PreferencesAccessException::without_cause(
                        "Safety history is missing",
                        missing,
                    ))
                })
                .unwrap_or_else(|| Ok(self.value.clone()));
            Box::pin(std::future::ready(result))
        }

        fn update_scoped<'a>(
            &'a self,
            _resources: &'a ResourceSet,
            transform: SharedPreferencesTransform,
        ) -> BoxFuture<'a, Result<AppPreferences, PreferencesAccessException>> {
            Box::pin(std::future::ready(Ok(transform(self.value.clone()))))
        }
    }

    fn resources() -> ResourceSet {
        ResourceSet::new([PreferenceResources::athlete("runner")])
    }

    #[test]
    fn safety_failure_keeps_its_message_and_missing_flag() {
        let services = PreferencesServices::new(Arc::new(FakeAccess {
            value: AppPreferences::default(),
            fail: Some(true),
        }));
        let failure = block_on(services.read(&resources())).unwrap_err();
        assert_eq!("Safety history is missing", failure.to_string());
        assert!(failure.missing);
    }

    #[test]
    fn a_patch_uses_the_same_scoped_access_implementation() {
        let services = PreferencesServices::new(Arc::new(FakeAccess {
            value: AppPreferences::default(),
            fail: None,
        }));
        let changed = block_on(services.patch(
            &resources(),
            Arc::new(|mut value| {
                value.owner_athlete_id = Some("owner".to_string());
                value
            }),
        ))
        .unwrap();
        assert_eq!(changed.owner_athlete_id.as_deref(), Some("owner"));
    }

    #[test]
    fn a_programming_failure_still_panics() {
        let services = PreferencesServices::new(Arc::new(FakeAccess {
            value: AppPreferences::default(),
            fail: None,
        }));
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _ = block_on(services.patch(&resources(), Arc::new(|_| panic!("bug"))));
        }));
        assert!(result.is_err());
    }
}
