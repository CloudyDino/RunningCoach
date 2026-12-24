<script lang="ts">
  import { onMount } from "svelte";
  import Icon from "../components/Icon.svelte";
  import Profile from "../components/Profile.svelte";
  import Recovery from "../components/Recovery.svelte";
  import { displayDate, monthLabel, monthStart, shortDate, stepMonth, weekday, weekdays } from "../dates";
  import type { Day } from "../dates";
  import { distance, duration, paceValue, paceRange, unitLabel } from "../format";
  import { usePageHeader } from "../header.svelte";
  import { projectCalendarRead } from "../services/calendarRead";
  import type { CalendarViewEntry, CalendarViewWeek } from "../services/calendarRead";
  import type { AppState, CalendarReadSpan, Services } from "../services/types";
  import { stepRows, zoneColor } from "../workoutSteps";

  let { session, services, shortcuts }: { session: AppState; services: Services; shortcuts: boolean } = $props();
  let wide = $state(!!media("(min-width: 1180px)")?.matches);
  let agenda = $state<HTMLElement>();
  let showText = $state(false);

  const calendar = $derived(session.calendar);
  const read = $derived(calendar.read);
  const view = $derived(read ? projectCalendarRead(read) : null);
  const today = $derived(view?.today ?? session.today);
  const units = $derived(session.preferences.units);
  const selection = $derived(view?.selection ?? null);
  const shownSelection = $derived(wide || view?.explicitSelection ? selection : null);
  const recovery = $derived(session.athlete.recovery.find(item => item.kind === "Calendar"));
  const month = $derived(view?.month ?? calendar.month);

  function media(query: string) {
    return typeof matchMedia === "function" ? matchMedia(query) : undefined;
  }

  onMount(() => {
    const queries = [
      [media("(min-width: 1180px)"), (value: boolean) => wide = value],
    ] as const;
    const stops = queries.map(([query, set]) => {
      const listener = (event: MediaQueryListEvent) => set(event.matches);
      query?.addEventListener("change", listener);
      return () => query?.removeEventListener("change", listener);
    });
    return () => stops.forEach(stop => stop());
  });

  usePageHeader(() => ({ title: monthLabel(month), leading: monthControls, actions: planPicker }));

  const kindLabel = (entry: CalendarViewEntry) => entry.race ? "Race"
    : entry.status === "NOTE" ? "Calendar note" : entry.status === "UNSHARED" ? "Activity"
    : entry.zone === "Marathon" ? "Marathon" : entry.zone === "Sub-threshold" ? "Sub-threshold"
    : entry.kind === "Threshold" ? "Threshold" : entry.kind === "Intervals" ? "Interval"
    : entry.kind === "Strength" ? "Workout" : entry.status === "UNPLANNED" ? "Run" : "Easy";
  const dayLabel = (day: Day) => `${weekdays[weekday(day)]} ${shortDate(day)}`;
  const offTarget = (entry: CalendarViewEntry) => entry.paceMissSecPerMi
    ? `${Math.round(Math.abs(entry.paceMissSecPerMi) / (units === "Miles" ? 1 : 1.609344))} s/${unitLabel(units)} ${entry.paceMissSecPerMi < 0 ? "fast" : "slow"}`
    : undefined;
  const meta = (entry: CalendarViewEntry) => {
    if (entry.activity?.miles !== null && entry.activity?.miles !== undefined) return distance(entry.activity.miles, units);
    if (entry.plannedMinutes !== null && entry.kind === "Strength") return duration(entry.plannedMinutes);
    return entry.plannedMiles === null ? "" : distance(entry.plannedMiles, units);
  };
  const figure = (miles: number) => distance(miles, units);
  const spanLabel = (span: CalendarReadSpan) => span.label;
  const spanKind = (span: CalendarReadSpan) => span.kind.toLowerCase();
  const chipSelected = (entry: CalendarViewEntry) => shownSelection?.kind === "entry" && shownSelection.entry.key === entry.key;
  const statusTone = (entry: CalendarViewEntry) => entry.status === "COMPLETED" || entry.status === "UNPLANNED" ? "done"
    : entry.status === "MISSED" ? "missed" : "planned";

  function select(key: string | null) {
    showText = false;
    void services.selectEntry(key);
  }
  async function goToday() {
    await services.showMonth(monthStart(today));
    requestAnimationFrame(() => agenda?.querySelector(`[data-day="${today}"]`)?.scrollIntoView({ block: "start" }));
  }
  function shortcut(event: KeyboardEvent) {
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey
      || document.querySelector("dialog[open]") || (event.target instanceof HTMLElement
        && event.target.closest("input, textarea, select, [contenteditable]"))) return;
    if (event.key === "Escape" && shownSelection && (shortcuts || !wide)) {
      select(null);
    } else if (!shortcuts) return;
    else if (event.key === "ArrowLeft") void services.showMonth(stepMonth(month, -1));
    else if (event.key === "ArrowRight") void services.showMonth(stepMonth(month, 1));
    else if (event.key.toLowerCase() === "t") void goToday();
    else return;
    event.preventDefault();
  }
</script>

<svelte:window onkeydown={shortcut} />

{#snippet monthControls()}
  <button class="icon" aria-label="Previous month" title="Previous month" onclick={() => services.showMonth(stepMonth(month, -1))}><Icon name="Previous" /></button>
  <button class="icon" aria-label="Next month" title="Next month" onclick={() => services.showMonth(stepMonth(month, 1))}><Icon name="Next" /></button>
  <button class="today-button" onclick={goToday}>Today</button>
{/snippet}

{#snippet planPicker()}
  <label class="plan-picker"><span>Plan</span>
    <select value={read?.selectedFolderId ?? ""} onchange={(event) => services.selectFolder(event.currentTarget.value)}>
      <option value="">No plan</option>
      {#each read?.folders ?? [] as folder (folder.id)}
        <option value={folder.id}>{folder.name}{folder.method ? ` · ${folder.method}` : ""}{folder.id === read?.appliedFolderId ? " · Applied" : " · Not applied"}</option>
      {/each}
    </select>
  </label>
{/snippet}

<div class="row calendar-legend">
  {#each [["Easy", zoneColor.Easy], ["Marathon", zoneColor.Marathon], ["Sub-threshold", zoneColor["Sub-threshold"]], ["Threshold", zoneColor.Threshold], ["Interval", zoneColor.Interval], ["Repetition", zoneColor.Repetition], ["Race", "var(--race-color)"]] as [name, color] (name)}
    <span><i style:background={color}></i>{name}</span>
  {/each}
  <small class="legend-note">Tinted = done · outlined = planned · dashed = missed</small>
</div>

{#if recovery}<Recovery {recovery} locked={!!session.lock} {services} />{/if}
{#if read?.loading}<p class="notice muted" role="status">Loading calendar…</p>{/if}
{#if read?.error}<div class="notice row" role="alert"><span>{read.error.message}</span><button onclick={() => services.refresh()}>Refresh calendar</button></div>{/if}
{#if read?.alignmentError}<p class="notice" role="status">{read.alignmentError}</p>{/if}
{#each read?.notices ?? [] as notice (notice.code)}
  <p class="notice" data-notice={notice.code} role="status">{notice.message}</p>
{/each}

{#snippet chip(entry: CalendarViewEntry)}
  <button class={["chip", statusTone(entry), { dimmed: entry.restricted, unplanned: entry.status === "UNPLANNED" }]}
    style:--kind={zoneColor[entry.zone]} aria-pressed={chipSelected(entry)}
    title={[kindLabel(entry), entry.title, offTarget(entry)].filter(Boolean).join(" · ")}
    onclick={() => select(entry.key)} disabled={!entry.key}>
    <span class="chip-dot" aria-hidden="true"></span>
    <span class="chip-text">
      <span class="chip-title">{entry.title}<span class="sr-only">, {dayLabel(entry.day)}, {kindLabel(entry)}</span></span>
      <span class="chip-meta">
        <span class="numeric">{meta(entry)}</span>
        <span class="sr-only">, {entry.statusLabel}{offTarget(entry) ? `, off target, ${offTarget(entry)}` : ""}{entry.restricted ? ", on a restricted day" : ""}</span>
        {#if entry.status === "COMPLETED" || entry.status === "UNPLANNED"}<span class="check"><Icon name="Check" /></span>{/if}
        {#if offTarget(entry)}<span class="warn"><Icon name="Warning" /></span>{/if}
      </span>
    </span>
  </button>
{/snippet}

{#snippet spanBars(day: CalendarViewWeek["days"][number])}
  {#each day.spans as span (span.key)}
    <button class={["span", { starts: span.starts, ends: span.ends, hatched: spanKind(span) === "away" }]}
      data-kind={spanKind(span)} aria-label={`${span.label}, ${span.dates}, ${span.availability}${span.capSec ? `, ${Math.round(span.capSec / 60)} min` : ""}`}
      title={`${span.label} · ${span.dates}`} onclick={() => select(span.key)}>
      {#if span.showsLabel}{spanLabel(span)}{/if}
    </button>
  {/each}
{/snippet}

{#snippet weekFigure(week: CalendarViewWeek)}
  {const showDone = $derived(week.doneMiles > 0 || week.planned === 0)}
  <span class="week-figure"><strong>{figure(showDone ? week.doneMiles : week.plannedMiles)}</strong>
    <small>{showDone && week.plannedMiles > 0 ? ` / ${figure(week.plannedMiles)}` : showDone ? "" : " planned"}</small>
  </span>
{/snippet}

{#if view}
  <div class={["calendar-layout", { "has-drawer": !!shownSelection }]}>
    <div class="calendar-grid" aria-label="Month calendar">
      {#each [...weekdays, "Week"] as label (label)}<div class="calendar-column caption">{label}</div>{/each}
      {#each view.weeks as week (week.start)}
        <div class="week-strip">
          <span class="caption">{shortDate(week.start)}–{shortDate(week.days.at(-1)!.day)}</span>{@render weekFigure(week)}
          {#if week.plannedMiles > 0}<span class="thin"><span style:width={`${Math.min(100, week.doneMiles / week.plannedMiles * 100)}%`}></span></span>{/if}
          {#if week.missed}<span class="tag">{week.missed} missed</span>{/if}
        </div>
        {#each week.days as day (day.day)}
          <div class={{ "calendar-day": true, today: day.today }} data-day={day.day} data-outside={day.outside}>
            <button class="date-number" disabled aria-label={day.today ? `${dayLabel(day.day)}, today` : dayLabel(day.day)}
              aria-current={day.today ? "date" : undefined}>{Number(day.day.slice(-2))}</button>
            {@render spanBars(day)}
            {#each day.entries as entry, index (`${entry.key ?? index}`)}{@render chip(entry)}{/each}
          </div>
        {/each}
        <div class="week-volume">
          <p class="caption">{shortDate(week.start)}</p>{@render weekFigure(week)}
          {#if week.plannedMiles > 0}<span class="thin"><span style:width={`${Math.min(100, week.doneMiles / week.plannedMiles * 100)}%`}></span></span>{/if}
          {#if week.missed}<span class="tag">{week.missed} missed</span>{/if}
          {#if week.planned}<small>{week.done} of {week.planned} done</small>{:else if !week.done}<small class="faint">Rest week</small>{/if}
        </div>
      {/each}
    </div>

    <div class="agenda stack" bind:this={agenda} aria-label="Calendar agenda">
      {#each view.weeks as week (week.start)}
        <section class="stack agenda-week" aria-label={`${displayDate(week.start)} week`}>
          <div class="row agenda-head">
            <h2 class="caption">{shortDate(week.start)}–{shortDate(week.days.at(-1)!.day)}</h2>{@render weekFigure(week)}
            {#if week.plannedMiles > 0}<span class="thin short"><span style:width={`${Math.min(100, week.doneMiles / week.plannedMiles * 100)}%`}></span></span>{/if}
            {#if week.missed}<span class="tag">{week.missed} missed</span>{:else if week.planned}<small>{week.done} of {week.planned}</small>{:else}<small>Rest week</small>{/if}
          </div>
          {#each week.days as day (day.day)}
            <div class={{ "agenda-day": true, today: day.today }} data-day={day.day}>
              <span class="date-number agenda-date" aria-current={day.today ? "date" : undefined}>{weekdays[weekday(day.day)]} {Number(day.day.slice(-2))}</span>
              <div class="stack agenda-items">
                {@render spanBars(day)}
                {#each day.entries as entry, index (`${entry.key ?? index}`)}{@render chip(entry)}{/each}
                {#if !day.entries.length && !day.spans.length}<small class="muted">Rest</small>{/if}
              </div>
            </div>
          {/each}
        </section>
      {/each}
    </div>

    <aside class="card stack drawer" aria-label={shownSelection?.kind === "span" ? "Span details" : "Workout details"} data-open={!!shownSelection}>
      {#if shownSelection?.kind === "entry"}
        {@render workoutDetails(shownSelection.entry)}
      {:else if shownSelection?.kind === "span"}
        {@render spanDetails(shownSelection.span)}
      {:else}
        <p class="caption">Workout</p><p class="muted">Select a workout to see its steps and how it went.</p>
      {/if}
    </aside>
  </div>
{:else if !read?.error && !read?.loading}
  <p class="notice muted">The calendar has no readable month yet. Refresh to try again.</p>
{/if}

{#snippet workoutDetails(entry: CalendarViewEntry)}
  <div class="row spread drawer-head">
    <div><p class="caption">{dayLabel(entry.day)} · {kindLabel(entry)}</p><h2>{entry.title}</h2></div>
    <button class="ghost icon" aria-label="Close workout details" onclick={() => select(null)}><Icon name="Close" /></button>
  </div>
  <div class="row tags">
    <span class={["tag", { good: entry.status === "COMPLETED", bad: entry.status === "MISSED" }]}>{entry.statusLabel}</span>
    {#if entry.fromAppliedPlan}<span class="tag">From applied plan</span>{/if}
    {#if offTarget(entry)}<span class="tag warn-tag"><Icon name="Warning" /> {offTarget(entry)}</span>{/if}
  </div>
  {#if entry.steps.length}
    <Profile kind={entry.kind} steps={entry.steps} />
    <ul class="steps">
      {#each stepRows(entry.steps, units === "Kilometres") as row, index (index)}
        <li><span class="chip-dot" style:background={zoneColor[row.zone]}></span><span class="grow">{row.text}</span>
          {#if row.pace}<small class="numeric">{paceRange(row.pace, units)}</small>{/if}</li>
      {/each}
    </ul>
  {/if}
  {#if entry.description}
    <div><button class="ghost" aria-expanded={showText} onclick={() => showText = !showText}>{showText ? "Hide workout text" : "Show workout text"}</button></div>
    {#if showText || !entry.steps.length}<p class="workout-text">{entry.description}</p>{/if}
  {/if}
  <table class="figures">
    <thead><tr><th></th><th scope="col" class="caption">Planned</th><th scope="col" class="caption">Done</th></tr></thead>
    <tbody>
      {#if entry.plannedMiles !== null || entry.activity?.miles != null}
        <tr><th scope="row">Distance</th><td class="numeric">{entry.plannedMiles === null ? "–" : distance(entry.plannedMiles, units)}</td><td class="numeric">{entry.activity?.miles == null ? "–" : distance(entry.activity.miles, units)}</td></tr>
      {/if}
      {#if entry.plannedMinutes !== null || entry.activity}
        <tr><th scope="row">Time</th><td class="numeric">{entry.plannedMinutes === null ? "–" : duration(entry.plannedMinutes)}</td><td class="numeric">{entry.activity?.elapsedMinutes == null ? "–" : `${duration(entry.activity.elapsedMinutes)} elapsed`}</td></tr>
      {/if}
      {#if entry.activity}
        <tr><th scope="row">Moving time</th><td class="numeric">–</td><td class="numeric">{entry.activity.movingMinutes == null ? "–" : duration(entry.activity.movingMinutes)}</td></tr>
        <tr><th scope="row">Pace</th><td class="numeric">–</td><td class="numeric">{entry.activity.paceSecPerMi == null ? "–" : `${paceValue(entry.activity.paceSecPerMi, units)} /${unitLabel(units)}`}</td></tr>
        <tr><th scope="row">Avg HR</th><td class="numeric">–</td><td class="numeric">{entry.activity.heartRate == null ? "–" : `${Math.round(entry.activity.heartRate)} bpm`}</td></tr>
      {/if}
    </tbody>
  </table>
  {#if entry.status === "MISSED"}<p class="muted">Not completed by the end of its day.</p>{/if}
  {#if entry.status === "EXCUSED"}<p class="muted">Excused: this workout was replaced and a restricting span covered the original day.</p>{/if}
  {#if entry.status === "UNSHARED"}<p class="muted">This activity is not a readable shared run.</p>{/if}
  {#if entry.activity}<a class="ghost link" href={`https://intervals.icu/activities/${entry.activity.id}`} target="_blank" rel="noreferrer">Open in intervals.icu</a>{/if}
  <hr />
  <div class="row">
    <button disabled><Icon name="Calendar" /> Move to…</button>
    <button class="danger-button" disabled>Delete workout</button>
  </div>
  <small>Calendar changes are not available yet.</small>
{/snippet}

{#snippet spanDetails(span: CalendarReadSpan)}
  <div class="row spread drawer-head">
    <div><p class="caption">{spanKind(span)}</p><h2>{span.title}</h2></div>
    <button class="ghost icon" aria-label="Close span details" onclick={() => select(null)}><Icon name="Close" /></button>
  </div>
  <p>{span.dates}</p>
  <p>{span.availability}{span.capSec ? ` · ${Math.round(span.capSec / 60)} min` : ""}</p>
  {#if span.note}<p>{span.note}</p>{/if}
  <hr />
  <div class="row"><button disabled>Edit</button><button class="danger-button" disabled>Delete</button></div>
  <small>Availability changes are not available yet.</small>
{/snippet}

{#if shownSelection && !wide}<button class="scrim" aria-label="Close details" tabindex="-1" onclick={() => select(null)}></button>{/if}

<style>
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
  .calendar-day { background: var(--panel); min-height: 112px; padding: 6px 5px; display: grid; align-content: start; gap: 4px; min-width: 0; }
  .calendar-day.today { background: color-mix(in srgb, var(--active) 70%, var(--panel)); }
  .date-number { justify-self: start; min-height: 0; min-width: 24px; height: 24px; padding: 0 4px; border: 0; background: transparent; color: var(--secondary); font-size: .84rem; border-radius: 12px; }
  .date-number:disabled { opacity: 1; }
  .date-number[aria-current] { background: var(--accent); color: var(--on-accent); font-weight: 700; }
  .chip { display: flex; align-items: start; gap: 6px; padding: 4px 6px; min-height: 0; text-align: left; min-width: 0; border-radius: 7px; border: 1px solid transparent; font-size: .8rem; background: transparent; }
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
  .span.starts { border-top-left-radius: 7px; border-bottom-left-radius: 7px; margin-left: 0; }
  .span.ends { border-top-right-radius: 7px; border-bottom-right-radius: 7px; margin-right: 0; }
  .span.hatched { background-image: repeating-linear-gradient(-45deg, transparent 0 4px, color-mix(in srgb, var(--away) 45%, transparent) 4px 6px); }
  .span[data-kind="sick"] { --span: var(--illness); }
  .span[data-kind="injured"] { --span: var(--injury); }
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
  @media (max-width: 639px) {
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
