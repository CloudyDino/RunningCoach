use std::collections::{HashMap, HashSet};

use chrono::{NaiveDate, NaiveDateTime, NaiveTime};
use runningcoach_app::calendar_agenda::{agenda_weeks, AgendaRow};
use runningcoach_app::calendar_month::{
    build_month, default_entry, CalendarRevision, DayEntry, EntryContext, MonthInput,
    MonthReadWindows, SpanEntry, UnappliedPlan,
};
use runningcoach_domain::calendar_event::CalendarEvent;
use runningcoach_domain::calendar_event_ranges::last_covered_day;
use runningcoach_domain::folder_calendar::{self, FolderCalendar};
use runningcoach_domain::folder_snapshot::FolderSnapshot;
use runningcoach_domain::plan_workout::PlanWorkout;
use runningcoach_domain::run_activity::RunActivity;
use runningcoach_domain::workout_model::{
    DistanceUnit, LeafStep, PaceBand, RepeatBlock, StepIntensity, StepNode, WorkoutDoc, Zone,
};

const FIXTURE: &str = include_str!("fixtures/calendar_read/calendar-read-corpus.tsv");
const SOURCE_REVISION: &str = include_str!("fixtures/calendar_read/.source-revision");

fn d(year: i32, month: u32, day: u32) -> NaiveDate {
    NaiveDate::from_ymd_opt(year, month, day).unwrap()
}

fn dec(day: u32) -> NaiveDate {
    d(2026, 12, day)
}

fn workout(id: i64, day: i32, name: &str) -> PlanWorkout {
    PlanWorkout {
        id,
        folder_id: 7,
        day,
        name: name.to_string(),
        description: None,
        doc: Some(WorkoutDoc {
            steps: vec![StepNode::Leaf(LeafStep::new(
                Some("easy"),
                None,
                Some(8_000.0),
                Some(DistanceUnit::MI),
                Some(PaceBand::new(480.0, 500.0)),
                StepIntensity::Active,
            ))],
        }),
    }
}

fn run(
    id: &str,
    date: NaiveDate,
    distance_m: Option<f64>,
    paired_event_id: Option<i64>,
) -> RunActivity {
    RunActivity {
        id: id.to_string(),
        start_date_local: NaiveDateTime::new(date, NaiveTime::from_hms_opt(7, 0, 0).unwrap()),
        r#type: Some("Run".to_string()),
        distance_m,
        moving_time_sec: Some(2_400),
        elapsed_time_sec: Some(2_460),
        race: false,
        paired_event_id,
        intervals: vec![],
        name: None,
        average_heartrate: None,
        icu_training_load: None,
    }
}

fn event(id: i64, date: NaiveDate, workout_id: Option<i64>) -> CalendarEvent {
    CalendarEvent::new(
        id,
        CalendarEvent::WORKOUT,
        date,
        &format!("Event {id}"),
        Some(7),
        workout_id,
    )
}

fn input(
    month: NaiveDate,
    events: Vec<CalendarEvent>,
    activities: Vec<RunActivity>,
    workouts: impl IntoIterator<Item = PlanWorkout>,
    today: NaiveDate,
) -> MonthInput {
    MonthInput {
        month,
        events,
        activities,
        matched_workouts: workouts
            .into_iter()
            .map(|workout| (workout.id, workout))
            .collect(),
        context: EntryContext {
            today,
            ..Default::default()
        },
        unapplied: None,
        revision: CalendarRevision::default(),
    }
}

fn entries_scene() -> MonthInput {
    let easy = workout(1, 0, "Easy");
    let tempo = PlanWorkout {
        id: 2,
        folder_id: 7,
        day: 1,
        name: "Tempo".to_string(),
        description: None,
        doc: Some(WorkoutDoc {
            steps: vec![
                StepNode::Leaf(LeafStep::new(
                    Some("warm up"),
                    None,
                    Some(3_000.0),
                    Some(DistanceUnit::MI),
                    Some(PaceBand::new(400.0, 410.0)),
                    StepIntensity::Active,
                )),
                StepNode::Repeat(RepeatBlock {
                    reps: 2,
                    steps: vec![LeafStep::new(
                        Some("T"),
                        Some(900),
                        None,
                        None,
                        Some(PaceBand::new(400.0, 410.0)),
                        StepIntensity::Interval,
                    )],
                }),
            ],
        }),
    };
    let complete = event(10, dec(1), Some(easy.id));
    let events = vec![
        CalendarEvent {
            last_date: dec(2),
            ..CalendarEvent::new(1, "HOLIDAY", d(2026, 8, 1), "Long break", None, None)
        },
        CalendarEvent::new(2, "SICK", dec(3), "Sick", None, None),
        complete,
        event(11, dec(2), Some(tempo.id)),
        CalendarEvent {
            distance_m: Some(6_100.0),
            ..CalendarEvent::new(
                12,
                CalendarEvent::WORKOUT,
                dec(3),
                "Old plan easy",
                Some(99),
                Some(555),
            )
        },
        CalendarEvent::new(13, "NOTE", dec(4), "Physio", None, None),
        CalendarEvent::new(14, CalendarEvent::RACE_A, dec(5), "Parkrun", None, None),
        CalendarEvent {
            r#type: Some("WeightTraining".to_string()),
            doc: Some(WorkoutDoc {
                steps: vec![StepNode::Leaf(LeafStep::new(
                    Some("strength"),
                    Some(2_100),
                    None,
                    None,
                    None,
                    StepIntensity::Active,
                ))],
            }),
            ..CalendarEvent::new(15, CalendarEvent::WORKOUT, dec(6), "Strength", None, None)
        },
        CalendarEvent {
            last_date: dec(15),
            description: Some("synthetic strain".to_string()),
            training_availability: Some("LIMITED".to_string()),
            max_training_time_sec: Some(2_700),
            ..CalendarEvent::new(3, "INJURED", dec(12), "Calf", None, None)
        },
        event(16, dec(10), Some(easy.id)),
    ];
    let mut stub = run("unshared", dec(7), None, None);
    stub.start_date_local = NaiveDateTime::new(dec(7), NaiveTime::from_hms_opt(18, 0, 0).unwrap());
    stub.r#type = None;
    stub.moving_time_sec = None;
    stub.elapsed_time_sec = None;
    let mut out = input(
        dec(1),
        events,
        vec![
            run("a10", dec(1), Some(8_100.0), Some(10)),
            run("a-loose", dec(8), Some(5_000.0), None),
            stub,
        ],
        [easy, tempo],
        dec(9),
    );
    out.context.applied_folder_id = Some(7);
    out.context
        .prior_plan_names
        .insert(99, "Old base".to_string());
    out.context.prior_plan_cutoff = Some(dec(9));
    out
}

fn unapplied_scene() -> MonthInput {
    let easy = workout(1, 0, "Applied easy");
    let preview = PlanWorkout {
        id: 2,
        folder_id: 8,
        day: 3,
        name: "Picked tempo".to_string(),
        description: None,
        doc: easy.doc.clone(),
    };
    MonthInput {
        month: dec(1),
        events: vec![
            CalendarEvent::new(
                40,
                CalendarEvent::WORKOUT,
                dec(8),
                "Applied event",
                Some(7),
                Some(1),
            ),
            CalendarEvent::new(
                41,
                CalendarEvent::WORKOUT,
                dec(10),
                "Foreign event",
                Some(12),
                Some(12),
            ),
            CalendarEvent::new(42, "NOTE", dec(11), "Physio", None, None),
        ],
        activities: vec![run("r40", dec(8), Some(8_100.0), Some(40))],
        matched_workouts: HashMap::new(),
        context: EntryContext {
            today: dec(9),
            applied_folder_id: Some(7),
            ..Default::default()
        },
        unapplied: Some(UnappliedPlan {
            folder_id: 8,
            dated: vec![(preview, dec(12))],
            applied_folder_id: Some(7),
            applied_moved: HashSet::new(),
        }),
        revision: CalendarRevision::default(),
    }
}

fn bits(value: f64) -> String {
    format!("{:x}", value.to_bits())
}

fn zone_name(zone: Zone) -> &'static str {
    match zone {
        Zone::E => "E",
        Zone::M => "M",
        Zone::SubT => "SUB_T",
        Zone::T => "T",
        Zone::I => "I",
        Zone::R => "R",
        Zone::Stride => "STRIDE",
        Zone::Hill => "HILL",
        Zone::Rest => "REST",
    }
}

fn entry_key(entry: Option<&DayEntry>) -> Option<String> {
    entry.and_then(|entry| entry.key()).map(|key| key.opaque())
}

fn entry_row(name: &str, entry: &DayEntry) -> String {
    [
        "E".to_string(),
        name.to_string(),
        entry.date.to_string(),
        entry_key(Some(entry)).unwrap_or_else(|| "-".to_string()),
        entry.title.clone(),
        entry.state.to_string(),
        entry.zone.map(zone_name).unwrap_or("-").to_string(),
        entry.race.to_string(),
        entry
            .planned_distance_m
            .map(bits)
            .unwrap_or_else(|| "-".to_string()),
        entry
            .planned_time_sec
            .map(bits)
            .unwrap_or_else(|| "-".to_string()),
        entry
            .event
            .as_ref()
            .map(|event| event.id.to_string())
            .unwrap_or_else(|| "-".to_string()),
        entry
            .workout
            .as_ref()
            .map(|workout| workout.id.to_string())
            .unwrap_or_else(|| "-".to_string()),
        entry
            .activity
            .as_ref()
            .map(|activity| activity.id.clone())
            .unwrap_or_else(|| "-".to_string()),
        entry.de_emphasised.to_string(),
        entry.not_applied.to_string(),
        entry.from_applied_plan.to_string(),
    ]
    .join("\t")
}

fn span_row(name: &str, entry: &SpanEntry) -> String {
    [
        "S".to_string(),
        name.to_string(),
        entry.date.to_string(),
        format!("span:{}", entry.span.event_id),
        entry.label(),
        entry.availability(),
        entry.starts().to_string(),
        entry.ends().to_string(),
        entry.shows_label().to_string(),
        entry.light().to_string(),
        entry.hatched().to_string(),
    ]
    .join("\t")
}

fn render_scene(lines: &mut Vec<String>, name: &str, input: MonthInput) {
    let projection = build_month(input);
    lines.push(format!(
        "M\t{name}\t{}\t{}\t{}\t{}\t{}",
        projection.month.format("%Y-%m"),
        projection.windows.grid_first,
        projection.windows.grid_last,
        projection.windows.paired_first,
        projection.windows.paired_last
    ));
    for week in &projection.weeks {
        lines.push(
            [
                "W".to_string(),
                name.to_string(),
                week.monday.to_string(),
                bits(week.planned_distance_m),
                bits(week.done_distance_m),
                week.planned.to_string(),
                week.done.to_string(),
                week.missed.to_string(),
            ]
            .join("\t"),
        );
        for day in &week.days {
            lines.push(format!(
                "D\t{name}\t{}\t{}\t{}",
                day.date, day.in_month, day.is_today
            ));
            lines.extend(day.entries.iter().map(|entry| entry_row(name, entry)));
            lines.extend(day.spans.iter().map(|entry| span_row(name, entry)));
        }
    }
    for week in agenda_weeks(&projection.weeks) {
        let first = week.first();
        for row in &week.rows {
            match row {
                AgendaRow::Span(entry) => lines.push(format!(
                    "A\t{name}\t{}\tS\t{}\tspan:{}",
                    first, entry.date, entry.span.event_id
                )),
                AgendaRow::Day { day, rest } => lines.push(format!(
                    "A\t{name}\t{}\tD\t{}\t{}\t{}",
                    first,
                    day.date,
                    rest,
                    day.entries.is_empty()
                )),
            }
        }
    }
    lines.push(format!(
        "DEFAULT\t{name}\t{}",
        entry_key(default_entry(
            &projection.weeks,
            projection
                .weeks
                .iter()
                .flat_map(|week| &week.days)
                .find(|day| day.is_today)
                .map(|day| day.date)
                .unwrap_or(projection.month)
        ))
        .unwrap_or_else(|| "-".to_string())
    ));
}

fn actual_fixture() -> String {
    let mut lines = vec!["# type\tcase\tfirst/parent\tpayload".to_string()];
    render_scene(
        &mut lines,
        "four-week",
        input(d(2027, 2, 1), vec![], vec![], [], dec(9)),
    );
    render_scene(
        &mut lines,
        "five-week-leap",
        input(d(2028, 2, 1), vec![], vec![], [], dec(9)),
    );
    render_scene(
        &mut lines,
        "six-week",
        input(d(2026, 8, 1), vec![], vec![], [], dec(9)),
    );
    render_scene(&mut lines, "entries-and-spans", entries_scene());
    render_scene(&mut lines, "unapplied-preview", unapplied_scene());

    let workout = PlanWorkout {
        id: 1,
        folder_id: 7,
        day: 10,
        name: "Easy".to_string(),
        description: None,
        doc: None,
    };
    let aligned = FolderSnapshot {
        id: 7,
        name: "Plan".to_string(),
        start_date: Some(d(2026, 11, 30)),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    };
    let aligned = folder_calendar::folder_calendar(&aligned, std::slice::from_ref(&workout));
    let FolderCalendar::Aligned { dated } = aligned else {
        panic!("aligned fixture became misaligned")
    };
    lines.push(format!(
        "FOLDER\taligned\t{}\t{}",
        dated[0].0.id, dated[0].1
    ));
    let misaligned = FolderSnapshot {
        start_date: Some(d(2026, 12, 2)),
        id: 8,
        name: "Other".to_string(),
        description: None,
        athlete_id: None,
        starting_ctl: None,
        starting_atl: None,
    };
    let FolderCalendar::Misaligned { error } =
        folder_calendar::folder_calendar(&misaligned, &[workout])
    else {
        panic!("misaligned fixture became aligned")
    };
    lines.push(format!("FOLDER\tmisaligned\t{error}"));
    lines.push(format!(
        "RANGE\tmidnight\t{}",
        last_covered_day(dec(9), Some("2026-12-10T00:00:00")).unwrap()
    ));
    lines.push(format!(
        "RANGE\ttimed\t{}",
        last_covered_day(dec(9), Some("2026-12-10T00:00:01")).unwrap()
    ));
    lines.push(format!(
        "RANGE\tmissing\t{}",
        last_covered_day(dec(9), None).unwrap()
    ));
    lines.join("\n") + "\n"
}

#[test]
fn calendar_read_matches_the_pinned_kotlin_golden_bit_for_bit() {
    assert_eq!(actual_fixture(), FIXTURE);
}

#[test]
fn the_calendar_corpus_covers_every_shared_read_axis() {
    let rows: Vec<_> = FIXTURE.lines().collect();
    let week_count = |case: &str| {
        rows.iter()
            .filter(|line| line.starts_with(&format!("W\t{case}\t")))
            .count()
    };
    assert_eq!(week_count("four-week"), 4);
    assert_eq!(week_count("five-week-leap"), 5);
    assert_eq!(week_count("six-week"), 6);
    assert!(rows
        .iter()
        .any(|line| line.contains("\tspan:3\tInjured · Calf · Limited ≤ 45 min\t")));
    assert!(rows
        .iter()
        .any(|line| line.contains("\tspan:1\tHoliday · ")));
    assert!(rows
        .iter()
        .any(|line| line.starts_with("E\tunapplied-preview\t") && line.contains("\tCOMPLETED\t")));
    assert!(rows
        .iter()
        .any(|line| line.starts_with("FOLDER\tmisaligned\t")));
    assert!(rows.iter().any(|line| line.starts_with("RANGE\ttimed\t")));
    assert!(rows
        .iter()
        .any(|line| line.starts_with("A\tentries-and-spans\t")));
}

#[test]
fn the_calendar_golden_is_pinned_to_the_required_oracle() {
    assert!(
        SOURCE_REVISION.starts_with("38fc347a08dde52492a99f695039fefd9d0ecc89\n"),
        "the Calendar batch A golden must stay pinned to the 38fc347a oracle"
    );
    let windows = MonthReadWindows::for_month(dec(1));
    assert_eq!(
        windows.earlier_span_first,
        windows.grid_first
            - chrono::Days::new(runningcoach_domain::calendar_span::READ_LOOKBACK_DAYS as u64)
    );
}
