<script lang="ts">
  import { untrack } from "svelte";
  import { addDays, parseDay, shortDate, today, weekday, weekdays } from "../dates";
  import { distanceIn, unitLabel } from "../format";
  import type { Plan, PlanPreview, Services, Units, Workout } from "../services/types";
  import Bars from "./Bars.svelte";
  import DateField from "./DateField.svelte";

  let { plan, services, units, athlete, close, applied }: {
    plan: Plan; services: Services; units: Units; athlete: string; close: () => void; applied: (written: number) => void;
  } = $props();
  let date = $state<string>(untrack(() => plan.request.race));
  let projection = $state.raw<PlanPreview>();
  let busy = $state(false);
  let error = $state("");
  let weeksShown = $state(false);
  let textShown = $state(false);
  const start = addDays(today, 1);
  const race = $derived(parseDay(date));
  const raceKept = $derived(plan.request.type === "Race");
  const dayMonth = (day: Workout["day"]) => `${weekdays[weekday(day)]} ${shortDate(day)}`;
  const figure = (miles: number) => distanceIn(miles, units).toFixed(1);
  const nowWeeks = $derived(new Map(plan.weeks.map(w => [w.start, w])));
  const replaced = $derived(plan.weeks.flatMap(w => w.workouts).filter(w => w.day >= today).length);
  const peakNow = $derived(Math.max(0, ...plan.weeks.filter(w => w.start >= addDays(today, -6)).map(w => w.miles)));
  const peakNext = $derived(Math.max(0, ...(projection?.weeks ?? []).map(w => w.miles)));
  const changes = $derived((projection?.weeks ?? []).map(week => ({ week, before: nowWeeks.get(week.start) }))
    .filter(({ week, before }) => Math.abs(week.miles - (before?.miles ?? 0)) >= .5)
    .sort((a, b) => Math.abs(b.week.miles - (b.before?.miles ?? 0)) - Math.abs(a.week.miles - (a.before?.miles ?? 0)))
    .slice(0, 3).sort((a, b) => a.week.start < b.week.start ? -1 : 1));

  $effect(() => {
    const value = race;
    projection = undefined;
    error = "";
    if (raceKept && (!value || value <= start)) return;
    let active = true;
    void services.buildPlan({ ...plan.request, name: plan.name, start, race: value ?? plan.request.race }).then(
      p => { if (active) projection = p; }, e => { if (active) error = (e as Error).message; },
    );
    return () => { active = false; };
  });
  async function apply() {
    if (!projection) return;
    busy = true;
    try { await services.realign(plan.id, race ?? undefined); applied(replaced); }
    catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

{#snippet chips(list: Workout[], struck: boolean)}
  {#each list.slice(0, 3) as w (w.id)}
    <span class={["mini-chip", { struck }]} style:--kind={w.kind === "Threshold" || w.kind === "Intervals" ? "var(--tempo)" : w.kind === "Race" ? "var(--race-color)" : "var(--cyan)"}><i aria-hidden="true"></i>{w.title}</span>
  {/each}
  {#if list.length > 3}<small class="muted">+{list.length - 3} more</small>{/if}
{/snippet}

<section class="card stack realign" aria-labelledby="realign-title">
  <div class="row title-row">
    <h2 id="realign-title">Realign {plan.name} from today</h2>
    <span class={["tag", { attention: !!projection }]}>Realign</span>
  </div>
  <small class="muted">Rebuilds the plan from its next day to fit your current fitness{raceKept ? ", keeping its race and rebuilding its taper." : "."}</small>
  {#if raceKept}<DateField label="Race date" bind:value={date} min={addDays(start, 1)} />{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  {#if projection}
    <p class="verdict numeric">
      <span><strong>Peak</strong> {figure(peakNow)} → {figure(peakNext)} {unitLabel(units)}</span>
      {#if raceKept && race}<span><strong>Race</strong> {dayMonth(race)}, {race === plan.request.race ? "unchanged" : `moved from ${dayMonth(plan.request.race)}`}</span>{/if}
      {#if plan.request.goal}<span><strong>Goal</strong> {plan.request.goal}, unchanged</span>{/if}
    </p>
    <Bars label={`Realigned weekly volume (${unitLabel(units)})`} values={projection.weeks.map(w => distanceIn(w.miles, units))}
      ghosts={projection.weeks.map(w => { const before = nowWeeks.get(w.start); return before ? distanceIn(before.miles, units) : undefined; })}
      phases={projection.weeks.map(w => w.phase)} width={1080} ticks={projection.weeks.map((w, i) => i % 2 ? "" : shortDate(w.start))} unit={unitLabel(units)} />
    <div class="row legend"><span><i class="now"></i>Now</span>{#each ["Base", "Build", "Peak", "Taper"] as phase (phase)}<span><i class={phase.toLowerCase()}></i>{phase}</span>{/each}</div>
    {#if changes.length}
      <h3 class="caption">Biggest changes</h3>
      <div class="changes">
        {#each changes as { week, before } (week.start)}
          <strong>Week of {shortDate(week.start)}</strong>
          <small class="numeric muted">{figure(before?.miles ?? 0)} → {figure(week.miles)} {unitLabel(units)}</small>
          <span class="row chip-row">{@render chips(before?.workouts ?? [], true)}<span aria-hidden="true">→</span>{@render chips(week.workouts, false)}</span>
        {/each}
      </div>
    {/if}
    {#if weeksShown}
      <ol class="week-list">{#each projection.weeks as week (week.start)}
        <li><strong>Week of {shortDate(week.start)}</strong> <span class="numeric">{figure(nowWeeks.get(week.start)?.miles ?? 0)} → {figure(week.miles)} {unitLabel(units)}</span> · {week.phase}</li>
      {/each}</ol>
    {/if}
    {#if textShown}
      <ol class="week-list">{#each projection.weeks.flatMap(w => w.workouts).slice(0, 14) as w (w.id)}<li><strong>{dayMonth(w.day)}</strong> {w.title}<pre>{w.notes}</pre></li>{/each}</ol>
    {/if}
    <p>Applying rewrites "{plan.name}" from {dayMonth(today)} in {athlete}'s intervals.icu: {replaced} planned workouts replaced.</p>
  {:else if !raceKept || (race && race > start)}<p class="muted" role="status">Realigning…</p>
  {:else}<p class="error">The race date must be after the start date.</p>{/if}
  <div class="row actions">
    <button class="primary" onclick={apply} disabled={!projection || busy}>Apply</button>
    <button class="ghost" onclick={close} disabled={busy}>Reject</button>
    <span class="grow"></span>
    {#if projection}
      <button class="ghost" onclick={() => weeksShown = !weeksShown}>{weeksShown ? "Hide weeks" : `Show all ${projection.weeks.length} weeks`}</button>
      <button class="ghost" onclick={() => textShown = !textShown}>{textShown ? "Hide workout text" : "Show workout text"}</button>
    {/if}
  </div>
</section>

<style>
  .realign { grid-column: 1 / -1; }
  .title-row { gap: 12px; }
  .title-row h2 { margin: 0; font-size: 1.1rem; }
  .tag.attention { color: var(--warning); background: color-mix(in srgb, var(--warning) 16%, transparent); }
  .verdict { display: flex; flex-wrap: wrap; gap: 6px 22px; margin: 0; font-family: var(--mono); font-size: .9rem; }
  .legend { gap: 14px; font-size: .8rem; color: var(--secondary); }
  .legend span { display: inline-flex; align-items: center; gap: 6px; }
  .legend i { width: 10px; height: 10px; border-radius: 2px; display: inline-block; }
  .legend .now { border: 1px dashed var(--secondary); }
  .legend .base { background: var(--zone-e); } .legend .build { background: var(--tempo); }
  .legend .peak { background: var(--pink); } .legend .taper { background: var(--zone-stride); }
  .changes { display: grid; grid-template-columns: max-content max-content minmax(0, 1fr); gap: 10px 18px; align-items: center; }
  .chip-row { gap: 6px; flex-wrap: wrap; }
  .mini-chip { display: inline-flex; align-items: center; gap: 5px; border: 1px solid color-mix(in srgb, var(--kind) 60%, var(--border)); border-radius: 6px; padding: 2px 7px; font-size: .78rem; }
  .mini-chip i { width: 6px; height: 6px; border-radius: 1px; background: var(--kind); }
  .mini-chip.struck { border-style: dashed; text-decoration: line-through; color: var(--secondary); }
  .week-list { margin: 0; padding-left: 18px; display: grid; gap: 4px; font-size: .88rem; }
  .week-list pre { margin: 2px 0 6px; white-space: pre-wrap; font-family: var(--mono); font-size: .8rem; color: var(--secondary); }
  .actions .grow { flex: 1; }
  @media (max-width: 720px) { .changes { grid-template-columns: 1fr; gap: 4px; } }
</style>
