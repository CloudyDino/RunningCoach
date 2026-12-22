<script lang="ts">
  import { onDestroy, untrack } from "svelte";
  import DateField from "../components/DateField.svelte";
  import Icon from "../components/Icon.svelte";
  import Profile from "../components/Profile.svelte";
  import Recovery from "../components/Recovery.svelte";
  import SpanForm from "../components/SpanForm.svelte";
  import { addDays, displayDate, monthGrid, monthLabel, monthStart, parseDay, shortDate, stepMonth, today, weekday, weekdays, weekStart } from "../dates";
  import type { Day } from "../dates";
  import { distance, duration, paceRange, paceValue, unitLabel } from "../format";
  import { usePageHeader } from "../header.svelte";
  import { affectedBy } from "../services/fixtures";
  import { stepRows, zoneColor } from "../services/steps";
  import type { AppState, MoveReview, Run, Services, Span, Workout } from "../services/types";

  let { session, services, shortcuts }: { session: AppState; services: Services; shortcuts: boolean } = $props();
  type Status = "Done" | "Missed" | "Planned" | "Not applied" | "Not in the plan";
  interface Entry { key: string; day: Day; title: string; kind: Workout["kind"]; workout?: Workout; run?: Run; status: Status }

  const wide = typeof matchMedia === "function" && matchMedia("(min-width: 1180px)").matches;
  const compact = typeof matchMedia === "function" && matchMedia("(max-width: 639px)").matches;
  let month = $state(monthStart(today));
  let folder = $state("");
  let selected = $state("");
  let target = $state<string>(today);
  let form = $state<"date" | "move" | "delete">();
  let editor = $state<{ span?: Span; start: Day; end: Day }>();
  let review = $state.raw<MoveReview>();
  let moved = $state("");
  let deviation = $state(false);
  let reason = $state("");
  let receipt = $state("");
  let error = $state("");
  let showText = $state(false);
  let gesture: { id: number; x: number; y: number; start: Day; workout?: string; active: boolean; timer?: ReturnType<typeof setTimeout> } | undefined;
  let hover = $state<Day>();
  let dragRange = $state<{ start: Day; end: Day }>();
  let ignoreClickUntil = 0;
  let agenda: HTMLElement;
  const units = $derived(session.preferences.units);
  const locked = $derived(!!session.lock);
  const planId = $derived(folder || session.athlete.appliedPlanId || "none");
  const folderPlan = $derived(session.athlete.plans.find(p => p.id === planId));
  const archived = $derived(!!folderPlan && folderPlan.id !== session.athlete.appliedPlanId);
  const workouts = $derived(archived && folderPlan
    ? folderPlan.weeks.flatMap(w => w.workouts.map(item => ({ ...item, planId: folderPlan.id })))
    : session.athlete.workouts.filter(w => !w.planId || w.planId === planId));
  const runsByWorkout = $derived(new Map(session.athlete.runs.flatMap(run => run.workoutId ? [[run.workoutId, run]] as const : [])));
  const entries = $derived<Entry[]>([
    ...workouts.map(w => {
      const run = archived ? undefined : runsByWorkout.get(w.id);
      const status: Status = archived ? "Not applied" : run ? "Done" : w.day < today ? "Missed" : "Planned";
      return { key: w.id, day: w.day, title: w.title, kind: w.kind, workout: w, run, status };
    }),
    ...session.athlete.runs.filter(r => !r.workoutId).map(r => ({ key: r.id, day: r.day, title: r.title, kind: "Easy" as const, run: r, status: "Not in the plan" as const })),
  ]);
  const entry = $derived(entries.find(e => e.key === selected));
  if (wide) selected = untrack(() => session.athlete.workouts
    .find(w => w.day === today && (!w.planId || w.planId === session.athlete.appliedPlanId))?.id ?? "");
  const restricted = (day: Day) => session.athlete.spans.some(s => affectedBy(s, day) && (s.kind === "Illness" || s.kind === "Injury") && s.availability !== "Normal");
  const dates = $derived(monthGrid(month).map(day => ({
    day, entries: entries.filter(e => e.day === day),
    spans: session.athlete.spans.filter(s => affectedBy(s, day)),
  })));
  const weeks = $derived(Array.from({ length: dates.length / 7 }, (_, index) => {
    const days = dates.slice(index * 7, index * 7 + 7);
    const items = days.flatMap(d => d.entries);
    const planned = items.filter(e => e.workout);
    return {
      days, key: days[0].day, planned: planned.reduce((sum, e) => sum + (e.workout?.miles ?? 0), 0),
      done: items.reduce((sum, e) => sum + (e.run?.miles ?? 0), 0), count: planned.length,
      doneCount: planned.filter(e => e.status === "Done").length, missed: planned.filter(e => e.status === "Missed").length,
    };
  }));
  const recovery = $derived(session.athlete.recovery.find(r => r.kind === "Calendar"));
  const canEdit = $derived(!locked && !archived && !recovery);
  const plan = $derived(entry?.workout?.planId ? session.athlete.plans.find(p => p.id === entry?.workout?.planId) : undefined);
  const methodUnknown = $derived(!!plan?.unknownMethod);
  const canChange = $derived(canEdit && !!entry?.workout && entry.status !== "Done" && !methodUnknown);
  const marked = (day: Day) => {
    const range = dragRange ?? (editor && !editor.span ? editor : undefined);
    return !!range && range.start <= day && day <= range.end;
  };
  usePageHeader(() => ({ title: monthLabel(month), leading: monthControls, actions: planPicker }));
  onDestroy(() => clearTimeout(gesture?.timer));

  const kindLabel = (e: Entry) => !e.workout ? "Run" : e.kind === "Race" ? "Race" : e.kind === "Threshold" ? "Threshold"
    : e.kind === "Intervals" ? "Interval" : e.kind === "Strength" || !e.workout.planId ? "Workout" : "Easy";
  const kindColor = (kind: Workout["kind"]) => kind === "Threshold" ? zoneColor.Threshold : kind === "Intervals" ? zoneColor.Interval
    : kind === "Race" ? "var(--race-color)" : kind === "Strength" ? zoneColor.Rest : zoneColor.Easy;
  const spanLabel = (span: Span) => `${span.kind === "Illness" ? "Sick" : span.kind === "Injury" ? "Injured" : span.kind}${span.note ? ` · ${span.note}` : ""}`;
  const dayMonth = (day: Day) => `${weekdays[weekday(day)]} ${shortDate(day)}`;
  const offTarget = (run?: Run) => run?.paceMiss ? `${Math.round(Math.abs(run.paceMiss) / (units === "Miles" ? 1 : 1.609344))} s/${unitLabel(units)} ${run.paceMiss < 0 ? "fast" : "slow"}` : undefined;
  const meta = (e: Entry) => e.status === "Missed" ? "missed" : e.workout?.kind === "Strength" ? duration(e.workout.minutes)
    : e.run ? distance(e.run.miles, units) : e.workout ? distance(e.workout.miles, units) : "";
  const spokenHead = (e: Entry) => [dayMonth(e.day), kindLabel(e) !== e.title ? kindLabel(e) : undefined].filter(Boolean).join(", ");
  const spokenTail = (e: Entry) => [e.status === "Missed" ? undefined : e.status === "Not in the plan" ? "done, not in the plan" : e.status.toLowerCase(),
    offTarget(e.run) ? `off target, ${offTarget(e.run)}` : undefined, restricted(e.day) && e.workout ? "on a restricted day" : undefined,
    selected === e.key ? "selected" : undefined].filter(Boolean).join(", ");
  const dayAction = (day: Day) => ["Mark time off", dayMonth(day), day === today ? "today" : undefined, marked(day) ? "marked" : undefined]
    .filter(Boolean).join(", ");

  function chooseMonth(count: number) {
    month = stepMonth(month, count);
    dragRange = undefined;
  }
  function goToday() {
    month = monthStart(today);
    dragRange = undefined;
    const list = agenda;
    requestAnimationFrame(() => list?.querySelector(`[data-day="${today}"]`)?.scrollIntoView({ block: "start" }));
  }
  function shortcut(event: KeyboardEvent) {
    if (!shortcuts || event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey
      || document.querySelector("dialog[open]") || (event.target instanceof HTMLElement &&
      event.target.closest("input, textarea, select, [contenteditable]"))) return;
    if (event.key === "Escape" && (selected || editor)) { selected = ""; editor = undefined; }
    else if (event.key === "ArrowLeft") chooseMonth(-1);
    else if (event.key === "ArrowRight") chooseMonth(1);
    else if (event.key.toLowerCase() === "t") goToday();
    else return;
    event.preventDefault();
  }
  function openEntry(key: string) {
    if (performance.now() < ignoreClickUntil) return;
    if (selected !== key) { form = undefined; moved = ""; }
    selected = key;
    editor = undefined;
    showText = false;
    receipt = "";
    error = "";
  }
  function move(id: string, day: Day) {
    error = "";
    try {
      const checked = services.reviewMove(id, day);
      if (checked.workout.day === day) { error = "Choose a different date."; return; }
      review = checked;
      selected = id;
      moved = "";
      editor = undefined;
      deviation = false;
      reason = "";
      form = "move";
    } catch (e) { error = (e as Error).message; }
  }
  function draggable(key?: string) {
    if (!key) return true;
    const item = entries.find(e => e.key === key);
    const owner = item?.workout?.planId ? session.athlete.plans.find(p => p.id === item.workout?.planId) : undefined;
    return !!item?.workout && item.status !== "Done" && !owner?.unknownMethod;
  }
  function pointerDown(event: PointerEvent, day: Day, key?: string) {
    if (!canEdit || !draggable(key) || !event.isPrimary || event.button !== 0 || !(event.currentTarget instanceof HTMLElement)) return;
    const current = { id: event.pointerId, x: event.clientX, y: event.clientY, start: day, workout: key, active: false,
      timer: undefined as ReturnType<typeof setTimeout> | undefined };
    gesture = current;
    event.currentTarget.setPointerCapture(event.pointerId);
    if (event.pointerType === "touch") current.timer = setTimeout(() => {
      if (gesture === current) { current.active = true; hover = day; }
    }, 350);
  }
  function pointerMove(event: PointerEvent) {
    if (!gesture || gesture.id !== event.pointerId) return;
    if (!gesture.active && Math.hypot(event.clientX - gesture.x, event.clientY - gesture.y) > 6) {
      if (event.pointerType === "touch") { clearGesture(); return; }
      gesture.active = true;
    }
    if (!gesture.active) return;
    hover = hitDay(event) ?? hover;
    if (!gesture.workout && hover) dragRange = hover < gesture.start ? { start: hover, end: gesture.start } : { start: gesture.start, end: hover };
  }
  function hitDay(event: PointerEvent) {
    const value = document.elementFromPoint(event.clientX, event.clientY)?.closest("[data-day]")?.getAttribute("data-day");
    return value ? parseDay(value) : null;
  }
  function clearGesture() {
    clearTimeout(gesture?.timer);
    gesture = undefined;
    hover = undefined;
    dragRange = undefined;
  }
  function pointerUp(event: PointerEvent) {
    if (gesture?.id !== event.pointerId) return;
    const { start, workout: id, active } = gesture;
    const day = hitDay(event) ?? hover;
    clearGesture();
    if (!active || !day) return;
    ignoreClickUntil = performance.now() + 250;
    if (id) { if (day !== start) move(id, day); }
    else openEditor(undefined, day < start ? day : start, day < start ? start : day);
  }
  function openEditor(span?: Span, start: Day = today, end: Day = start) {
    if (!canEdit) return;
    editor = { span, start, end };
    selected = "";
    receipt = "";
  }
  function clickDay(event: MouseEvent, day: Day) {
    if (performance.now() < ignoreClickUntil) return;
    if (event.target instanceof HTMLElement && event.target.closest("button:not(.date-number), a")) return;
    openEditor(undefined, day);
  }
  async function change(action: () => Promise<void>, success: string) {
    error = "";
    try { await action(); receipt = success; form = undefined; }
    catch (e) { error = (e as Error).message; }
  }
  function saveMove() {
    if (!review) return;
    const value = review;
    error = "";
    services.moveWorkout(value, deviation ? reason.trim() : undefined)
      .then(() => { form = undefined; moved = value.workout.id; selected = value.workout.id; })
      .catch((e: Error) => error = e.message);
  }
  $effect(() => {
    const day = parseDay(target);
    if (form === "date" && day && entry?.workout && day !== entry.workout.day) untrack(() => move(entry.workout!.id, day));
  });
  function remove(item: Workout) {
    void change(async () => { await services.deleteWorkout(item.id); selected = ""; }, "Workout deleted.");
  }
  const weekMiles = (monday: Day, without?: string, moving?: MoveReview) => workouts.reduce((n, w) => {
    if (w.id === without) return n;
    const day = !moving ? w.day : w.id === moving.workout.id ? moving.target : w.id === moving.swap?.id ? moving.workout.day : w.day;
    return weekStart(day) === monday ? n + w.miles : n;
  }, 0);
  const volumeLine = (monday: Day, before: number, after: number) => `Week of ${dayMonth(monday)}: ${distance(before, units)} → ${distance(after, units)}`;
  const weekVolumes = (value: MoveReview) => [...new Set([weekStart(value.workout.day), weekStart(value.target)])]
    .map(monday => volumeLine(monday, weekMiles(monday), weekMiles(monday, undefined, value)));
  const moveFirst = $derived(today);
  const moveLast = $derived(!entry?.workout?.planId ? addDays(today, 366)
    : workouts.filter(w => w.planId === entry?.workout?.planId).reduce((last, w) => w.day > last ? w.day : last, today));
  const moveSpan = (day: Day) => entry?.workout?.planId ? dayMonth(day) : displayDate(day);
</script>

<svelte:window onkeydown={shortcut} onpointermove={pointerMove} onpointerup={pointerUp} onpointercancel={clearGesture} />

{#snippet monthControls()}
  <button class="icon" aria-label="Previous month" title="Previous month" onclick={() => chooseMonth(-1)}><Icon name="Previous" /></button>
  <button class="icon" aria-label="Next month" title="Next month" onclick={() => chooseMonth(1)}><Icon name="Next" /></button>
  <button class="today-button" onclick={goToday}>Today</button>
{/snippet}
{#snippet planPicker()}
  <label class="plan-picker"><span>Plan</span>
    <select value={planId} onchange={(e) => { folder = e.currentTarget.value; selected = ""; }}>
      <option value="none">No plan</option>
      {#each session.athlete.plans as item (item.id)}<option value={item.id}>{item.name}{item.unknownMethod ? "" : ` · ${item.request.method}`}{item.id === session.athlete.appliedPlanId ? "" : " · Not applied"}</option>{/each}
    </select>
  </label>
{/snippet}

<div class="row calendar-legend">
  {#each [["Easy", zoneColor.Easy], ["Marathon", zoneColor.Marathon], ["Sub-threshold", zoneColor["Sub-threshold"]], ["Threshold", zoneColor.Threshold], ["Interval", zoneColor.Interval], ["Repetition", zoneColor.Repetition], ["Race", "var(--race-color)"]] as [name, color] (name)}
    <span><i style:background={color}></i>{name}</span>
  {/each}
  <small class="legend-note">Tinted = done · outlined = planned · dashed = missed</small>
</div>
{#if recovery}<Recovery {recovery} {locked} {services} />{/if}
{#if receipt}<p class="notice" role="status">{receipt}</p>{/if}
{#if error && !form}<p class="notice error" role="alert">{error}</p>{/if}

{#snippet chip(item: Entry, phone: boolean)}
  {const off = $derived(offTarget(item.run))}
  <button class={["chip", item.status === "Done" || item.status === "Not in the plan" ? "done" : item.status === "Missed" ? "missed" : "planned",
    { dimmed: restricted(item.day) && !!item.workout && item.status !== "Done" }]}
    style:--kind={kindColor(item.kind)} aria-pressed={selected === item.key}
    title={[kindLabel(item), item.title, off].filter(Boolean).join(" · ")}
    onclick={() => openEntry(item.key)} onpointerdown={(e) => pointerDown(e, item.day, item.workout ? item.key : "run")}>
    <span class="chip-dot" aria-hidden="true"></span>
    <span class="chip-text">
      <span class="chip-title">{item.title}<span class="sr-only">, {spokenHead(item)},</span></span>
      <span class="chip-meta"><span class="numeric">{meta(item)}</span>{#if spokenTail(item)}<span class="sr-only">, {spokenTail(item)}</span>{/if}
        {#if item.status === "Done" || item.status === "Not in the plan"}<span class="check"><Icon name="Check" /></span>{/if}
        {#if off}<span class="warn"><Icon name="Warning" /></span>{/if}</span>
    </span>
  </button>
{/snippet}

{#snippet spanBars(entry: typeof dates[number])}
  {#each entry.spans as item (item.id)}
    {const starts = $derived(item.start === entry.day)}
    {const ends = $derived(item.end === entry.day)}
    <button class={["span", { starts, ends, hatched: item.kind === "Away" }]} data-kind={item.kind}
      aria-label={`${spanLabel(item)}, ${dayMonth(item.start)} – ${dayMonth(item.end)}${item.availability === "Limited" ? `, limited${item.cap ? ` to ${item.cap} min` : ""}` : ""}`}
      title={`${spanLabel(item)} · ${dayMonth(item.start)} – ${dayMonth(item.end)}`}
      onclick={() => openEditor(item, item.start, item.end)} disabled={!canEdit}>
      {#if starts || weekday(entry.day) === 0}{spanLabel(item)}{/if}
    </button>
  {/each}
{/snippet}

{#snippet weekFigure(week: typeof weeks[number])}
  {const showDone = $derived(week.done > 0 || week.planned === 0)}
  <span class="week-figure"><strong>{(showDone ? week.done : week.planned).toFixed(1)}</strong>
    <small>{showDone && week.planned > 0 ? ` / ${week.planned.toFixed(1)} ${unitLabel(units)}` : showDone ? ` ${unitLabel(units)}` : ` ${unitLabel(units)} planned`}</small></span>
{/snippet}

<div class={["calendar-layout", { "has-drawer": !!entry || !!editor }]}>
  <div class="calendar-grid" aria-label="Month calendar">
    {#each [...weekdays, "Week"] as label (label)}<div class="calendar-column caption">{label}</div>{/each}
    {#each weeks as week (week.key)}
      <div class="week-strip">
        <span class="caption">{shortDate(week.key)}</span>{@render weekFigure(week)}
        {#if week.planned > 0}<span class="thin"><span style:width={`${Math.min(100, week.done / week.planned * 100)}%`}></span></span>{/if}
        {#if week.missed}<span class="tag">{week.missed} missed</span>{/if}
      </div>
      {#each week.days as day (day.day)}
        <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions -->
        <div class={{ "calendar-day": true, target: hover === day.day, marked: marked(day.day), today: day.day === today }} data-day={day.day}
          data-outside={!day.day.startsWith(month.slice(0, 7))} onclick={(e) => clickDay(e, day.day)} onpointerdown={(e) => {
            if (!(e.target instanceof HTMLElement) || !e.target.closest(".chip, .span")) pointerDown(e, day.day);
          }}>
          <button class="date-number" aria-label={dayAction(day.day)} aria-pressed={marked(day.day)} aria-current={day.day === today ? "date" : undefined}
            onclick={() => openEditor(undefined, day.day)} disabled={!canEdit}>{Number(day.day.slice(-2))}</button>
          {@render spanBars(day)}
          {#each day.entries as item (item.key)}{@render chip(item, false)}{/each}
        </div>
      {/each}
      <div class="week-volume">
        <p class="caption">{shortDate(week.key)}</p>
        {@render weekFigure(week)}
        {#if week.planned > 0}<span class="thin"><span style:width={`${Math.min(100, week.done / week.planned * 100)}%`}></span></span>{/if}
        {#if week.missed}<span><span class="tag">{week.missed} missed</span></span>{/if}
        {#if week.count}<small>{week.doneCount} of {week.count} done</small>
        {:else if !week.done}<small class="faint">Rest week</small>{/if}
      </div>
    {/each}
  </div>
  <div class="agenda stack" bind:this={agenda} aria-label="Calendar agenda">
    {#each weeks as week (week.key)}
      <section class="stack agenda-week">
        <div class="row agenda-head"><h3 class="caption">{shortDate(week.key)}</h3>{@render weekFigure(week)}
          {#if week.planned > 0}<span class="thin short"><span style:width={`${Math.min(100, week.done / week.planned * 100)}%`}></span></span>{/if}
          {#if week.missed}<span class="tag">{week.missed} missed</span>{:else if week.count}<small>{week.doneCount} of {week.count}</small>{/if}</div>
        {#each week.days as day (day.day)}
          <div class={{ "agenda-day": true, target: hover === day.day, marked: marked(day.day) }} data-day={day.day}>
            <button class="date-number agenda-date" aria-label={dayAction(day.day)} aria-current={day.day === today ? "date" : undefined}
              onclick={() => openEditor(undefined, day.day)} onpointerdown={(e) => pointerDown(e, day.day)} disabled={!canEdit}>
              {weekdays[weekday(day.day)]} {Number(day.day.slice(-2))}</button>
            <div class="stack agenda-items">
              {@render spanBars(day)}
              {#each day.entries as item (item.key)}{@render chip(item, true)}{/each}
              {#if !day.entries.length && !day.spans.length}<small class="muted">Rest</small>{/if}
            </div>
          </div>
        {/each}
      </section>
    {/each}
  </div>
  <aside class="card stack drawer" aria-label={editor ? "Time off" : "Workout details"} data-open={!!entry || !!editor}>
    {#if editor}
      <div class="row spread"><p class="caption">{editor.span ? "Edit time off" : "Add to calendar"}</p>
        <button class="ghost icon" aria-label="Close" onclick={() => editor = undefined}><Icon name="Close" /></button></div>
      {#key editor.span?.id}
        <SpanForm {services} span={editor.span} first={editor.start} last={editor.end} spans={session.athlete.spans} calendar
          initialKind="Holiday" close={() => editor = undefined} />
      {/key}
    {:else if entry}
      {const workout = $derived(entry.workout)}
      {const run = $derived(entry.run)}
      {const off = $derived(offTarget(run))}
      <div class="row spread drawer-head">
        <div><p class="caption">{dayMonth(entry.day)} · {kindLabel(entry)}</p><h2>{entry.title}</h2></div>
        <button class="ghost icon" aria-label="Close workout details" onclick={() => selected = ""}><Icon name="Close" /></button>
      </div>
      <div class="row tags">
        <span class={["tag", { good: entry.status === "Done", bad: entry.status === "Missed" }]}>{entry.status}</span>
        {#if off}<span class="tag warn-tag"><Icon name="Warning" /> {off}</span>{/if}
      </div>
      {#if workout && workout.kind !== "Strength" && workout.planId}<Profile kind={workout.kind} steps={workout.steps} />{/if}
      {#if workout?.steps?.length}
        <ul class="steps">{#each stepRows(workout.steps, units === "Kilometres") as row, i (i)}
          <li><span class="chip-dot" style:background={zoneColor[row.zone]}></span><span class="grow">{row.text}</span>
            {#if row.pace}<small class="numeric">{paceRange(row.pace, units)}</small>{/if}</li>
        {/each}</ul>
      {/if}
      {#if workout}
        {#if workout.steps?.length}
          <div><button class="ghost" aria-expanded={showText} onclick={() => showText = !showText}>{showText ? "Hide workout text" : "Show workout text"}</button></div>
          {#if showText}<p class="workout-text">{workout.notes || "No workout text."}</p>{/if}
        {:else}<p class="workout-text">{workout.notes || "No workout text."}</p>{/if}
      {/if}
      <table class="figures">
        <thead><tr><th></th><th scope="col" class="caption">Planned</th><th scope="col" class="caption">Done</th></tr></thead>
        <tbody>
          <tr><th scope="row">Distance</th><td class="numeric">{workout ? distance(workout.miles, units) : "–"}</td><td class="numeric">{run ? distance(run.miles, units) : "–"}</td></tr>
          {#if workout?.planId || run}
            <tr><th scope="row">Time</th><td class="numeric">{workout?.planId ? duration(workout.minutes) : "–"}</td><td class="numeric">{run ? `${duration(run.minutes)} elapsed` : "–"}</td></tr>
          {/if}
          {#if run}
            <tr><th scope="row">Pace</th><td class="numeric">–</td><td class="numeric">{run.pace ? `${paceValue(run.pace, units)} /${unitLabel(units)}` : "–"}</td></tr>
            <tr><th scope="row">Avg HR</th><td class="numeric">–</td><td class="numeric">{run.heartRate ? `${run.heartRate} bpm` : "–"}</td></tr>
          {/if}
        </tbody>
      </table>
      {#if entry.status === "Missed"}<p class="muted">Not completed by the end of its day.</p>{/if}
      {#if workout?.deviation}<p class="notice">Deviation accepted: {workout.deviation}</p>{/if}
      {#if run}<a class="ghost link" href={`https://intervals.icu/activities/${run.id}`} target="_blank" rel="noreferrer">Open in intervals.icu</a>{/if}
      {#if workout && (entry.status === "Planned" || entry.status === "Not applied") && workout.day >= today}
        {#if !workout.planId}<small>Calendar workout, not part of a plan</small>{/if}
        <hr />
        {#if form === "move" && review}
          <section class="stack edit-check" aria-label={review.swap ? "Swap" : "Move"}>
            <h3 class="caption">{review.swap ? "Swap" : "Move"}</h3>
            <p>{review.workout.title}: {dayMonth(review.workout.day)} → {dayMonth(review.target)}</p>
            {#if review.swap}<p>{review.swap.title}: {dayMonth(review.target)} → {dayMonth(review.workout.day)}</p>{/if}
            {#each weekVolumes(review) as line (line)}<small>{line}</small>{/each}
            {#if review.warnings.length}
              <ul class="warning">{#each review.warnings as warning (warning)}<li>{warning}</li>{/each}</ul>
              <label class="choice"><input type="checkbox" bind:checked={deviation} /> Accept deviation</label>
              <label class="field">Reason <textarea bind:value={reason} maxlength="200"></textarea><small>Why this move is right for you ({reason.length} of 200)</small></label>
            {:else}<p>No rule conflicts</p>{/if}
            {#if error}<p role="alert" class="error">{error}</p>{/if}
            <div class="row"><button class="primary" onclick={saveMove} disabled={!canEdit || (!!review.warnings.length && (!deviation || !reason.trim()))}>Save</button>
              <button class="ghost" onclick={() => form = undefined}>Cancel</button></div>
          </section>
        {:else if form === "date"}
          <div class="stack">
            <DateField label="Move to" bind:value={target} min={moveFirst} max={moveLast} openPicker={compact}
              help={`${dayMonth(moveFirst)} to ${dayMonth(moveLast)}`} refusal={(day) => day < today ? "Dates before today can't be changed." : `Choose a date from ${moveSpan(moveFirst)} to ${moveSpan(moveLast)}.`} />
            {#if error}<p role="alert" class="error">{error}</p>{/if}
            <div><button class="ghost" onclick={() => form = undefined}>Cancel</button></div>
          </div>
        {:else}
          <div><button disabled={!canChange} onclick={() => { target = workout.day; error = ""; form = "date"; }}><Icon name="Calendar" /> Move to…</button></div>
          {#if methodUnknown}<small>Choose this plan's method to move its workouts.</small>{/if}
        {/if}
        {#if form !== "move" && form !== "date"}
          <hr />
          {#if form === "delete"}
            <section class="stack edit-check" aria-label="Delete">
              <h3 class="caption">Delete</h3>
              <p>{workout.title}, {dayMonth(workout.day)}</p>
              <small>{workout.planId ? "Deletes it from your calendar and the plan. Can't be undone." : "Deletes it from your calendar. Can't be undone."}</small>
              {#if workout.planId}<small>{volumeLine(weekStart(workout.day), weekMiles(weekStart(workout.day)), weekMiles(weekStart(workout.day), workout.id))}</small>
                <p>No rule problems.</p>{/if}
              {#if error}<p role="alert" class="error">{error}</p>{/if}
              <div class="row"><button class="danger-filled" onclick={() => remove(workout)} disabled={!canEdit}>Delete</button>
                <button class="ghost" onclick={() => form = undefined}>Cancel</button></div>
            </section>
          {:else}
            <div><button class="danger-button" disabled={!canChange} onclick={() => { form = "delete"; error = ""; }}>Delete workout</button></div>
            {#if methodUnknown}<small>Choose this plan's method to delete its workouts.</small>{/if}
          {/if}
        {/if}
        {#if archived}<small>Apply this plan before editing its calendar workouts.</small>{/if}
      {/if}
      {#if moved === workout?.id}<p class="receipt" role="status"><Icon name="Check" /> Moved and verified.</p>{/if}
    {:else}
      <p class="caption">Workout</p><p class="muted">Select a workout to see its steps and how it went.</p>
    {/if}
  </aside>
</div>
{#if (entry || editor) && !wide}<button class="scrim" aria-label="Close details" tabindex="-1" onclick={() => { selected = ""; editor = undefined; }}></button>{/if}

<style>
  .edit-check p { margin: 0; }
  .danger-filled { background: var(--danger); border-color: var(--danger); color: var(--page); font-weight: 650; }
  .receipt { display: flex; align-items: center; gap: 6px; color: var(--good); margin: 0; }
  :global(.page-heading) .today-button { font-weight: 650; }
  .plan-picker { display: inline-flex; align-items: center; gap: 8px; border: 1px solid var(--border); border-radius: 9px; padding-left: 12px; background: var(--panel); }
  .plan-picker span { color: var(--secondary); }
  .plan-picker select { border: 0; background: transparent; font-weight: 600; padding-left: 0; }
  .calendar-legend { gap: 16px; font-size: .84rem; }
  .calendar-legend span { display: inline-flex; align-items: center; gap: 6px; }
  .calendar-legend i { width: 9px; height: 9px; border-radius: 2px; display: inline-block; }
  .legend-note { margin-left: 24px; }
  .calendar-layout { display: grid; grid-template-columns: minmax(0, 1fr) 300px; gap: var(--gap); align-items: start; }
  .calendar-grid { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)) minmax(0, 1.15fr); gap: 1px; border: 1px solid var(--border); border-radius: 14px; background: var(--border); overflow: hidden; }
  .calendar-column { background: var(--rail); padding: 8px; font-size: .72rem; }
  .week-strip { display: none; }
  .week-volume { background: var(--rail); padding: 10px; display: grid; align-content: start; gap: 6px; }
  .week-figure strong { font-size: 1rem; }
  .week-figure small { font-size: .75rem; }
  .thin { display: block; height: 4px; border-radius: 2px; background: var(--active); overflow: hidden; }
  .thin > span { display: block; height: 100%; background: var(--cyan); border-radius: 2px; }
  .thin.short { width: 90px; }
  .faint { opacity: .6; }
  .calendar-day { background: var(--panel); min-height: 112px; padding: 6px 5px; display: grid; align-content: start; gap: 4px; min-width: 0; cursor: default; }
  .calendar-day.today { background: color-mix(in srgb, var(--active) 70%, var(--panel)); }
  .calendar-day.target, .agenda-day.target { outline: 1px solid var(--accent); outline-offset: -1px; }
  .calendar-day.marked, .agenda-day.marked { background: color-mix(in srgb, var(--accent) 16%, var(--panel)); }
  .date-number { justify-self: start; min-height: 0; min-width: 24px; height: 24px; padding: 0 4px; border: 0; background: transparent; color: var(--secondary); font-size: .84rem; touch-action: none; border-radius: 12px; }
  .date-number:disabled { opacity: 1; }
  .date-number[aria-current] { background: var(--accent); color: var(--on-accent); font-weight: 700; }
  .chip { display: flex; align-items: start; gap: 6px; padding: 4px 6px; min-height: 0; text-align: left; min-width: 0; border-radius: 7px; border: 1px solid transparent; font-size: .8rem; touch-action: none; background: transparent; }
  .chip.planned { border-color: color-mix(in srgb, var(--kind) 60%, transparent); }
  .chip.done { background: color-mix(in srgb, var(--kind) 16%, transparent); }
  .chip.missed { border: 1px dashed var(--border); }
  .chip.missed .chip-title { text-decoration: line-through; color: var(--secondary); }
  .chip.missed .chip-dot { opacity: .45; }
  .chip.dimmed { opacity: .45; }
  .chip:hover:enabled { background: color-mix(in srgb, var(--kind) 10%, transparent); border-color: var(--kind); }
  .chip.done:hover:enabled { background: color-mix(in srgb, var(--kind) 22%, transparent); }
  .chip[aria-pressed="true"] { border: 2px solid var(--accent); padding: 3px 5px; }
  .chip-dot { flex: 0 0 7px; width: 7px; height: 7px; margin-top: 5px; border-radius: 2px; background: var(--kind); }
  .chip-text { display: grid; min-width: 0; flex: 1; }
  .chip-title { overflow-wrap: anywhere; display: -webkit-box; -webkit-line-clamp: 2; line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; line-height: 1.3; }
  .chip-meta { display: flex; align-items: center; gap: 4px; color: var(--secondary); font-size: .72rem; min-width: 0; }
  .chip-meta .numeric { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .check, .warn { display: inline-flex; flex: 0 0 auto; }
  .check :global(svg), .warn :global(svg) { width: 11px; height: 11px; }
  .check { color: var(--kind); }
  .warn, .warn-tag { color: var(--warning); }
  .span { min-height: 24px; padding: 3px 7px; border: 0; border-radius: 0; text-align: left; font-size: .8rem; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; margin-inline: -5px;
    background: color-mix(in srgb, var(--span, var(--away)) 32%, var(--panel)); color: var(--ink); }
  .span:disabled { opacity: 1; }
  .span.starts { border-top-left-radius: 7px; border-bottom-left-radius: 7px; margin-left: 0; }
  .span.ends { border-top-right-radius: 7px; border-bottom-right-radius: 7px; margin-right: 0; }
  .span.hatched { background-image: repeating-linear-gradient(-45deg, transparent 0 4px, color-mix(in srgb, var(--away) 45%, transparent) 4px 6px); }
  .span[data-kind="Illness"] { --span: var(--illness); }
  .span[data-kind="Injury"] { --span: var(--injury); }
  .drawer { position: sticky; top: 16px; }
  .drawer-head h2 { font-size: 1.25rem; }
  .tags .good { background: color-mix(in srgb, var(--good) 18%, var(--panel)); color: var(--good); }
  .warn-tag { display: inline-flex; align-items: center; gap: 4px; }
  .warn-tag :global(svg) { width: 12px; height: 12px; }
  .steps { list-style: none; margin: 0; padding: 10px 12px; display: grid; gap: 6px; border: 1px solid var(--border); border-radius: 10px; background: var(--rail); font-size: .84rem; }
  .steps li { display: flex; align-items: center; gap: 10px; }
  .steps .chip-dot { margin-top: 0; }
  .steps .grow { flex: 1; }
  .figures th, .figures td { padding: 8px 4px; }
  .figures td { text-align: right; }
  .figures th[scope="row"] { color: var(--ink); font-size: .95rem; }
  .link { text-decoration: none; font-weight: 600; padding: 6px 12px; color: var(--ink); }
  hr { width: 100%; border: 0; border-top: 1px solid var(--border); margin: 0; }
  .workout-text { white-space: pre-wrap; font-family: var(--mono); font-size: .84rem; }
  .agenda { display: none; }
  .scrim { display: none; }
  @media (max-width: 1179px) {
    .calendar-layout { grid-template-columns: 1fr; }
    .calendar-grid { grid-template-columns: repeat(7, minmax(0, 1fr)); }
    .calendar-column:nth-child(8), .week-volume { display: none; }
    .week-strip { grid-column: 1 / -1; display: flex; align-items: center; gap: 14px; background: var(--rail); padding: 7px 10px; }
    .drawer[data-open="false"] { display: none; }
    .drawer[data-open="true"] { position: fixed; z-index: 2; top: 72px; right: 16px; width: min(300px, calc(100% - 32px)); max-height: calc(100dvh - 90px); overflow: auto; box-shadow: 0 12px 40px #0008; }
    .scrim, .scrim:hover:not(:disabled) { display: block; position: fixed; inset: 0; z-index: 1; background: #05050c66; border: 0; border-radius: 0; }
    .legend-note { display: none; }
  }
  @media (max-width: 599px) {
    .calendar-grid { display: none; }
    .agenda { display: grid; gap: 14px; }
    .agenda-head { gap: 10px; }
    .agenda-day { display: grid; grid-template-columns: 4.2em minmax(0, 1fr); gap: 8px; border-top: 1px solid var(--border); padding-top: 8px; scroll-margin-top: 65px; }
    .agenda-date { font-family: var(--mono); font-size: .8rem; text-transform: uppercase; height: auto; align-self: start; }
    .agenda-items { gap: 6px; }
    .agenda-day .chip { min-height: 44px; align-items: center; }
    .calendar-legend { display: none; }
    .drawer[data-open="true"] { inset: auto 0 0 0; top: auto; width: 100%; max-height: 85dvh; border-radius: 16px 16px 0 0; }
  }
</style>
