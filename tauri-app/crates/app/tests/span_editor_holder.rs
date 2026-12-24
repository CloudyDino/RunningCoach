use chrono::NaiveDate;
use runningcoach_app::availability_service::{
    CheckedSpanRowRef, SpanEditorAction, SpanEditorTicket, SpanFields, SpanSaveOperation,
    SpanWriteResult,
};
use runningcoach_app::span_editor_holder::{
    SpanEditorDraftV1, SpanEditorHolder, SpanEditorRecovery, SpanEditorRequest, SpanEditorStatus,
    SpanSaveKind, ValidatedSpanEditorAction, DATES_ORDER_MESSAGE, FIELD_CATEGORY, FIELD_DATES,
    FIELD_MAX_MINUTES, FIELD_NAME, MAX_MINUTES_MESSAGE, SPAN_CHANGED, TOO_MANY_DAYS,
};
use runningcoach_data::dtos::AvailabilityCategory;
use runningcoach_domain::availability::Availability;
use runningcoach_domain::calendar_span::CalendarSpan;
use runningcoach_domain::span_kind::SpanKind;

fn date(value: &str) -> NaiveDate {
    NaiveDate::parse_from_str(value, "%Y-%m-%d").unwrap()
}

fn ticket(existing: bool) -> SpanEditorTicket {
    let kind = if existing { "existing" } else { "new" };
    let allowed = if existing {
        vec![
            SpanEditorAction::Edit,
            SpanEditorAction::Delete,
            SpanEditorAction::Resolve,
        ]
    } else {
        vec![SpanEditorAction::Create, SpanEditorAction::Report]
    };
    let fields = SpanFields {
        category: AvailabilityCategory::Sick,
        first: date("2026-12-01"),
        last: date("2026-12-02"),
        availability: Availability::Limited,
        cap_sec: Some(40020),
        name: " Sick ".to_string(),
        note: None,
    };
    let ticket: SpanEditorTicket = serde_json::from_value(serde_json::json!({
        "ticketRef": format!("ticket-{kind}"),
        "fields": fields,
        "allowedActions": allowed,
        "createReportIntentRef": (!existing).then(|| format!("intent-{kind}")),
        "checkedRowRef": existing.then(|| format!("row-{kind}")),
        "refusal": null
    }))
    .unwrap();
    ticket
}

fn editor(existing: bool) -> SpanEditorHolder {
    SpanEditorHolder::open_editor(ticket(existing)).unwrap()
}

fn save(holder: &mut SpanEditorHolder) -> Option<ValidatedSpanEditorAction> {
    holder
        .validate_editor(SpanEditorRequest::Save {
            save_kind: SpanSaveKind::Edit,
        })
        .action
}

#[test]
fn validation_is_exact_and_preserves_an_untouched_precise_cap() {
    let mut holder = editor(true);
    let original = holder.snapshot().draft;
    let mut draft = original.clone();
    draft.name = " Flu ".to_string();
    draft.note = " better ".to_string();
    holder.replace_draft(draft);

    let Some(ValidatedSpanEditorAction::Save {
        operation:
            SpanSaveOperation::Edit {
                checked_row_ref,
                fields,
            },
    }) = save(&mut holder)
    else {
        panic!("expected edit");
    };
    assert_eq!("row-existing", checked_row_ref.as_str());
    assert_eq!(Some(40020), fields.cap_sec, "seconds must not be rounded");
    assert_eq!("Flu", fields.name);
    assert_eq!(Some("better"), fields.note.as_deref());

    for minutes in ["0", "601", "45.5", "lots"] {
        let mut draft = original.clone();
        draft.minutes = minutes.to_string();
        draft.minutes_touched = true;
        holder.replace_draft(draft);
        let validation = holder.validate_editor(SpanEditorRequest::Save {
            save_kind: SpanSaveKind::Edit,
        });
        assert_eq!(
            Some(&MAX_MINUTES_MESSAGE.to_string()),
            validation.snapshot.field_errors.get(FIELD_MAX_MINUTES)
        );
        assert!(validation.action.is_none());
    }

    for (minutes, expected) in [("1", Some(60)), ("600", Some(36_000)), ("", None)] {
        let mut draft = original.clone();
        draft.minutes = minutes.to_string();
        draft.minutes_touched = true;
        holder.replace_draft(draft);
        let Some(ValidatedSpanEditorAction::Save {
            operation: SpanSaveOperation::Edit { fields, .. },
        }) = save(&mut holder)
        else {
            panic!("expected edit");
        };
        assert_eq!(expected, fields.cap_sec);
    }
}

#[test]
fn validation_rejects_date_category_name_and_order_errors_before_an_operation_exists() {
    let mut holder = editor(true);
    let base = holder.snapshot().draft;
    let mut cases = vec![
        (
            base.clone(),
            date("2026-12-03"),
            date("2026-12-02"),
            FIELD_DATES,
            DATES_ORDER_MESSAGE,
        ),
        (
            base.clone(),
            date("2026-01-01"),
            date("2027-01-02"),
            FIELD_DATES,
            TOO_MANY_DAYS,
        ),
    ];
    let mut no_category = base.clone();
    no_category.category = None;
    cases.push((
        no_category,
        base.first,
        base.last,
        FIELD_CATEGORY,
        "Choose Sick, Injured or Holiday.",
    ));
    let mut no_name = base;
    no_name.name = "  ".to_string();
    cases.push((
        no_name,
        date("2026-12-01"),
        date("2026-12-02"),
        FIELD_NAME,
        "Enter a name.",
    ));

    for (mut draft, first, last, key, expected) in cases {
        draft.first = first;
        draft.last = last;
        holder.replace_draft(draft);
        let validation = holder.validate_editor(SpanEditorRequest::Save {
            save_kind: SpanSaveKind::Edit,
        });
        assert_eq!(
            Some(&expected.to_string()),
            validation.snapshot.field_errors.get(key)
        );
        assert!(validation.action.is_none());
    }

    let mut draft = holder.snapshot().draft;
    draft.name = "Sick".to_string();
    draft.category = Some(AvailabilityCategory::Sick);
    draft.first = date("2026-01-01");
    draft.last = date("2027-01-01");
    holder.replace_draft(draft);
    assert!(save(&mut holder).is_some(), "inclusive 366 days is allowed");
}

#[test]
fn every_operation_uses_only_the_ticket_refs_and_never_an_event_id_or_index() {
    let mut create = editor(false);
    let Some(ValidatedSpanEditorAction::Save {
        operation: SpanSaveOperation::Create { intent_ref, .. },
    }) = create
        .validate_editor(SpanEditorRequest::Save {
            save_kind: SpanSaveKind::Create,
        })
        .action
    else {
        panic!("expected create");
    };
    assert_eq!("intent-new", intent_ref.as_str());

    let mut report = editor(false);
    let Some(ValidatedSpanEditorAction::Save {
        operation: SpanSaveOperation::Report { intent_ref, .. },
    }) = report
        .validate_editor(SpanEditorRequest::Save {
            save_kind: SpanSaveKind::Report,
        })
        .action
    else {
        panic!("expected report");
    };
    assert_eq!("intent-new", intent_ref.as_str());

    let mut existing = editor(true);
    let Some(ValidatedSpanEditorAction::Delete { checked_row_ref }) =
        existing.validate_editor(SpanEditorRequest::Delete).action
    else {
        panic!("expected delete");
    };
    assert_eq!("row-existing", checked_row_ref.as_str());
    let Some(ValidatedSpanEditorAction::Resolve {
        checked_row_ref,
        resolved_on,
    }) = existing
        .validate_editor(SpanEditorRequest::Resolve {
            resolved_on: date("2026-12-02"),
            athlete_today: date("2026-12-08"),
        })
        .action
    else {
        panic!("expected resolve");
    };
    assert_eq!("row-existing", checked_row_ref.as_str());
    assert_eq!(date("2026-12-02"), resolved_on);
}

#[test]
fn resolution_stays_between_the_first_day_and_athlete_today() {
    let mut holder = editor(true);
    for (resolved_on, athlete_today) in [
        (date("2026-11-30"), date("2026-12-08")),
        (date("2026-12-09"), date("2026-12-08")),
    ] {
        let validation = holder.validate_editor(SpanEditorRequest::Resolve {
            resolved_on,
            athlete_today,
        });
        assert!(validation.action.is_none());
        assert!(validation.snapshot.field_errors.contains_key(FIELD_DATES));
    }
}

#[test]
fn stale_changed_gone_and_refused_results_are_terminal_policy_states() {
    let mut holder = editor(true);
    let fresh = CalendarSpan::new(
        99,
        SpanKind::Injured,
        date("2026-12-04"),
        date("2026-12-05"),
        "Injured",
        Some("changed".to_string()),
        Availability::Normal,
    );
    holder.apply_write_result(&SpanWriteResult::Changed {
        fresh: fresh.clone(),
    });
    assert_eq!(Some(SPAN_CHANGED.to_string()), holder.snapshot().notice);
    assert_eq!("changed", holder.snapshot().draft.note);

    holder.apply_write_result(&SpanWriteResult::Gone);
    assert!(matches!(
        holder.snapshot().status,
        SpanEditorStatus::Gone { .. }
    ));
    holder.apply_write_result(&SpanWriteResult::Refused {
        reason: "no".to_string(),
    });
    assert!(matches!(
        holder.snapshot().status,
        SpanEditorStatus::Refused { .. }
    ));
    holder.apply_write_result(&SpanWriteResult::Unconfirmed {
        message: "uncertain".to_string(),
        span: None,
        pending_id: Some("pending-7".to_string()),
        external_id: None,
    });
    assert!(matches!(
        holder.snapshot().recovery,
        SpanEditorRecovery::Release { pending_id } if pending_id == "pending-7"
    ));
}

fn _typed_draft(value: SpanEditorDraftV1) -> SpanEditorDraftV1 {
    value
}

#[allow(dead_code)]
fn _checked_ref(value: CheckedSpanRowRef) -> CheckedSpanRowRef {
    value
}
