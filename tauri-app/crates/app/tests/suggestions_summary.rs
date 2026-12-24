use runningcoach_app::suggestions_summary::{
    actionable_count, suggestion_summary, CompletedSuggestions, SuggestionsPublishError,
    SuggestionsSummaryPublisher, SuggestionsSummaryScope,
};
use runningcoach_domain::suggestion::Suggestion;
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    Arc,
};

fn scope(athlete: &str, epoch: i64) -> SuggestionsSummaryScope {
    SuggestionsSummaryScope::new(7, athlete, epoch)
}

fn completed(folder_id: i64, suggestions: Vec<Suggestion>) -> CompletedSuggestions {
    CompletedSuggestions {
        suggestions,
        folder_id: Some(folder_id),
        calendar_upcoming: None,
        calendar_unreadable: 0,
    }
}

fn suggestion(rule: &str, writable: bool) -> Suggestion {
    Suggestion::new(
        rule,
        "A synthetic reason. More detail.",
        "Synthetic citation",
        Some(1),
        None,
        None,
        writable,
        None,
        None,
        None,
        None,
        "fingerprint",
    )
}

#[test]
fn a_superseded_load_only_publishes_the_current_athlete() {
    let publisher = SuggestionsSummaryPublisher::new();
    let first = publisher.begin_load(scope("a", 0));
    let second = publisher.begin_load(scope("b", 1));

    assert_eq!(
        SuggestionsPublishError::StaleSelectionEpoch,
        publisher
            .complete_load(
                scope("a", 0),
                first,
                Ok(completed(1, vec![suggestion("rule", true)])),
            )
            .unwrap_err()
    );
    publisher
        .complete_load(scope("b", 1), second, Ok(completed(2, vec![])))
        .unwrap();

    assert_eq!(Some("b"), publisher.snapshot().state.athlete_id.as_deref());
    assert_eq!(0, publisher.snapshot().state.card.actionable_count);
}

#[test]
fn the_pages_analysis_replaces_a_load_still_running() {
    let publisher = SuggestionsSummaryPublisher::new();
    let load = publisher.begin_load(scope("a", 0));
    let page = completed(4, vec![suggestion("page", true)]);

    publisher
        .submit_page(scope("a", 0), 1, Ok(page.clone()))
        .unwrap();

    assert_eq!(
        SuggestionsPublishError::StaleLoadGeneration,
        publisher
            .complete_load(scope("a", 0), load, Ok(completed(1, vec![])))
            .unwrap_err()
    );
    let snapshot = publisher.snapshot();
    assert_eq!(Some(page), snapshot.state.card.completed);
    assert!(!snapshot.state.card.loading);
}

#[test]
fn a_newer_load_replaces_a_page_still_running() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    let page = publisher.begin_page(a.clone());
    let load = publisher.begin_load(a.clone());

    assert_eq!(
        SuggestionsPublishError::StalePageGeneration,
        publisher
            .complete_page(a.clone(), page, Ok(completed(1, vec![])))
            .unwrap_err()
    );
    publisher
        .complete_load(a, load, Ok(completed(2, vec![suggestion("fresh", true)])))
        .unwrap();
    assert_eq!(1, publisher.snapshot().state.card.actionable_count);
}

#[test]
fn following_the_page_keeps_the_last_analysis_while_it_runs_then_shows_its_outcome() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    publisher
        .submit_page(a.clone(), 1, Ok(completed(1, vec![])))
        .unwrap();
    let token = publisher.begin_page(a.clone());
    assert!(publisher.snapshot().state.card.loading);
    assert!(publisher.snapshot().state.card.completed.is_some());
    publisher
        .complete_page(a, token, Err("Could not analyse".to_string()))
        .unwrap();

    let card = publisher.snapshot().state.card;
    assert_eq!(Some("Could not analyse"), card.error.as_deref());
    assert!(card.completed.is_some());
    assert_eq!(0, card.actionable_count);
}

#[test]
fn a_page_error_beside_an_analysis_keeps_the_last_successful_count() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    publisher.begin_load(a.clone());
    publisher
        .submit_page(
            a.clone(),
            1,
            Ok(completed(1, vec![suggestion("rule", true)])),
        )
        .unwrap();
    publisher
        .publish_page_with_error(
            a,
            2,
            completed(3, vec![]),
            "preferences write failed".to_string(),
        )
        .unwrap();

    let snapshot = publisher.snapshot();
    assert_eq!(1, snapshot.pending_writable["a"]);
    assert_eq!(
        Some("preferences write failed"),
        snapshot.state.card.error.as_deref()
    );
}

#[test]
fn followed_states_are_sequenced_by_the_athlete_and_epoch() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    publisher.begin_load(a.clone());
    publisher
        .submit_page(a, 1, Ok(completed(4, vec![suggestion("a", true)])))
        .unwrap();

    let b = scope("b", 1);
    let b_token = publisher.begin_load(b.clone());
    publisher
        .complete_load(b, b_token, Err("Could not analyse".to_string()))
        .unwrap();

    let snapshot = publisher.snapshot();
    assert_eq!(1, snapshot.pending_writable["a"]);
    assert_eq!(Some("b"), snapshot.state.athlete_id.as_deref());
    assert_eq!(
        Some("Could not analyse"),
        snapshot.state.card.error.as_deref()
    );
}

#[test]
fn unexpected_failures_are_surfaced_without_replacing_the_last_count() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    publisher.begin_load(a.clone());
    publisher
        .submit_page(
            a.clone(),
            1,
            Ok(completed(1, vec![suggestion("rule", true)])),
        )
        .unwrap();
    let token = publisher.begin_load(a.clone());
    publisher
        .complete_load(
            a,
            token,
            Err("Load failed: IllegalStateException".to_string()),
        )
        .unwrap();

    let snapshot = publisher.snapshot();
    assert_eq!(1, snapshot.pending_writable["a"]);
    assert_eq!(
        Some("Load failed: IllegalStateException"),
        snapshot.state.card.error.as_deref()
    );
}

#[test]
fn a_b_a_and_out_of_order_results_reject_old_generations() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a_old = publisher.begin_load(scope("a", 0));
    let b = publisher.begin_load(scope("b", 1));
    let a_new = publisher.begin_load(scope("a", 2));

    assert!(matches!(
        publisher.complete_load(scope("b", 1), b, Ok(completed(2, vec![]))),
        Err(SuggestionsPublishError::StaleSelectionEpoch)
    ));
    assert!(matches!(
        publisher.complete_load(scope("a", 0), a_old, Ok(completed(1, vec![]))),
        Err(SuggestionsPublishError::StaleSelectionEpoch)
    ));
    publisher
        .complete_load(scope("a", 2), a_new, Ok(completed(3, vec![])))
        .unwrap();
    assert_eq!(Some("a"), publisher.snapshot().state.athlete_id.as_deref());
}

#[test]
fn a_successful_zero_is_known_and_a_failed_reanalysis_retains_it() {
    let publisher = SuggestionsSummaryPublisher::new();
    let a = scope("a", 0);
    let token = publisher.begin_load(a.clone());
    publisher
        .complete_load(a.clone(), token, Ok(completed(1, vec![])))
        .unwrap();
    assert!(publisher.snapshot().has_completed_analysis("a"));
    assert_eq!(0, publisher.snapshot().writable_count("a"));

    let token = publisher.begin_load(a.clone());
    publisher
        .complete_load(a, token, Err("network".to_string()))
        .unwrap();
    assert_eq!(0, publisher.snapshot().pending_writable["a"]);
    assert_eq!(
        Some("network"),
        publisher.snapshot().state.card.error.as_deref()
    );
}

#[test]
fn subscribers_replay_and_receive_publication_notifications() {
    let publisher = SuggestionsSummaryPublisher::new();
    let notifications = Arc::new(AtomicUsize::new(0));
    let seen = Arc::clone(&notifications);
    publisher.subscribe(move || {
        seen.fetch_add(1, Ordering::Relaxed);
    });
    assert_eq!(1, notifications.load(Ordering::Relaxed));

    publisher.begin_load(scope("a", 0));
    assert_eq!(2, notifications.load(Ordering::Relaxed));
}

#[test]
fn removed_athletes_are_pruned() {
    let publisher = SuggestionsSummaryPublisher::new();
    publisher.begin_load(scope("a", 0));
    publisher
        .submit_page(
            scope("a", 0),
            1,
            Ok(completed(1, vec![suggestion("rule", true)])),
        )
        .unwrap();
    publisher.begin_load(scope("b", 1));
    publisher
        .submit_page(scope("b", 1), 1, Ok(completed(2, vec![])))
        .unwrap();

    publisher.keep_athletes(&["b".to_string()]);
    assert_eq!(
        vec!["b"],
        publisher
            .snapshot()
            .pending_writable
            .keys()
            .map(String::as_str)
            .collect::<Vec<_>>()
    );
    publisher.keep_athletes(&[]);
    assert!(publisher.snapshot().pending_writable.is_empty());
    assert!(publisher.snapshot().state.athlete_id.is_none());
}

#[test]
fn stale_connection_athlete_page_and_load_generations_are_rejected() {
    let publisher = SuggestionsSummaryPublisher::new();
    let token = publisher.begin_load(scope("a", 0));
    assert_eq!(
        SuggestionsPublishError::StaleConnection,
        publisher
            .complete_load(
                SuggestionsSummaryScope::new(8, "a", 0),
                token,
                Ok(completed(1, vec![])),
            )
            .unwrap_err()
    );

    publisher.begin_load(scope("b", 1));
    assert_eq!(
        SuggestionsPublishError::StaleAthlete,
        publisher
            .submit_page(scope("a", 1), 1, Ok(completed(1, vec![])))
            .unwrap_err()
    );

    let first_page = publisher.begin_page(scope("b", 1));
    let newer_page = publisher.begin_page(scope("b", 1));
    assert_eq!(
        SuggestionsPublishError::StalePageGeneration,
        publisher
            .complete_page(scope("b", 1), first_page, Ok(completed(1, vec![])))
            .unwrap_err()
    );
    publisher
        .complete_page(scope("b", 1), newer_page, Ok(completed(2, vec![])))
        .unwrap();

    let old_load = publisher.begin_load(scope("b", 1));
    publisher.begin_load(scope("b", 1));
    assert_eq!(
        SuggestionsPublishError::StaleLoadGeneration,
        publisher
            .complete_load(scope("b", 1), old_load, Ok(completed(3, vec![])))
            .unwrap_err()
    );
}

#[test]
fn triage_rows_are_capped_at_three_and_information_is_optional() {
    let rows = suggestion_summary(
        &[
            suggestion(runningcoach_domain::rule_ids::RuleIds::REALIGN, true),
            suggestion(runningcoach_domain::rule_ids::RuleIds::AWAY, true),
            suggestion("§6 rule 1", true),
            suggestion("unknown", true),
            suggestion("advisory", false),
        ],
        3,
    );

    assert_eq!(3, rows.len());
    assert_eq!("Realign the plan", rows[0].title);
    assert_eq!(
        4,
        actionable_count(&[
            suggestion("a", true),
            suggestion("b", true),
            suggestion("c", false),
            suggestion("d", true),
            suggestion("e", true),
        ])
    );
    assert!(!suggestion_summary(&[suggestion("advisory", false)], 3).is_empty());
}
