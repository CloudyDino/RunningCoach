<script lang="ts">
  import { onDestroy } from "svelte";
  import DateField from "../components/DateField.svelte";
  import Icon from "../components/Icon.svelte";
  import Modal from "../components/Modal.svelte";
  import Profile from "../components/Profile.svelte";
  import Recovery from "../components/Recovery.svelte";
  import SpanForm from "../components/SpanForm.svelte";
  import { addDays, displayDate, monthGrid, monthLabel, monthStart, parseDay, shortDate, stepMonth, today, weekdays, weekStart } from "../dates";
  import type { Day } from "../dates";
  import { distance, distanceIn, duration, inMiles, unitLabel } from "../format";
  import { affectedBy } from "../services/fixtures";
  import type { AppState, MoveReview, Services, Span, Workout } from "../services/types";

  let { session, services, shortcuts }: { session: AppState; services: Services; shortcuts: boolean } = $props();
  let month = $state(monthStart(today));
  let folder = $state("");
  let selected = $state("");
  let target = $state<string>(today);
  let form = $state<"date" | "move" | "delete" | "span" | "workout">();
  let span = $state<Span>();
  let range = $state<{ start: Day; end: Day }>();
  let edit = $state<Workout>();
  let editDate = $state<string>(today);
  let editDistance = $state(0);
  let review = $state.raw<MoveReview>();
  let undo = $state.raw<Workout>();
  let deviation = $state(false);
  let reason = $state("");
  let receipt = $state("");
  let error = $state("");
  let gesture: { id: number; x: number; y: number; start: Day; workout?: string; active: boolean; timer?: ReturnType<typeof setTimeout> } | undefined;
  let hover = $state<Day>();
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
  const workout = $derived(workouts.find(w => w.id === selected));
  const completed = $derived(new Map(session.athlete.runs.flatMap(run => run.workoutId ? [[run.workoutId, run]] as const : [])));
  const done = $derived(workout && completed.get(workout.id));
  const workoutStatus = (item: Workout) => archived ? "Not applied" : completed.has(item.id) ? "Done"
    : item.day < today ? "Missed" : item.planId ? "Planned" : "Calendar workout";
  const dates = $derived(monthGrid(month).map(day => ({
    day, entries: workouts.filter(w => w.day === day),
    spans: session.athlete.spans.filter(s => affectedBy(s, day)),
  })));
  const weeks = $derived(Array.from({ length: dates.length / 7 }, (_, index) => {
    const days = dates.slice(index * 7, index * 7 + 7);
    const entries = days.flatMap(entry => entry.entries);
    return { days, key: days[0].day, total: entries.reduce((sum, w) => sum + w.miles, 0), count: entries.length };
  }));
  const recovery = $derived(session.athlete.recovery.find(r => r.kind === "Calendar"));
  const canEdit = $derived(!locked && !archived && !recovery);
  const kinds: Workout["kind"][] = ["Easy", "Long", "Threshold", "Intervals", "Race", "Strength"];
  const screenTitle = $derived(monthLabel(month));
  onDestroy(() => clearTimeout(gesture?.timer));

  function chooseMonth(count: number) {
    month = stepMonth(month, count);
    selected = "";
    range = undefined;
  }
  function goToday() {
    month = monthStart(today);
    range = undefined;
    const list = agenda;
    requestAnimationFrame(() => list?.querySelector(`[data-day="${today}"]`)?.scrollIntoView({ block: "start" }));
  }
  function shortcut(event: KeyboardEvent) {
    if (!shortcuts || event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey
      || document.querySelector("dialog[open]") || (event.target instanceof HTMLElement &&
      event.target.closest("input, textarea, select, [contenteditable]"))) return;
    if (event.key === "Escape" && selected) selected = "";
    else if (event.key === "ArrowLeft") chooseMonth(-1);
    else if (event.key === "ArrowRight") chooseMonth(1);
    else if (event.key.toLowerCase() === "t") goToday();
    else return;
    event.preventDefault();
  }
  function openWorkout(id: string) {
    if (performance.now() < ignoreClickUntil) return;
    selected = id;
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
      deviation = false;
      reason = "";
      form = "move";
    } catch (e) { error = (e as Error).message; }
  }
  function pointerDown(event: PointerEvent, day: Day, id?: string) {
    if (!canEdit || (id && completed.has(id)) || !event.isPrimary || event.button !== 0 ||
      !(event.currentTarget instanceof HTMLElement)) return;
    const current = { id: event.pointerId, x: event.clientX, y: event.clientY, start: day, workout: id, active: false,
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
    if (gesture.active) hover = hitDay(event) ?? hover;
  }
  function hitDay(event: PointerEvent) {
    const value = document.elementFromPoint(event.clientX, event.clientY)?.closest("[data-day]")?.getAttribute("data-day");
    return value ? parseDay(value) : null;
  }
  function clearGesture() {
    clearTimeout(gesture?.timer);
    gesture = undefined;
    hover = undefined;
  }
  function pointerUp(event: PointerEvent) {
    if (gesture?.id !== event.pointerId) return;
    const { start, workout: id, active } = gesture;
    const day = hitDay(event) ?? hover;
    clearGesture();
    if (!active || !day) return;
    ignoreClickUntil = performance.now() + 250;
    if (id) { if (day !== start) move(id, day); }
    else openSpan(undefined, day < start ? day : start, day < start ? start : day);
  }
  function openSpan(item?: Span, first = today, last = first) {
    span = item;
    range = { start: first, end: last };
    form = "span";
  }
  function clickDay(day: Day) {
    if (performance.now() >= ignoreClickUntil) openSpan(undefined, day);
  }
  function openEdit(item?: Workout) {
    edit = item ? { ...item } : { id: "", day: today, title: "", kind: "Easy", miles: 0, minutes: 0, notes: "" };
    editDate = edit.day;
    editDistance = distanceIn(edit.miles, units);
    error = "";
    form = "workout";
  }
  async function change(action: () => Promise<void>, success: string) {
    error = "";
    try { await action(); receipt = success; form = undefined; }
    catch (e) { error = (e as Error).message; }
  }
  function saveMove() {
    if (!review) return;
    const value = review;
    void change(() => services.moveWorkout(value, deviation ? reason.trim() : undefined),
      value.warnings.length && deviation ? `Moved and verified. Deviation accepted: ${reason.trim()}` : "Moved and verified.");
  }
  function remove(item: Workout) {
    void change(async () => { undo = await services.deleteWorkout(item.id); selected = ""; }, "Workout deleted.");
  }
  function undoDelete() {
    if (!undo) return;
    const item = undo;
    void change(async () => { await services.restoreWorkout(item); undo = undefined; selected = item.id; }, "Workout restored.");
  }
</script>

<svelte:window onkeydown={shortcut} onpointermove={pointerMove} onpointerup={pointerUp} onpointercancel={clearGesture} />

<div class="row calendar-top">
  <h2 class="grow">{screenTitle}</h2>
  <button aria-label="Previous month" title="Previous month" onclick={() => chooseMonth(-1)}>‹</button>
  <button aria-label="Next month" title="Next month" onclick={() => chooseMonth(1)}>›</button>
  <button onclick={goToday}>Today</button>
  <label class="row">Plan
    <select value={planId} onchange={(e) => { folder = e.currentTarget.value; selected = ""; }}>
      <option value="none">No plan</option>
      {#each session.athlete.plans as plan (plan.id)}<option value={plan.id}>{plan.name}{plan.id === session.athlete.appliedPlanId ? " · Applied" : ""}</option>{/each}
    </select>
  </label>
  <button onclick={() => openSpan()} disabled={!canEdit}>Add time off</button>
  <button onclick={() => openEdit()} disabled={!canEdit}>Add workout</button>
</div>
<div class="row muted calendar-legend">
  {#each [["Easy", "Easy"], ["Marathon", "Long"], ["Sub-threshold", "Sub-threshold"], ["Threshold", "Threshold"], ["Interval", "Intervals"], ["Repetition", "Repetition"], ["Race", "Race"]] as [name, kind]}
    <span><i data-kind={kind}></i>{name}</span>
  {/each}
  <small>Tinted = done · outlined = planned · dashed = missed</small>
</div>
{#if recovery}<Recovery {recovery} {locked} {services} />{/if}
{#if receipt}<div class="notice row"><p role="status">{receipt}</p>{#if undo}<button onclick={undoDelete} disabled={!canEdit}>Undo</button>{/if}</div>{/if}
{#if error && !form}<p class="notice error" role="alert">{error}</p>{/if}

{#snippet dayBody(entry: typeof dates[number], phone = false)}
  <button class={["ghost date-number", { "agenda-date": phone }]} aria-label={`Add time off for ${displayDate(entry.day)}`} aria-current={entry.day === today ? "date" : undefined}
    onclick={() => clickDay(entry.day)} onpointerdown={(e) => pointerDown(e, entry.day)} disabled={!canEdit}>
    {phone ? displayDate(entry.day) : Number(entry.day.slice(-2))}
  </button>
  {#each entry.spans as item (item.id)}
    <button class="span" data-kind={item.kind} title={`${item.kind} · ${item.note || item.availability}`}
      onclick={() => openSpan(item, item.start, item.end)} disabled={!canEdit}>
      {item.kind}{item.note ? ` · ${item.note}` : ""}{item.availability === "Limited" ? ` · Limited${item.cap ? ` ≤ ${item.cap} min` : ""}` : ""}
    </button>
  {/each}
  {#each entry.entries as item (item.id)}
    <button class="workout" data-kind={item.kind} data-status={workoutStatus(item)} aria-pressed={selected === item.id}
      aria-describedby={`${phone ? "agenda" : "grid"}-status-${item.id}`} title={item.title}
      onclick={() => openWorkout(item.id)} onpointerdown={(e) => pointerDown(e, entry.day, item.id)}>
      <span class="workout-title">{item.title}</span>
      <small class="numeric">{item.kind === "Strength" ? duration(item.minutes) : distance(item.miles, units)}</small>
      <span id={`${phone ? "agenda" : "grid"}-status-${item.id}`} hidden>{workoutStatus(item)}</span>
    </button>
  {/each}
{/snippet}

<div class="calendar-layout">
  <div class="calendar-grid" aria-label="Month calendar">
    {#each [...weekdays, "Week"] as label}<div class="calendar-column caption">{label}</div>{/each}
    {#each weeks as week (week.key)}
      {#each week.days as entry (entry.day)}
        <div class={{ "calendar-day": true, target: hover === entry.day }} data-day={entry.day} data-outside={!entry.day.startsWith(month.slice(0, 7))}>
          {@render dayBody(entry)}
        </div>
      {/each}
      <div class="week-volume">
        <p class="caption">{shortDate(week.key)}</p>
        <strong>{distance(week.total, units)}</strong> <small>planned</small>
        <small>{week.count} {week.count === 1 ? "workout" : "workouts"}</small>
      </div>
    {/each}
  </div>
  <div class="agenda stack" bind:this={agenda} aria-label="Calendar agenda">
    {#each weeks as week (week.key)}
      <section class="card stack">
        <div class="row spread"><h3>Week of {shortDate(week.key)}</h3><span class="numeric">{distance(week.total, units)}</span></div>
        {#each week.days as entry (entry.day)}
          <div class={{ "agenda-day": true, target: hover === entry.day }} data-day={entry.day}>
            {@render dayBody(entry, true)}
            {#if !entry.entries.length && !entry.spans.length}<small>Rest</small>{/if}
          </div>
        {/each}
      </section>
    {/each}
  </div>
  <aside class="card stack drawer" aria-label="Workout details" data-open={!!workout}>
    {#if workout}
      <div class="row spread">
        <div><p class="caption">{displayDate(workout.day)} · {workout.kind}</p><h2>{workout.title}</h2></div>
        <button class="ghost" aria-label="Close workout details" onclick={() => selected = ""}><Icon name="Close" /></button>
      </div>
      <div><span class="tag">{workoutStatus(workout)}</span></div>
      {#if workout.kind !== "Strength"}<Profile kind={workout.kind} />{/if}
      <details><summary>Show workout text</summary><p class="workout-text">{workout.notes || "No workout text."}</p></details>
      <table>
        <thead><tr><th></th><th scope="col">Planned</th><th scope="col">Done</th></tr></thead>
        <tbody>
          <tr><th scope="row">Distance</th><td class="numeric">{distance(workout.miles, units)}</td><td class="numeric">{done ? distance(done.miles, units) : "–"}</td></tr>
          <tr><th scope="row">Time</th><td class="numeric">{duration(workout.minutes)}</td><td class="numeric">{done ? duration(done.minutes) : "–"}</td></tr>
        </tbody>
      </table>
      {#if workoutStatus(workout) === "Missed"}<p class="muted">Not completed by the end of its day.</p>{/if}
      {#if workout.deviation}<p class="notice">Deviation accepted: {workout.deviation}</p>{/if}
      <div class="row">
        <button disabled={!canEdit || !!done} onclick={() => { target = workout?.day ?? today; error = ""; form = "date"; }}>Move to…</button>
        {#if !workout.planId}<button disabled={!canEdit || !!done} onclick={() => openEdit(workout)}>Edit workout</button>{/if}
      </div>
      <div><button class="danger-button" disabled={!canEdit || !!done} onclick={() => { form = "delete"; error = ""; }}>Delete workout</button></div>
      {#if archived}<small>Apply this plan before editing its calendar workouts.</small>{/if}
    {:else}
      <p class="caption">Workout</p><p class="muted">Select a workout to see its steps and how it went.</p>
    {/if}
  </aside>
</div>

{#if form === "date" && workout}
  <Modal title="Move to…" close={() => form = undefined}>
    <form class="stack" onsubmit={(e) => { e.preventDefault(); const day = parseDay(target); if (day && workout) move(workout.id, day); }}>
      <DateField label="Move to" bind:value={target} />
      {#if error}<p role="alert" class="error">{error}</p>{/if}
      <div><button class="primary">Review move</button></div>
    </form>
  </Modal>
{:else if form === "move" && review}
  <Modal title={review.swap ? "Swap" : "Move"} close={() => form = undefined}>
    <p>{review.workout.title}: {displayDate(review.workout.day)} → {displayDate(review.target)}</p>
    {#if review.swap}<p>{review.swap.title}: {displayDate(review.target)} → {displayDate(review.workout.day)}</p>{/if}
    {#if review.warnings.length}
      <ul class="warning">{#each review.warnings as warning}<li>{warning}</li>{/each}</ul>
      <label class="choice"><input type="checkbox" bind:checked={deviation} /> Accept deviation</label>
      {#if deviation}<label class="field">Reason <textarea bind:value={reason} maxlength="200"></textarea><small>Why this move is right for you ({reason.length} of 200)</small></label>{/if}
    {:else}<p class="success">No rule conflicts</p>{/if}
    {#if error}<p role="alert" class="error">{error}</p>{/if}
    <div class="row"><button class="primary" onclick={saveMove} disabled={!canEdit || (!!review.warnings.length && (!deviation || !reason.trim()))}>Save</button>
      <button class="ghost" onclick={() => form = undefined}>Cancel</button></div>
  </Modal>
{:else if form === "delete" && workout}
  <Modal title="Delete workout" close={() => form = undefined}>
    <p>{workout.title}, {displayDate(workout.day)}</p>
    <p class="muted">Deletes it from your calendar.</p>
    <p class="muted">Week of {shortDate(weekStart(workout.day))}: {distance(workouts.filter(w => weekStart(w.day) === weekStart(workout.day)).reduce((n, w) => n + w.miles, 0), units)}
      → {distance(workouts.filter(w => w.id !== workout?.id && weekStart(w.day) === weekStart(workout?.day ?? today)).reduce((n, w) => n + w.miles, 0), units)}</p>
    {#if error}<p role="alert" class="error">{error}</p>{/if}
    <div class="row"><button class="danger-button" onclick={() => workout && remove(workout)} disabled={!canEdit}>Delete</button>
      <button class="ghost" onclick={() => form = undefined}>Cancel</button></div>
  </Modal>
{:else if form === "span" && range}
  <Modal title={span ? "Edit time off" : "Add to calendar"} close={() => form = undefined}>
    <SpanForm {services} {span} first={range.start} last={range.end} spans={session.athlete.spans} close={() => form = undefined} />
  </Modal>
{:else if form === "workout" && edit}
  <Modal title={edit.id ? "Edit workout" : "Add workout"} close={() => form = undefined}>
    <form class="stack" onsubmit={(e) => {
      e.preventDefault();
      const draft = edit;
      const day = parseDay(editDate);
      if (draft && day) void change(() => services.saveWorkout({ ...draft, day, miles: inMiles(editDistance, units) }), "Workout saved.");
    }}>
      <label class="field">Workout name <input bind:value={edit.title} required /></label>
      <DateField label="Date" bind:value={editDate} />
      <label class="field">Type <select bind:value={edit.kind}>{#each kinds as kind}<option>{kind}</option>{/each}</select></label>
      <label class="field">Distance ({unitLabel(units)}) <input type="number" min="0" step="0.1" bind:value={editDistance} required /></label>
      <label class="field">Duration (min) <input type="number" min="0" bind:value={edit.minutes} required /></label>
      <label class="field">Workout text <textarea bind:value={edit.notes}></textarea></label>
      {#if error}<p role="alert" class="error">{error}</p>{/if}
      <div><button class="primary" disabled={!canEdit}>Save</button></div>
    </form>
  </Modal>
{/if}

<style>
  .calendar-top .grow { margin-right: auto; }
  .calendar-legend { gap: 14px; font-size: .85rem; }
  .calendar-legend span { display: inline-flex; align-items: center; gap: 5px; }
  i, .workout-title::before { width: 8px; height: 8px; background: var(--kind, var(--cyan)); border-radius: 2px; display: inline-block; }
  [data-kind="Long"] { --kind: var(--good); }
  [data-kind="Sub-threshold"] { --kind: var(--warning); }
  [data-kind="Threshold"] { --kind: var(--tempo); }
  [data-kind="Intervals"] { --kind: var(--pink); }
  [data-kind="Race"] { --kind: var(--race-color); }
  [data-kind="Repetition"] { --kind: var(--accent); }
  [data-kind="Away"], [data-kind="Holiday"] { --kind: var(--away); }
  [data-kind="Injury"] { --kind: var(--injury); }
  [data-kind="Illness"] { --kind: var(--illness); }
  .calendar-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(240px, 26%); gap: var(--gap); align-items: start; }
  .calendar-grid { display: grid; grid-template-columns: repeat(7, minmax(0, 1fr)) minmax(0, 1.1fr); gap: 1px; border: 1px solid var(--border); border-radius: 15px; background: var(--border); overflow: hidden; }
  .calendar-column, .week-volume { background: var(--rail); padding: 8px; }
  .calendar-day { background: var(--panel); min-height: 100px; padding: 4px; display: grid; align-content: start; gap: 3px; min-width: 0; }
  .calendar-day[data-outside="true"] { background: var(--rail); }
  .calendar-day.target, .agenda-day.target { background: var(--active); outline: 1px solid var(--accent); outline-offset: -1px; }
  .date-number { justify-self: start; min-height: 26px; padding: 0 5px; color: var(--secondary); touch-action: none; }
  .date-number[aria-current] { background: var(--accent); color: var(--on-accent); font-weight: 700; }
  .week-volume { display: grid; align-content: start; gap: 5px; }
  .workout, .span { min-height: 26px; padding: 4px 5px; text-align: left; min-width: 0; font-size: .84rem; }
  .workout { touch-action: none; border-color: color-mix(in srgb, var(--kind, var(--cyan)), var(--border)); display: grid; }
  .workout[data-status="Done"] { background: color-mix(in srgb, var(--kind, var(--cyan)) 16%, var(--panel)); }
  .workout[data-status="Missed"] { border-style: dashed; }
  .workout-title { overflow-wrap: anywhere; }
  .workout-title::before { content: ""; margin-right: 4px; }
  .workout[aria-pressed="true"] { outline: 1px solid var(--accent); outline-offset: -1px; }
  .span { background: color-mix(in srgb, var(--kind, var(--cyan)) 20%, var(--panel)); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; border: 0; border-radius: 4px; }
  .span[data-kind="Away"] { background-image: repeating-linear-gradient(45deg, transparent 0 5px, color-mix(in srgb, var(--away) 18%, transparent) 5px 7px); }
  .workout-text { white-space: pre-wrap; font-family: var(--mono); }
  .agenda { display: none; }
  @media (max-width: 1179px) {
    .calendar-layout { grid-template-columns: 1fr; }
    .drawer[data-open="false"] { display: none; }
    .drawer[data-open="true"] { grid-row: 1; }
  }
  @media (max-width: 599px) {
    .calendar-grid { display: none; }
    .agenda { display: grid; }
    .agenda-day { display: grid; gap: 5px; border-top: 1px solid var(--border); padding-top: 8px; scroll-margin-top: 65px; }
    .agenda-date { font-family: var(--mono); font-size: .84rem; text-transform: uppercase; }
    .agenda-day button { min-height: 44px; }
    .calendar-legend { display: none; }
  }
</style>
