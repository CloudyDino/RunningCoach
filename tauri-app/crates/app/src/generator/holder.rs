use std::collections::BTreeSet;
use std::sync::{Arc, Mutex, MutexGuard};

use chrono::NaiveDate;
use runningcoach_data::maybe_send::{BoxFuture, MaybeSend, MaybeSync};
use runningcoach_domain::manual_race_result::ManualRaceResult;
use runningcoach_domain::training_method::MethodId;

use crate::generator::defaults;
use crate::generator::projection;
use crate::generator::state::{
    DraftEdit, GeneratorLoadError, GeneratorState, LoadedInputs, Prefill, VolumeInput,
};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct GeneratorSelection {
    pub athlete_id: String,
    pub epoch: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LoadToken {
    selection_epoch: i64,
    load_revision: u64,
}

pub trait GeneratorReadPort: MaybeSend + MaybeSync {
    fn load<'a>(
        &'a self,
        selection: &'a GeneratorSelection,
    ) -> BoxFuture<'a, Result<LoadedInputs, GeneratorLoadError>>;
}

pub struct GeneratorHolder {
    state: Mutex<GeneratorState>,
}

impl Default for GeneratorHolder {
    fn default() -> Self {
        Self::new(0)
    }
}

impl GeneratorHolder {
    pub fn new(selection_epoch: i64) -> Self {
        let state = GeneratorState {
            selection_epoch,
            ..Default::default()
        };
        Self {
            state: Mutex::new(state),
        }
    }

    pub fn state(&self) -> GeneratorState {
        lock(&self.state).clone()
    }

    pub fn begin_load(&self, selection: &GeneratorSelection) -> LoadToken {
        let mut state = lock(&self.state);
        state.selection_epoch = selection.epoch;
        state.load_revision = state.load_revision.wrapping_add(1);
        state.loading = true;
        state.error = None;
        state.clear_derived();
        LoadToken {
            selection_epoch: selection.epoch,
            load_revision: state.load_revision,
        }
    }

    pub fn commit_loaded(
        &self,
        selection: &GeneratorSelection,
        token: LoadToken,
        loaded: LoadedInputs,
    ) -> Result<GeneratorState, GeneratorLoadError> {
        let mut state = lock(&self.state);
        if state.selection_epoch != selection.epoch
            || state.selection_epoch != token.selection_epoch
            || state.load_revision != token.load_revision
        {
            return Err(GeneratorLoadError::StaleSelection);
        }
        state.loading = false;
        state.loaded = loaded;
        let previous = std::mem::take(&mut *state);
        let loaded = previous.loaded.clone();
        let next = defaults::apply(previous, &loaded);
        *state = next;
        projection::build_preview(&mut state);
        Ok(state.clone())
    }

    pub async fn refresh(
        &self,
        selection: &GeneratorSelection,
        port: &Arc<dyn GeneratorReadPort>,
    ) -> Result<GeneratorState, GeneratorLoadError> {
        let token = self.begin_load(selection);
        let loaded = port.load(selection).await.inspect_err(|error| {
            self.fail_current(token, error.to_string());
        })?;
        self.commit_loaded(selection, token, loaded)
    }

    pub fn update_draft(
        &self,
        selection_epoch: i64,
        revision: u64,
        draft: DraftEdit,
    ) -> Result<GeneratorState, GeneratorLoadError> {
        let mut state = lock(&self.state);
        if state.selection_epoch != selection_epoch {
            return Err(GeneratorLoadError::StaleSelection);
        }
        if revision != state.draft_revision {
            return Err(GeneratorLoadError::Read(
                "The plan draft changed; review the latest form and try again.".to_string(),
            ));
        }
        let touched = changed_fields(&state.draft, &draft);
        state.touched.extend(touched);
        if !same_volume_unit(state.draft.method, draft.method) {
            state.draft.current_volume = VolumeInput::default();
        }
        state.draft = draft;
        state.draft_revision = state.draft_revision.wrapping_add(1);
        state.anchor_edited = state.touched.contains(&Prefill::RaceDistance)
            || state.draft.manual_race.is_some()
            || state.anchor_edited;
        state.clear_derived();
        let today = state.loaded.today;
        if let Some(today) = today {
            let loaded = state.loaded.clone();
            defaults::refresh(&mut state, &loaded, today);
            projection::build_preview(&mut state);
        }
        Ok(state.clone())
    }

    pub fn add_race_result(
        &self,
        selection_epoch: i64,
        revision: u64,
        result: ManualRaceResult,
        today: NaiveDate,
    ) -> Result<GeneratorState, GeneratorLoadError> {
        if result.date > today
            || !result.distance_m.is_finite()
            || result.distance_m <= 0.0
            || !result.time_sec.is_finite()
            || result.time_sec <= 0.0
        {
            return Err(GeneratorLoadError::Read(
                "Choose a date and enter a valid race distance and finish time.".to_string(),
            ));
        }
        let mut state = lock(&self.state);
        if state.selection_epoch != selection_epoch || state.draft_revision != revision {
            return Err(GeneratorLoadError::StaleSelection);
        }
        state.draft.manual_race = Some(result);
        state.draft_revision = state.draft_revision.wrapping_add(1);
        state.anchor_edited = true;
        state.anchor_projected = false;
        state.clear_derived();
        if let Some(today) = state.loaded.today {
            let loaded = state.loaded.clone();
            defaults::refresh(&mut state, &loaded, today);
            projection::build_preview(&mut state);
        }
        Ok(state.clone())
    }

    fn fail_current(&self, token: LoadToken, message: String) {
        let mut state = lock(&self.state);
        if state.selection_epoch == token.selection_epoch
            && state.load_revision == token.load_revision
        {
            state.loading = false;
            state.error = Some(message);
        }
    }
}

pub fn changed_fields(before: &DraftEdit, after: &DraftEdit) -> BTreeSet<Prefill> {
    let mut touched = BTreeSet::new();
    if before.method != after.method {
        touched.insert(Prefill::DownWeeks);
    }
    if before.plan_type != after.plan_type {
        touched.insert(Prefill::PlanType);
    }
    if before.runs_per_week != after.runs_per_week
        || before.unavailable_days != after.unavailable_days
        || before.long_run_day != after.long_run_day
    {
        touched.insert(Prefill::RunPattern);
    }
    if before.race_distance_m != after.race_distance_m {
        touched.insert(Prefill::RaceDistance);
    }
    if before.race_date != after.race_date {
        touched.insert(Prefill::RaceDate);
    }
    if before.name != after.name {
        touched.insert(Prefill::Name);
    }
    if before.goal_time != after.goal_time {
        touched.insert(Prefill::Goal);
    }
    if before.down_week_every != after.down_week_every {
        touched.insert(Prefill::DownWeeks);
    }
    touched
}

fn same_volume_unit(before: MethodId, after: MethodId) -> bool {
    matches!(
        (before, after),
        (MethodId::Daniels, MethodId::Daniels) | (MethodId::Singles, MethodId::Singles)
    )
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use super::*;
    use runningcoach_data::maybe_send::BoxFuture;
    use runningcoach_domain::plan_type::PlanType;
    use std::collections::BTreeSet;

    #[derive(Clone)]
    struct StaticPort(LoadedInputs);

    impl GeneratorReadPort for StaticPort {
        fn load<'a>(
            &'a self,
            _selection: &'a GeneratorSelection,
        ) -> BoxFuture<'a, Result<LoadedInputs, GeneratorLoadError>> {
            Box::pin(std::future::ready(Ok(self.0.clone())))
        }
    }

    fn block_on<F: std::future::Future>(future: F) -> F::Output {
        let mut future = std::pin::pin!(future);
        let context_waker = std::task::Waker::noop();
        let mut context = std::task::Context::from_waker(context_waker);
        loop {
            match future.as_mut().poll(&mut context) {
                std::task::Poll::Ready(value) => return value,
                std::task::Poll::Pending => std::thread::yield_now(),
            }
        }
    }

    #[test]
    fn stale_revision_cannot_publish_an_edit() {
        let holder = GeneratorHolder::default();
        let error = holder
            .update_draft(0, 9, DraftEdit::default())
            .expect_err("stale draft");
        assert!(error.to_string().contains("changed"));
    }

    #[test]
    fn load_defaults_and_clears_replaced_defaults_only_for_untouched_fields() {
        let today = NaiveDate::from_ymd_opt(2026, 12, 9).unwrap();
        let loaded = LoadedInputs {
            today: Some(today),
            distance_basis: Some(Default::default()),
            pattern: Some(runningcoach_domain::recent_run_pattern::RunPattern {
                runs_per_week: 4,
                run_days: BTreeSet::from([0, 2, 4, 6]),
                long_run_day: 6,
            }),
            ..Default::default()
        };
        let holder = GeneratorHolder::new(3);
        let selection = GeneratorSelection {
            athlete_id: "runner".to_string(),
            epoch: 3,
        };
        let state = block_on(holder.refresh(&selection, &(Arc::new(StaticPort(loaded)) as Arc<_>)))
            .expect("load");
        assert_eq!(state.draft.runs_per_week, 4);
        assert_eq!(
            state.draft.start_date,
            Some(NaiveDate::from_ymd_opt(2026, 12, 14).unwrap())
        );
        assert!(state.touched.is_empty());
        assert!(state.prefilled.contains(&Prefill::RunPattern));
    }

    #[test]
    fn changed_unavailable_day_does_not_get_replaced_by_reload_defaults() {
        let holder = GeneratorHolder::default();
        let mut edit = DraftEdit {
            plan_type: PlanType::Base,
            ..Default::default()
        };
        edit.unavailable_days.insert(1);
        let next = holder.update_draft(0, 0, edit).expect("edited draft");
        assert!(next.touched.contains(&Prefill::RunPattern));
    }

    #[test]
    fn an_obsolete_load_cannot_publish_after_a_newer_load() {
        let holder = GeneratorHolder::default();
        let selection = GeneratorSelection {
            athlete_id: "runner".to_string(),
            epoch: 0,
        };
        let old = holder.begin_load(&selection);
        let _new = holder.begin_load(&selection);

        assert_eq!(
            holder.commit_loaded(&selection, old, LoadedInputs::default()),
            Err(GeneratorLoadError::StaleSelection)
        );
    }
}
