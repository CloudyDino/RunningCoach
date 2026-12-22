<script lang="ts">
  import { untrack } from "svelte";
  import Bars from "../components/Bars.svelte";
  import DateField from "../components/DateField.svelte";
  import Fitness from "../components/Fitness.svelte";
  import Modal from "../components/Modal.svelte";
  import Realign from "../components/Realign.svelte";
  import Icon from "../components/Icon.svelte";
  import Recovery from "../components/Recovery.svelte";
  import Segmented from "../components/Segmented.svelte";
  import { usePageHeader } from "../header.svelte";
  import { addDays, displayDate, parseDay, shortDate, today, weekday as d, weekdays } from "../dates";
  import type { Day } from "../dates";
  import { distance, distanceIn, duration, paceValue, unitLabel } from "../format";
  import { goalValid, planRequest } from "../planForm";
  import type { PlanDraft } from "../planForm";
  import { planDefaults } from "../services/fixtures";
  import type { AppState, Method, PlanPreview, PlanType, Services } from "../services/types";

  let { session, services, viewCalendar }: { session: AppState; services: Services; viewCalendar?: () => void } = $props();
  const methods: { name: Method; detail: string }[] = [
    { name: "Daniels", detail: "Phased build, E/M/T/I/R paces, distance-based" },
    { name: "Norwegian Singles", detail: "Sub-threshold most days, time-based" },
  ];
  const types: PlanType[] = ["Race", "Base building", "Maintenance", "Post-race recovery"];
  const distances = ["5K", "10K", "Half marathon", "Marathon"];
  const dayLabels = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"];
  let draft = $state<PlanDraft>(untrack(() => ({
    ...planDefaults, startVolume: Number(distanceIn(27.8, session.preferences.units).toFixed(1)),
    peakVolume: Number(distanceIn(session.preferences.ceiling, session.preferences.units).toFixed(1)),
    race: "", raceDistance: "Marathon", postRaceDate: "", downEvery: 0, runs: 4, days: [1, 2, 3, 5, 6],
  })));
  let modal = $state<"race" | "replace">();
  let realigning = $state(false);
  let result = $state<{ applied: boolean; written: number; removedFrom?: string }>();
  let preview = $state.raw<PlanPreview>();
  let pending = $state.raw<PlanPreview>();
  let formError = $state("");
  let previewError = $state("");
  let submitted = $state(false);
  let left = $state<Record<string, boolean>>({});
  let allRuns = $state(false);
  let allWeeks = $state(false);
  let allDays = $state(false);
  let raceDay = $state<string>(today);
  let raceDistance = $state("10K");
  let raceTime = $state("");

  const units = $derived(session.preferences.units);
  const validation = $derived(planRequest(draft, units, session.athlete.runs.length > 0));
  const recovery = $derived(session.athlete.recovery.find(r => r.kind === "Plan"));
  const locked = $derived(!!session.lock || !!recovery);
  const applied = $derived(session.athlete.plans.find(p => p.id === session.athlete.appliedPlanId));
  const shown = $derived(preview);
  const raceSelected = $derived(draft.type === "Race");
  const recovering = $derived(draft.type === "Post-race recovery");
  const easyPace = $derived.by(() => {
    const paces = session.athlete.runs.filter(r => !r.hard && r.pace).map(r => r.pace!).sort((a, b) => a - b);
    return paces.length ? paces[Math.floor(paces.length / 2)] : undefined;
  });
  const anchor = $derived(draft.raceResult ? `Manual race · ${draft.raceResult.distance} in ${draft.raceResult.time}`
    : draft.hardEfforts.length ? "Hard effort · VDOT 41.1" : session.athlete.runs.length ? "estimated from your easy runs" : "None yet");
  const runs = $derived(allRuns ? session.athlete.runs : session.athlete.runs.filter(r => r.hard || draft.hardEfforts.includes(r.id)));
  const added = $derived(pending?.weeks.flatMap(w => w.workouts) ?? []);
  const replaced = $derived(session.athlete.workouts.filter(w => w.planId && w.day >= (pending?.request.start ?? today)));
  const athlete = $derived(session.athletes.find(a => a.id === session.athleteId)?.name ?? "the athlete");

  const requestKey = $derived(validation.request ? JSON.stringify(validation.request) : "");
  $effect(() => {
    const request = requestKey ? JSON.parse(requestKey) as NonNullable<typeof validation.request> : undefined;
    preview = undefined;
    previewError = "";
    if (!request) return;
    let active = true;
    const timer = setTimeout(async () => {
      try {
        const generated = await services.buildPlan(request);
        if (active) preview = generated;
      } catch (e) { if (active) previewError = (e as Error).message; }
    }, 140);
    return () => { active = false; clearTimeout(timer); };
  });
  function showError(field: keyof typeof validation.errors) { return submitted || left[field] ? validation.errors[field] : undefined; }
  function toggleDay(day: number) {
    draft.days = draft.days.includes(day) ? draft.days.filter(d => d !== day) : [...draft.days, day];
    left.runs = true;
    left.longDay = true;
  }
  function toggleEffort(id: string) {
    draft.hardEfforts = draft.hardEfforts.includes(id) ? draft.hardEfforts.filter(r => r !== id) : [...draft.hardEfforts, id];
  }
  usePageHeader(() => ({ title: "New plan", context: `for ${athlete}`, tools: headerTools }));
  async function handleWrite(write: () => Promise<void>, next: NonNullable<typeof result>) {
    formError = "";
    result = undefined;
    try {
      await write();
      result = next;
      modal = undefined;
    } catch (e) { formError = (e as Error).message; modal = undefined; }
  }
  async function create(andApply: boolean) {
    submitted = true;
    formError = "";
    const created = preview;
    if (!created) {
      formError = Object.values(validation.errors)[0] ?? "Wait for the preview to finish.";
      return;
    }
    if (andApply) { pending = created; allDays = false; modal = "replace"; }
    else await handleWrite(async () => { await services.createPlan(created, false); }, { applied: false, written: created.weeks.flatMap(w => w.workouts).length });
  }
  function apply() {
    if (!pending) return;
    const next = pending;
    const removedFrom = replaced.length ? next.request.start : undefined;
    void handleWrite(async () => { await services.createPlan(next, true); }, { applied: true, written: added.length, removedFrom });
  }
  function saveRace(e: SubmitEvent) {
    e.preventDefault();
    const day = parseDay(raceDay);
    if (!day || day > today || !raceTime.trim() || !goalValid(raceTime)) {
      formError = "Choose a date and enter a finish time as h:mm:ss or m:ss.";
      return;
    }
    draft.raceResult = { day, distance: raceDistance, time: raceTime.trim() };
    modal = undefined;
  }
</script>

{#snippet headerTools()}
  <small class="muted history">Uses 26 weeks of history</small>
  <button disabled={!applied || locked || realigning} title={applied ? undefined : "Apply a plan to realign it."}
    onclick={() => realigning = true}>Realign</button>
{/snippet}

{#snippet suffix(unit: string)}<span class="suffix" aria-hidden="true">{unit}</span>{/snippet}

{#if recovery}<Recovery {recovery} locked={!!session.lock} {services} />{/if}
<div class="plan-layout">
  {#if realigning && applied}
    <Realign plan={applied} {services} {units} {athlete} close={() => realigning = false}
      applied={(written) => { realigning = false; result = { applied: true, written, removedFrom: addDays(today, 1) }; }} />
  {/if}
  <section class="card stack builder" aria-label="Plan builder">
    <Segmented legend="Plan type" options={types} bind:value={draft.type} />
    <fieldset class="method"><legend>Method</legend>
      {#each methods as method (method.name)}
        <label class="choice option"><input type="radio" name="method" bind:group={draft.method} value={method.name} />
          <span><strong>{method.name}</strong><small>{method.detail}</small></span></label>
      {/each}
    </fieldset>
    <div class="fields">
      <label class="field">Plan name <input bind:value={draft.name} /></label>
      {#if raceSelected || recovering}
        <label class="field">{recovering ? "Race run" : "Race distance"}
          <select bind:value={draft.raceDistance}>{#each distances as name}<option>{name}</option>{/each}</select>
        </label>
      {:else if draft.type === "Base building"}
        <label class="field">Weeks <input type="number" min="1" max="52" bind:value={draft.weeks} onblur={() => left.weeks = true} />
          {#if showError("weeks")}<small class="error">{showError("weeks")}</small>{/if}</label>
      {/if}
      <DateField label="Start date" bind:value={draft.start} error={showError("start")} onblur={() => left.start = true} />
      {#if raceSelected}<DateField label="Race date" bind:value={draft.race} error={showError("race")} onblur={() => left.race = true} />
      {:else if recovering}<DateField label="Race day" bind:value={draft.postRaceDate} error={showError("race")} onblur={() => left.race = true} />{/if}
    </div>
    <fieldset><legend>Runs per week and available days</legend>
      <div class="days">
        <div class="stepper">
          <button aria-label="Fewer runs per week" disabled={draft.runs <= 3} onclick={() => { draft.runs--; left.runs = true; }}>−</button>
          <output aria-label="Runs per week">{draft.runs}</output>
          <button aria-label="More runs per week" disabled={draft.runs >= 7} onclick={() => { draft.runs++; left.runs = true; }}>+</button>
        </div>
        {#each weekdays as day, i}<button class="day-chip" aria-pressed={draft.days.includes(i)} onclick={() => toggleDay(i)}>{day}</button>{/each}
      </div>
      {#if showError("runs")}<p class="error">{showError("runs")}</p>{/if}
    </fieldset>
    {#if !recovering}
      <div class="fields">
        <label class="field">Long run day
          <select bind:value={draft.longDay} onchange={() => left.longDay = true}>
            {#each dayLabels as day, i}<option value={i}>{day}</option>{/each}
          </select>
          {#if showError("longDay")}<small class="error">{showError("longDay")}</small>{/if}
        </label>
        {#if raceSelected}
          <label class="field">Goal time <input bind:value={draft.goal} placeholder="h:mm:ss" onblur={() => left.goal = true} />
            {#if showError("goal")}<small class="error">{showError("goal")}</small>
            {:else if !draft.goal && !draft.raceResult && !draft.hardEfforts.length}<small>No goal predicted without a race or hard effort.</small>{/if}
          </label>
        {/if}
        {#if raceSelected || draft.type === "Base building"}
          <label class="field">Down weeks <select bind:value={draft.downEvery}>
            <option value={0}>Off</option><option value={3}>Every 3rd week</option><option value={4}>Every 4th week</option><option value={5}>Every 5th week</option>
          </select></label>
        {/if}
      </div>
    {/if}
    <div class="fields">
      <label class="field">Starting weekly volume
        <span class="with-suffix"><input type="number" min="0" step="0.1" bind:value={draft.startVolume} onblur={() => left.volume = true} />{@render suffix(unitLabel(units))}</span></label>
      {#if !recovering}
        <label class="field">{draft.type === "Base building" ? "Target weekly volume" : "Weekly ceiling"}
          <span class="with-suffix"><input type="number" min="0" step="0.1" bind:value={draft.peakVolume} onblur={() => left.volume = true} />{@render suffix(unitLabel(units))}</span></label>
      {/if}
    </div>
    {#if showError("volume")}<p class="error">{showError("volume")}</p>{/if}
    <hr />
    <h2 class="section-title">Fitness anchor</h2>
    {#if draft.raceResult}
      <label class="choice option anchor-option"><input type="radio" checked readonly />
        <span><strong>{draft.raceResult.distance} · {draft.raceResult.time}</strong><small>Entered by hand · {displayDate(draft.raceResult.day).split(" ").slice(1).join(" ")}</small></span>
        <small class="numeric">VDOT 41.1</small></label>
      <p class="sr-only">{anchor}</p>
    {:else if draft.hardEfforts.length}<p>{anchor}</p>
    {:else if session.athlete.runs.length}
      <p class="notice row info"><Icon name="Info" />
        <span>No race or hard effort yet, so paces are estimated from your easy runs{easyPace ? ` (typical ${paceValue(easyPace, units)} /${unitLabel(units)})` : ""}: VDOT 42.1. Enter a race result or tick a hard effort to set them from a real effort.</span></p>
    {:else}<p class="muted">None yet</p>{/if}
    <div><button class="ghost add" onclick={() => { modal = "race"; formError = ""; }}><Icon name="Add" /> Add a race result</button></div>
    <hr />
    <div class="stack efforts">
      <div class="row"><h2 class="section-title">Hard efforts</h2><small class="muted">Tick runs that were races or workouts</small></div>
      {#if !session.athlete.runs.length}<p class="muted">No recent runs.</p>{/if}
      {#each runs as run (run.id)}
        <label class="effort"><input type="checkbox" checked={draft.hardEfforts.includes(run.id)} onchange={() => toggleEffort(run.id)} />
          <small class="muted">{shortDate(run.day)}</small><span>{run.title}</span>
          <span class="numeric">{distance(run.miles, units)}</span><span class="numeric">{duration(run.minutes)}</span>
        </label>
      {/each}
      {#if session.athlete.runs.length}
        <div><button class="ghost" onclick={() => allRuns = !allRuns}>{allRuns ? "Show likely races and workouts" : `Show all ${session.athlete.runs.length} runs`}</button></div>
      {/if}
    </div>
  </section>
  <section class="card stack preview">
    <div class="row spread"><h2>Preview</h2>{#if shown}<span class="tag">{shown.name}</span>{/if}</div>
    {#if shown}
      <div class="row metrics">
        <div><p class="caption">Weeks</p><strong>{shown.weeks.length}</strong></div>
        <div><p class="caption">Runs</p><strong>{shown.weeks.reduce((n, w) => n + w.workouts.length, 0)}</strong></div>
        <div><p class="caption">Peak week</p><strong>{distanceIn(Math.max(0, ...shown.weeks.map(w => w.miles)), units).toFixed(1)}</strong> <small>{unitLabel(units)}</small></div>
        <div><p class="caption">VDOT</p><strong>{shown.request.raceResult ? "41.1" : "42.1"}</strong></div>
      </div>
      {#if shown.request.type === "Race" && shown.request.raceDistance === "Marathon" && shown.request.startVolume < 30}
        <p class="notice warning">Not yet in a good spot to finish a marathon</p>
      {/if}
      <h3 class="sr-only">Weekly volume</h3>
      <Bars label={`Weekly volume (${unitLabel(units)})`} values={shown.weeks.map(w => distanceIn(w.miles, units))} unit={unitLabel(units)}
        ceiling={raceSelected || draft.type === "Base building" ? draft.peakVolume : undefined}
        phases={shown.weeks.map(w => w.phase)} away={shown.weeks.flatMap((w, i) => w.away ? [i] : [])} />
      <div class="row legend">
        {#each [...new Set(shown.weeks.map(w => w.phase))] as phase (phase)}<span><i style:background={phase === "Build" ? "var(--tempo)" : phase === "Peak" ? "var(--pink)" : phase === "Taper" ? "var(--zone-stride)" : "var(--zone-e)"}></i>{phase}</span>{/each}
        {#if shown.weeks.some(w => w.away)}<span><i class="away"></i>Time off</span>{/if}
      </div>
      <hr />
      <div class="stack">
        {#each shown.weeks.slice(0, allWeeks ? undefined : 1) as week, i (week.start)}
          <div class="week">
            <div class="row spread"><h4>Week {i + 1} · {shortDate(week.start)} – {shortDate(addDays(week.start, 6))}</h4><small class="numeric">{distance(week.miles, units)}</small></div>
            {#each Array.from({ length: 7 }, (_, d) => addDays(week.start, d)) as day (day)}
              {const items = $derived(week.workouts.filter(w => w.day === day))}
              <div class="week-day"><span class="caption">{weekdays[d(day)]} {Number(day.slice(-2))}</span>
                <span class="stack">{#each items as w (w.id)}<span class="workout" style:--kind={w.kind === "Threshold" ? "var(--tempo)" : w.kind === "Race" ? "var(--race-color)" : "var(--cyan)"}><i></i>{w.title}</span>
                  {:else}<small class="muted">{week.away ? "Away" : "Rest"}</small>{/each}</span></div>
            {/each}
          </div>
        {/each}
        <div><button class="ghost" onclick={() => allWeeks = !allWeeks}>{allWeeks ? "Hide the other weeks" : "Show all weeks"}</button></div>
      </div>
      <Fitness points={shown.fitness} display={session.preferences.form} title="Fitness projection" formChart />
    {:else}
      <p>The preview builds as soon as the plan has what it needs. Nothing is written to intervals.icu until you create it.</p>
      <ul class="checklist">
        <li><Icon name={draft.method ? "Check" : "Pending"} />Method: {draft.method}</li>
        {#if raceSelected}<li><Icon name="Check" />Race distance: {draft.raceDistance.toLowerCase()}</li>
          <li class={{ needed: !draft.race }}><Icon name={draft.race ? "Check" : "Pending"} />{draft.race ? `Race date: ${displayDate(parseDay(draft.race) ?? today)}` : "Race date — still needed"}</li>{/if}
        <li class={{ needed: !parseDay(draft.start) }}><Icon name={parseDay(draft.start) ? "Check" : "Pending"} />Start: {parseDay(draft.start) ? displayDate(parseDay(draft.start) ?? today) : "still needed"}</li>
        <li><Icon name="Check" />Fitness anchor: {anchor}</li>
      </ul>
      {#if validation.request && !previewError}<p class="muted" role="status">Building preview…</p>
      {:else if previewError}<p class="error" role="alert">{previewError}</p>{/if}
    {/if}
    {#if formError && !modal}<p class="error" role="alert">{formError}</p>{/if}
    {#if result}
      <div class="notice success receipt" role="status">
        <p><Icon name="Check" /> <strong>{result.applied ? `Applied to ${athlete}'s calendar.` : `Created the plan folder with ${result.written} workouts.`}</strong></p>
        <small>{[`${result.written} ${result.written === 1 ? "workout" : "workouts"} written`, result.removedFrom ? `Old workouts from ${weekdays[d(result.removedFrom as Day)]} ${shortDate(result.removedFrom as Day)} on removed` : undefined].filter(Boolean).join(" · ")}</small>
        {#if result.applied && viewCalendar}<div><button class="primary" onclick={viewCalendar}>View in Calendar</button></div>{/if}
      </div>
    {/if}
    <div class="row spread actions">
      <small>{validation.errors.race ?? `“Create and apply” also puts it on ${athlete}'s calendar.`}</small>
      <div class="row"><button disabled={locked} onclick={() => create(false)}>Create only</button>
        <button class="primary" disabled={locked} onclick={() => create(true)}>Create and apply</button></div>
    </div>
  </section>
</div>
{#if modal === "race"}
  <Modal title="Add a race result" close={() => modal = undefined}>
    <form class="stack" onsubmit={saveRace}>
      <DateField label="Date" bind:value={raceDay} max={today} />
      <label class="field">Finish time <input bind:value={raceTime} placeholder="h:mm:ss" required /></label>
      <label class="field">Distance <select bind:value={raceDistance}>{#each distances as name}<option>{name}</option>{/each}</select></label>
      {#if formError}<p class="error" role="alert">{formError}</p>{/if}
      <div class="row"><button class="primary">Add</button><button type="button" class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
    </form>
  </Modal>
{:else if modal === "replace"}
  <Modal title={`Apply the new plan to ${athlete}'s calendar?`} close={() => modal = undefined}>
    <p>{pending?.name} · review before applying</p>
    {#if added.length}<p>Adds {added.length} workouts from {shortDate(added[0].day)} to {shortDate(added[added.length - 1].day)}.</p>{/if}
    {#if replaced.length}
      <p class="notice warning">Applying the new plan replaces {replaced.length} workouts from {applied?.name ?? "the applied plan"}.</p>
      <ul>{#each replaced.slice(0, allDays ? undefined : 5) as w (w.id)}<li>{shortDate(w.day)} · {w.title}</li>{/each}</ul>
      {#if !allDays && replaced.length > 5}<div><button class="ghost" onclick={() => allDays = true}>Show all</button></div>{/if}
    {/if}
    {#if formError}<p class="error" role="alert">{formError}</p>{/if}
    <div class="row"><button class="primary" onclick={apply} disabled={locked}>Apply to {athlete.split(" ")[0]}'s calendar</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
  </Modal>
{/if}

<style>
  .plan-layout { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 6fr); align-items: start; gap: var(--gap); }
  .fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
  legend, .builder :global(.field), .builder :global(.field label) { color: var(--secondary); font-size: .86rem; font-weight: 600; }
  .builder :global(input), .builder :global(select) { color: var(--ink); font-weight: 400; }
  .method { display: grid; gap: 8px; }
  .option { border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; }
  .option:has(input:checked) { border-color: var(--accent); background: color-mix(in srgb, var(--accent) 10%, transparent); }
  .option span { display: grid; gap: 2px; }
  .option small { color: var(--secondary); }
  .days { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
  .stepper { display: inline-flex; align-items: center; border: 1px solid var(--border); border-radius: 9px; background: var(--page); }
  .stepper button { border: 0; background: transparent; min-width: 32px; padding: 0 8px; font-weight: 700; }
  .stepper output { min-width: 24px; text-align: center; font-variant-numeric: tabular-nums; }
  .day-chip { min-height: 32px; padding: 0 9px; font-size: .82rem; color: var(--secondary); background: transparent; }
  .day-chip[aria-pressed="true"] { border-color: var(--accent); color: var(--ink); font-weight: 650; background: color-mix(in srgb, var(--accent) 12%, transparent); }
  .with-suffix { position: relative; display: block; }
  .with-suffix input { width: 100%; padding-right: 36px; }
  .suffix { position: absolute; right: 12px; top: 50%; transform: translateY(-50%); color: var(--secondary); font-size: .85rem; font-weight: 400; }
  hr { width: 100%; border: 0; border-top: 1px solid var(--border); margin: 0; }
  .section-title { font-size: 1rem; margin: 0; }
  .info { align-items: flex-start; flex-wrap: nowrap; gap: 12px; }
  .info :global(svg) { flex: none; margin-top: 2px; color: var(--secondary); }
  .add { display: inline-flex; align-items: center; gap: 8px; }
  .anchor-option { display: grid; grid-template-columns: auto 1fr auto; align-items: center; gap: 10px; }
  .efforts .row { gap: 10px; align-items: baseline; }
  .effort { display: grid; grid-template-columns: auto 4.5em minmax(0, 1fr) auto 4.5em; gap: 12px; align-items: center; padding: 6px 14px; }
  .effort .numeric { text-align: right; font-family: var(--mono); font-size: .86rem; }
  .metrics { gap: 26px; }
  .metrics strong { font-size: 1.3rem; }
  .legend { gap: 14px; font-size: .8rem; color: var(--secondary); }
  .legend span { display: inline-flex; align-items: center; gap: 6px; }
  .legend i { width: 10px; height: 10px; border-radius: 2px; display: inline-block; }
  .legend i.away { background: repeating-linear-gradient(45deg, var(--away) 0 2px, transparent 2px 5px); }
  .week { display: grid; gap: 6px; }
  .week h4 { margin: 0; font-size: .95rem; }
  .week-day { display: grid; grid-template-columns: 4.5em minmax(0, 1fr); gap: 8px; align-items: center; min-height: 26px; }
  .workout { display: flex; align-items: center; gap: 7px; border: 1px solid color-mix(in srgb, var(--kind) 70%, var(--border)); border-radius: 7px; padding: 3px 8px; font-size: .85rem; }
  .workout i { width: 6px; height: 6px; border-radius: 1px; background: var(--kind); }
  .actions { border-top: 1px solid var(--border); padding-top: var(--gap); }
  .checklist { margin: 0; padding: 0; list-style: none; display: grid; gap: 6px; }
  .checklist li { display: flex; align-items: center; gap: 10px; }
  .checklist :global(svg) { color: var(--good); }
  .checklist .needed { font-weight: 650; }
  .checklist .needed :global(svg) { color: var(--secondary); }
  .receipt { display: grid; gap: 6px; }
  .receipt p { margin: 0; display: flex; align-items: center; gap: 6px; }
  :global(.page-heading) .history { margin-right: 4px; }
  @media (max-width: 1050px) { .plan-layout { grid-template-columns: 1fr; } }
  @media (max-width: 430px) { .fields { grid-template-columns: 1fr; } .effort { grid-template-columns: auto 4em minmax(0, 1fr) auto; } .effort > :last-child { display: none; } }
</style>
