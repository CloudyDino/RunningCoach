//! The versioned desktop preference file (`Preferences.kt`).
//!
//! The desktop path is a single `state.json` below Tauri's bundle-identifier-specific
//! `app_config_dir()`. Every access is serialized first in this process and then with an adjacent
//! advisory lock, so a read/modify/write cannot race another `PreferencesStore` or process. The
//! target is written through a private same-directory temporary file and atomically replaced.

use std::fs::{self, File, OpenOptions};
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

use fs2::FileExt;

use crate::preference_records::AppPreferences;
use crate::reservation::{Resource, ResourceSet};
use crate::stored_state::{Migration, StoreError, StoredState, CURRENT_SCHEMA, MIGRATIONS};

/// The desktop state file name. Tauri selects the bundle-identifier-owned parent directory.
pub const STATE_FILE_NAME: &str = "state.json";

/// A typed failure from native state I/O or the versioned state codec.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PreferencesStoreError {
    /// The file was written by a newer RunningCoach build.
    NewerSchema { found: u32, supported: u32 },
    /// The file is malformed, has an unknown envelope field, or fails semantic validation.
    Corrupt(String),
    /// The in-memory state cannot be encoded as stored JSON.
    Encode(String),
    /// State could not be migrated, read, locked, or durably replaced.
    Io {
        operation: &'static str,
        kind: ErrorKind,
    },
}

impl std::fmt::Display for PreferencesStoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NewerSchema { .. } => {
                f.write_str("This state was made by a newer RunningCoach; it was not changed")
            }
            Self::Corrupt(message) => write!(f, "The RunningCoach state is unreadable: {message}"),
            Self::Encode(message) => {
                write!(f, "The RunningCoach state could not be encoded: {message}")
            }
            Self::Io { operation, .. } => {
                write!(f, "Could not {operation} the RunningCoach state")
            }
        }
    }
}

impl std::error::Error for PreferencesStoreError {}

impl From<StoreError> for PreferencesStoreError {
    fn from(error: StoreError) -> Self {
        match error {
            StoreError::NewerSchema { found, supported } => Self::NewerSchema { found, supported },
            StoreError::Corrupt(message) => Self::Corrupt(message),
            StoreError::Encode(message) => Self::Encode(message),
        }
    }
}

/// One native preference store, with a process mutex and an inter-process lock file.
pub struct PreferencesStore {
    file: PathBuf,
    migrations: &'static [Migration],
    same_store: Mutex<()>,
}

impl PreferencesStore {
    /// Resolve the state file beneath Tauri's `app.path().app_config_dir()`.
    pub fn from_app_config_dir(config_dir: impl Into<PathBuf>) -> Self {
        Self::new(config_dir.into().join(STATE_FILE_NAME))
    }

    /// Construct a store at an already-resolved state path.
    pub fn new(file: impl Into<PathBuf>) -> Self {
        Self::with_migrations(file, MIGRATIONS)
    }

    /// Construct a store with an explicit migration table. Production uses [`MIGRATIONS`].
    pub fn with_migrations(file: impl Into<PathBuf>, migrations: &'static [Migration]) -> Self {
        Self {
            file: file.into(),
            migrations,
            same_store: Mutex::new(()),
        }
    }

    /// The resolved `state.json` path.
    pub fn path(&self) -> &Path {
        &self.file
    }

    /// Read the whole startup snapshot. A missing file yields defaults and is not created.
    pub fn load_startup(&self) -> Result<AppPreferences, PreferencesStoreError> {
        self.exclusive(|this| Ok(this.load_locked()?.0))
    }

    /// Read only the typed preference partitions named by `resources`.
    pub fn load_scoped(
        &self,
        resources: &ResourceSet,
    ) -> Result<AppPreferences, PreferencesStoreError> {
        self.exclusive(|this| {
            let state = this.load_locked()?.0;
            Ok(project_scoped(&state, resources))
        })
    }

    /// Apply a transform to a scoped projection, then merge only those partitions into the latest
    /// disk state while the process and file locks are both held.
    pub fn update_scoped(
        &self,
        resources: &ResourceSet,
        transform: impl FnOnce(AppPreferences) -> AppPreferences,
    ) -> Result<AppPreferences, PreferencesStoreError> {
        self.exclusive(|this| {
            let current = this.load_locked()?.0;
            let changed = transform(project_scoped(&current, resources));
            let merged = merge_scoped(current, changed, resources);
            validate_owner_bound(&merged)?;
            this.save_locked(&StoredState::new(merged.clone()))?;
            Ok(project_scoped(&merged, resources))
        })
    }

    /// Read only the account/credential metadata partition. It never returns a secret.
    pub fn load_account(&self) -> Result<AppPreferences, PreferencesStoreError> {
        self.exclusive(|this| Ok(project_account(&this.load_locked()?.0)))
    }

    /// Update only account/credential metadata. Transform output cannot alter safety history,
    /// display preferences, or insert a secret field into the typed record.
    pub fn update_account(
        &self,
        transform: impl FnOnce(AppPreferences) -> AppPreferences,
    ) -> Result<AppPreferences, PreferencesStoreError> {
        self.exclusive(|this| {
            let current = this.load_locked()?.0;
            let account = transform(project_account(&current));
            let merged = merge_account(current, account);
            validate_owner_bound(&merged)?;
            this.save_locked(&StoredState::new(merged.clone()))?;
            Ok(project_account(&merged))
        })
    }

    /// Replace every stored partition with the fresh v1 defaults. This is the explicit clear-local-
    /// data operation, not an account-only update.
    pub fn clear_all(&self) -> Result<(), PreferencesStoreError> {
        self.exclusive(|this| this.save_locked(&StoredState::new(AppPreferences::default())))
    }

    fn serialised(&self) -> MutexGuard<'_, ()> {
        self.same_store
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn exclusive<T>(
        &self,
        operation: impl FnOnce(&Self) -> Result<T, PreferencesStoreError>,
    ) -> Result<T, PreferencesStoreError> {
        let _same_store = self.serialised();
        let directory = self
            .file
            .parent()
            .filter(|path| !path.as_os_str().is_empty())
            .ok_or(PreferencesStoreError::Io {
                operation: "locate",
                kind: ErrorKind::InvalidInput,
            })?;
        fs::create_dir_all(directory).map_err(|error| io_error("prepare", error.kind()))?;

        let lock_path = self.file.with_extension("json.lock");
        let lock = private_file(&lock_path).map_err(|error| io_error("lock", error.kind()))?;
        lock.lock_exclusive()
            .map_err(|error| io_error("lock", error.kind()))?;
        let result = operation(self);
        let unlock = lock.unlock();
        match (result, unlock) {
            (Err(error), _) => Err(error),
            (Ok(_), Err(error)) => Err(io_error("unlock", error.kind())),
            (Ok(value), Ok(())) => Ok(value),
        }
    }

    /// Read and decode while the process/file locks are held. A migrated state is rewritten before
    /// it becomes visible to the caller.
    fn load_locked(&self) -> Result<(AppPreferences, bool), PreferencesStoreError> {
        let text = match fs::read_to_string(&self.file) {
            Ok(text) => text,
            Err(error) if error.kind() == ErrorKind::NotFound => {
                return Ok((AppPreferences::default(), false));
            }
            Err(error) => return Err(io_error("read", error.kind())),
        };
        let tree: serde_json::Value = serde_json::from_str(&text)
            .map_err(|error| PreferencesStoreError::Corrupt(error.to_string()))?;
        let found = tree
            .get("schemaVersion")
            .and_then(serde_json::Value::as_u64)
            .and_then(|version| u32::try_from(version).ok());
        let state = StoredState::load_with(&text, self.migrations)?;
        validate_owner_bound(&state.state)?;
        let migrated = found.is_some_and(|version| version < CURRENT_SCHEMA);
        if migrated {
            self.save_locked(&state)?;
        }
        Ok((state.state, migrated))
    }

    fn save_locked(
        &self,
        state: &StoredState<AppPreferences>,
    ) -> Result<(), PreferencesStoreError> {
        let text = state.encode(true)?;
        let directory = self.file.parent().ok_or(PreferencesStoreError::Io {
            operation: "locate",
            kind: ErrorKind::InvalidInput,
        })?;
        let mut temporary = tempfile::Builder::new()
            .prefix(".state.json.")
            .suffix(".tmp")
            .tempfile_in(directory)
            .map_err(|error| io_error("prepare", error.kind()))?;
        temporary
            .write_all(text.as_bytes())
            .map_err(|error| io_error("write", error.kind()))?;
        temporary
            .flush()
            .map_err(|error| io_error("write", error.kind()))?;
        temporary
            .as_file()
            .sync_all()
            .map_err(|error| io_error("sync", error.kind()))?;
        temporary
            .persist(&self.file)
            .map_err(|error| io_error("replace", error.error.kind()))?;
        sync_directory(directory).map_err(|error| io_error("sync directory", error.kind()))
    }
}

fn private_file(path: &Path) -> std::io::Result<File> {
    let mut options = OpenOptions::new();
    options.read(true).write(true).create(true).truncate(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}

#[cfg(unix)]
fn sync_directory(path: &Path) -> std::io::Result<()> {
    File::open(path)?.sync_all()
}

#[cfg(not(unix))]
fn sync_directory(_path: &Path) -> std::io::Result<()> {
    Ok(())
}

fn io_error(operation: &'static str, kind: ErrorKind) -> PreferencesStoreError {
    PreferencesStoreError::Io { operation, kind }
}

fn validate_owner_bound(preferences: &AppPreferences) -> Result<(), PreferencesStoreError> {
    if let Some(owner) = preferences.owner_athlete_id.as_deref() {
        StoredState::new(preferences.clone()).validate(owner)?;
    }
    Ok(())
}

fn project_account(preferences: &AppPreferences) -> AppPreferences {
    AppPreferences {
        owner_athlete_id: preferences.owner_athlete_id.clone(),
        coached_athlete_ids: preferences.coached_athlete_ids.clone(),
        athlete_names: preferences.athlete_names.clone(),
        oauth_sign_in: preferences.oauth_sign_in,
        ..AppPreferences::default()
    }
}

fn merge_account(mut preferences: AppPreferences, account: AppPreferences) -> AppPreferences {
    preferences.owner_athlete_id = account.owner_athlete_id;
    preferences.coached_athlete_ids = account.coached_athlete_ids;
    preferences.athlete_names = account.athlete_names;
    preferences.oauth_sign_in = account.oauth_sign_in;
    preferences
}

fn project_scoped(preferences: &AppPreferences, resources: &ResourceSet) -> AppPreferences {
    let mut scoped = AppPreferences::default();
    for resource in resources.iter() {
        match resource {
            Resource::AthletePrefs { athlete } => {
                if let Some(settings) = preferences.athletes.get(athlete) {
                    scoped.athletes.insert(athlete.clone(), settings.clone());
                }
            }
            Resource::PlanPrefs { plan } => {
                if let Some(record) = preferences.plans.get(plan) {
                    scoped.plans.insert(plan.clone(), record.clone());
                }
            }
            Resource::DisplayPrefs => scoped.display = preferences.display.clone(),
            _ => {}
        }
    }
    scoped
}

fn merge_scoped(
    mut preferences: AppPreferences,
    scoped: AppPreferences,
    resources: &ResourceSet,
) -> AppPreferences {
    for resource in resources.iter() {
        match resource {
            Resource::AthletePrefs { athlete } => {
                if let Some(settings) = scoped.athletes.get(athlete) {
                    preferences
                        .athletes
                        .insert(athlete.clone(), settings.clone());
                } else {
                    preferences.athletes.shift_remove(athlete);
                }
            }
            Resource::PlanPrefs { plan } => {
                if let Some(record) = scoped.plans.get(plan) {
                    preferences.plans.insert(plan.clone(), record.clone());
                } else {
                    preferences.plans.shift_remove(plan);
                }
            }
            Resource::DisplayPrefs => preferences.display = scoped.display.clone(),
            _ => {}
        }
    }
    preferences
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::preference_records::{AthleteSettings, DisplayPrefs};
    use serde_json::json;
    use std::process::Command;
    use std::thread;
    use std::time::{Duration, Instant};

    fn state(owner: &str) -> AppPreferences {
        AppPreferences {
            owner_athlete_id: Some(owner.to_string()),
            coached_athlete_ids: vec!["i100002".to_string()],
            athlete_names: indexmap::indexmap! {
                "i100002".to_string() => "Example Runner".to_string()
            },
            ..Default::default()
        }
    }

    fn seed(store: &PreferencesStore, preferences: AppPreferences) {
        store
            .exclusive(|this| this.save_locked(&StoredState::new(preferences)))
            .expect("seed state");
    }

    #[test]
    fn missing_state_loads_defaults_beneath_the_resolved_config_dir() {
        let directory = tempfile::tempdir().expect("test directory");
        let store = PreferencesStore::from_app_config_dir(directory.path());

        assert_eq!(store.path(), directory.path().join(STATE_FILE_NAME));
        assert_eq!(
            store.load_startup().expect("defaults"),
            AppPreferences::default()
        );
        assert!(!store.path().exists());
        assert!(directory.path().join("state.json.lock").exists());
    }

    #[test]
    fn account_updates_preserve_history_and_never_accept_other_partitions() {
        let directory = tempfile::tempdir().expect("test directory");
        let store = PreferencesStore::new(directory.path().join(STATE_FILE_NAME));
        seed(
            &store,
            AppPreferences {
                athletes: indexmap::indexmap! {
                    "i100002".to_string() => AthleteSettings {
                        hard_effort_activity_ids: indexmap::IndexSet::from(["a1".to_string()]),
                        ..Default::default()
                    }
                },
                display: DisplayPrefs {
                    units: Some("MILES".to_string()),
                    theme: "DARK".to_string(),
                    form_display: "FOLLOW_INTERVALS".to_string(),
                },
                ..state("i100001")
            },
        );

        let account = store
            .update_account(|mut account| {
                account.coached_athlete_ids.push("i100003".to_string());
                account.display.theme = "LIGHT".to_string();
                account
                    .athletes
                    .insert("i100002".to_string(), AthleteSettings::default());
                account
            })
            .expect("account update");

        assert_eq!(account.coached_athlete_ids, ["i100002", "i100003"]);
        let whole = store.load_startup().expect("startup state");
        assert_eq!(whole.display.theme, "DARK");
        assert_eq!(
            whole
                .athletes
                .get("i100002")
                .expect("history")
                .hard_effort_activity_ids
                .iter()
                .next()
                .expect("activity"),
            "a1"
        );
        let text = fs::read_to_string(store.path()).expect("saved bytes");
        assert!(!text.contains("synthetic-secret"));
        assert!(text.contains("\"schemaVersion\": 2"));
    }

    #[test]
    fn clear_all_replaces_every_partition_with_fresh_defaults() {
        let directory = tempfile::tempdir().expect("test directory");
        let store = PreferencesStore::new(directory.path().join(STATE_FILE_NAME));
        seed(
            &store,
            AppPreferences {
                athletes: indexmap::indexmap! {
                    "i100002".to_string() => AthleteSettings::default()
                },
                display: DisplayPrefs {
                    units: Some("MILES".to_string()),
                    theme: "DARK".to_string(),
                    form_display: "PERCENT_OF_FITNESS".to_string(),
                },
                ..state("i100001")
            },
        );

        store.clear_all().expect("clear all partitions");

        assert_eq!(AppPreferences::default(), store.load_startup().unwrap());
        assert!(store.path().exists());
    }

    #[test]
    fn scoped_updates_change_only_named_typed_partitions() {
        let directory = tempfile::tempdir().expect("test directory");
        let store = PreferencesStore::new(directory.path().join(STATE_FILE_NAME));
        seed(
            &store,
            AppPreferences {
                athletes: indexmap::indexmap! {
                    "i100002".to_string() => AthleteSettings::default(),
                    "i100003".to_string() => AthleteSettings::default(),
                },
                display: DisplayPrefs {
                    units: Some("MILES".to_string()),
                    ..Default::default()
                },
                ..state("i100001")
            },
        );
        let resources = ResourceSet::new([
            Resource::AthletePrefs {
                athlete: "i100002".to_string(),
            },
            Resource::DisplayPrefs,
        ]);

        let scoped = store
            .update_scoped(&resources, |mut scoped| {
                scoped.display.theme = "LIGHT".to_string();
                scoped.athletes.insert(
                    "i100002".to_string(),
                    AthleteSettings {
                        hard_effort_activity_ids: indexmap::IndexSet::from(["a7".to_string()]),
                        ..Default::default()
                    },
                );
                scoped
                    .athletes
                    .insert("i100003".to_string(), AthleteSettings::default());
                scoped
            })
            .expect("scoped update");

        assert!(scoped.athletes.contains_key("i100002"));
        assert!(!scoped.athletes.contains_key("i100003"));
        assert_eq!(scoped.display.theme, "LIGHT");
        let whole = store.load_startup().expect("whole startup state");
        assert!(whole.athletes.contains_key("i100003"));
        assert_eq!(whole.display.theme, "LIGHT");
        assert!(whole.owner_athlete_id.is_some());
    }

    #[test]
    fn corrupt_and_newer_states_are_typed_and_left_untouched() {
        for (name, text, newer) in [
            (
                "corrupt",
                r#"{"schemaVersion":1,"state":{"athletes":{"broken":42}}}"#,
                false,
            ),
            ("newer", r#"{"schemaVersion":99,"state":{}}"#, true),
            (
                "unknown-envelope",
                r#"{"schemaVersion":1,"state":{},"future":true}"#,
                false,
            ),
        ] {
            let directory = tempfile::tempdir().expect("test directory");
            let file = directory.path().join(STATE_FILE_NAME);
            fs::write(&file, text).expect("fixture");
            let error = PreferencesStore::new(&file).load_startup().expect_err(name);
            if newer {
                assert!(matches!(
                    error,
                    PreferencesStoreError::NewerSchema {
                        found: 99,
                        supported: CURRENT_SCHEMA
                    }
                ));
            } else {
                assert!(matches!(error, PreferencesStoreError::Corrupt(_)));
            }
            assert_eq!(fs::read_to_string(file).expect("unchanged"), text);
        }
    }

    fn migrate_v0(mut value: serde_json::Value) -> Result<serde_json::Value, StoreError> {
        value["schemaVersion"] = json!(1);
        value["state"]["oauthSignIn"] = json!(true);
        Ok(value)
    }

    fn migrate_v1(mut value: serde_json::Value) -> Result<serde_json::Value, StoreError> {
        value["schemaVersion"] = json!(CURRENT_SCHEMA);
        Ok(value)
    }

    const TEST_MIGRATIONS: &[Migration] = &[migrate_v0, migrate_v1];

    #[test]
    fn an_older_state_runs_migrations_and_is_rewritten_durably() {
        let directory = tempfile::tempdir().expect("test directory");
        let file = directory.path().join(STATE_FILE_NAME);
        fs::write(
            &file,
            r#"{"schemaVersion":0,"state":{"oauthSignIn":false}}"#,
        )
        .expect("old state");
        let store = PreferencesStore::with_migrations(&file, TEST_MIGRATIONS);

        assert!(store.load_startup().expect("migrated").oauth_sign_in);
        let text = fs::read_to_string(file).expect("rewritten");
        let decoded =
            serde_json::from_str::<StoredState<AppPreferences>>(&text).expect("current envelope");
        assert_eq!(decoded.schema_version, CURRENT_SCHEMA);
        assert!(decoded.state.oauth_sign_in);
        assert_eq!(
            fs::read_dir(directory.path())
                .expect("directory")
                .filter(|entry| entry
                    .as_ref()
                    .expect("entry")
                    .file_name()
                    .to_string_lossy()
                    .ends_with(".tmp"))
                .count(),
            0
        );
    }

    #[test]
    fn separate_store_instances_serialize_read_modify_write_updates() {
        let directory = tempfile::tempdir().expect("test directory");
        let file = directory.path().join(STATE_FILE_NAME);
        seed(&PreferencesStore::new(&file), state("i100001"));
        let one = thread::spawn({
            let file = file.clone();
            move || {
                let store = PreferencesStore::new(file);
                for index in 0..30 {
                    store
                        .update_account(|mut account| {
                            account.coached_athlete_ids.push(format!("a{index}"));
                            account
                        })
                        .expect("first writer");
                }
            }
        });
        let two = thread::spawn({
            let file = file.clone();
            move || {
                let store = PreferencesStore::new(file);
                for index in 0..30 {
                    store
                        .update_account(|mut account| {
                            account.coached_athlete_ids.push(format!("b{index}"));
                            account
                        })
                        .expect("second writer");
                }
            }
        });
        one.join().expect("first thread");
        two.join().expect("second thread");

        let saved = PreferencesStore::new(file)
            .load_account()
            .expect("serialized account");
        assert_eq!(saved.coached_athlete_ids.len(), 61);
    }

    #[test]
    #[ignore]
    fn cross_process_writer_child() {
        let Some(directory) = std::env::var_os("RC_F2_PROCESS_STATE") else {
            return;
        };
        let directory = PathBuf::from(directory);
        fs::write(directory.join("child-ready"), "ready").expect("ready marker");
        let deadline = Instant::now() + Duration::from_secs(10);
        while !directory.join("start").exists() {
            assert!(Instant::now() < deadline, "parent did not start child");
            thread::yield_now();
        }
        let store = PreferencesStore::from_app_config_dir(&directory);
        for index in 0..30 {
            store
                .update_account(|mut account| {
                    account.coached_athlete_ids.push(format!("child{index}"));
                    account
                })
                .expect("child writer");
        }
    }

    #[test]
    fn advisory_lock_serializes_independent_processes() {
        let directory = tempfile::tempdir().expect("test directory");
        seed(
            &PreferencesStore::from_app_config_dir(directory.path()),
            state("i100001"),
        );
        let module = module_path!();
        let module = module.strip_prefix("runningcoach_data::").unwrap_or(module);
        let test_name = format!("{module}::cross_process_writer_child");
        let mut child = Command::new(std::env::current_exe().expect("test executable"))
            .args(["--ignored", "--exact", &test_name])
            .env("RC_F2_PROCESS_STATE", directory.path())
            .spawn()
            .expect("child test process");

        let deadline = Instant::now() + Duration::from_secs(10);
        while !directory.path().join("child-ready").exists() {
            assert!(Instant::now() < deadline, "child did not become ready");
            thread::yield_now();
        }
        fs::write(directory.path().join("start"), "go").expect("start marker");
        let store = PreferencesStore::from_app_config_dir(directory.path());
        for index in 0..30 {
            store
                .update_account(|mut account| {
                    account.coached_athlete_ids.push(format!("parent{index}"));
                    account
                })
                .expect("parent writer");
        }
        assert!(child.wait().expect("child result").success());

        let saved = store.load_account().expect("serialized account");
        assert_eq!(saved.coached_athlete_ids.len(), 61);
    }

    #[test]
    fn a_failed_atomic_replace_leaves_no_temporary_file() {
        let directory = tempfile::tempdir().expect("test directory");
        let file = directory.path().join(STATE_FILE_NAME);
        let store = PreferencesStore::new(&file);

        let error = store
            .exclusive(|this| {
                fs::create_dir(&file).expect("directory at target");
                this.save_locked(&StoredState::new(AppPreferences::default()))
            })
            .expect_err("replace must fail");
        assert!(matches!(
            error,
            PreferencesStoreError::Io {
                operation: "replace",
                ..
            }
        ));
        assert!(!fs::read_dir(directory.path())
            .expect("directory")
            .filter_map(Result::ok)
            .any(|entry| entry.file_name().to_string_lossy().ends_with(".tmp")));
    }
}
