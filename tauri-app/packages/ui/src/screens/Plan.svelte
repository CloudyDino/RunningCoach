<script lang="ts">
  import { untrack } from "svelte";
  import Bars from "../components/Bars.svelte";
  import DateField from "../components/DateField.svelte";
  import Fitness from "../components/Fitness.svelte";
  import GoalForm from "../components/GoalForm.svelte";
  import Modal from "../components/Modal.svelte";
  import Realign from "../components/Realign.svelte";
  import Recovery from "../components/Recovery.svelte";
  import { displayDate, parseDay, shortDate, today, weekdays } from "../dates";
  import { distance, distanceIn, duration, unitLabel } from "../format";
  import { goalValid, planRequest } from "../planForm";
  import type { PlanDraft } from "../planForm";
  import { planDefaults } from "../services/fixtures";
  import type { AppState, Method, PlanPreview, PlanType, Services } from "../services/types";

  let { session, services }: { session: AppState; services: Services } = $props();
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
  let mode = $state<"builder" | "plans">("builder");
  let modal = $state<"race" | "replace" | "goal" | "realign">();
  let planId = $state("");
  let preview = $state.raw<PlanPreview>();
  let pending = $state.raw<PlanPreview>();
  let formError = $state("");
  let previewError = $state("");
  let notice = $state("");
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
  const selected = $derived(session.athlete.plans.find(p => p.id === planId) ?? applied ?? session.athlete.plans.at(-1));
  const shown = $derived(mode === "builder" ? preview : selected);
  const raceSelected = $derived(draft.type === "Race");
  const recovering = $derived(draft.type === "Post-race recovery");
  const anchor = $derived(draft.raceResult ? `Manual race · ${draft.raceResult.distance} in ${draft.raceResult.time}`
    : draft.hardEfforts.length ? "Hard effort · VDOT 41.1" : session.athlete.runs.length ? "estimated from your easy runs" : "None yet");
  const runs = $derived(allRuns ? session.athlete.runs : session.athlete.runs.filter(r => r.hard || draft.hardEfforts.includes(r.id)));
  const added = $derived((pending ?? selected)?.weeks.flatMap(w => w.workouts) ?? []);
  const replaced = $derived(session.athlete.workouts.filter(w => w.planId &&
    w.day >= ((pending ?? selected)?.request.start ?? today)));
  const athlete = $derived(session.athletes.find(a => a.id === session.athleteId)?.name ?? "the athlete");

  $effect(() => {
    const request = validation.request;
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
  async function handleWrite(write: () => Promise<void>, success: string) {
    formError = "";
    try {
      await write();
      notice = success;
      mode = "plans";
      modal = undefined;
    } catch (e) { formError = (e as Error).message; }
  }
  async function create(andApply: boolean) {
    submitted = true;
    formError = "";
    const result = preview;
    if (!result) {
      formError = Object.values(validation.errors)[0] ?? "Wait for the preview to finish.";
      return;
    }
    if (andApply) { pending = result; allDays = false; modal = "replace"; }
    else {
      await handleWrite(async () => { planId = await services.createPlan(result, false); }, "Plan created.");
    }
  }
  function apply() {
    if (pending) {
      const next = pending;
      void handleWrite(async () => { planId = await services.createPlan(next, true); }, "Plan created and applied.");
    } else if (selected) {
      const id = selected.id;
      void handleWrite(() => services.applyPlan(id), "Plan applied.");
    }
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

{#if recovery}<Recovery {recovery} locked={!!session.lock} {services} />{/if}
{#if notice}<p class="notice success" role="status">{notice}</p>{/if}
<div class="row spread">
  <div class="row"><button aria-pressed={mode === "builder"} onclick={() => { mode = "builder"; allWeeks = false; }}>New plan</button>
    <button aria-pressed={mode === "plans"} onclick={() => { mode = "plans"; allWeeks = false; }}>Plan details</button></div>
  <div class="row"><small>Uses 26 weeks of history</small>
    <button disabled={!applied || locked} onclick={() => modal = "realign"}>Realign</button></div>
</div>
<div class="plan-layout">
  {#if mode === "builder"}
    <section class="card stack builder" aria-label="Plan builder">
      <fieldset><legend>Plan type</legend><div class="row">
        {#each types as type}<button aria-pressed={draft.type === type} onclick={() => { draft.type = type; submitted = false; }}>{type}</button>{/each}
      </div></fieldset>
      <fieldset class="method"><legend>Method</legend>
        {#each methods as method (method.name)}
          <label class="choice notice"><input type="radio" name="method" bind:group={draft.method} value={method.name} />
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
        <div class="row">
          <div class="row stepper">
            <button aria-label="Fewer runs per week" disabled={draft.runs <= 3} onclick={() => { draft.runs--; left.runs = true; }}>−</button>
            <output aria-label="Runs per week">{draft.runs}</output>
            <button aria-label="More runs per week" disabled={draft.runs >= 7} onclick={() => { draft.runs++; left.runs = true; }}>+</button>
          </div>
          {#each weekdays as day, i}<button aria-pressed={draft.days.includes(i)} onclick={() => toggleDay(i)}>{day}</button>{/each}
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
        <label class="field">Starting weekly volume ({unitLabel(units)}) <input type="number" min="0" step="0.1" bind:value={draft.startVolume} onblur={() => left.volume = true} /></label>
        {#if !recovering}
          <label class="field">{draft.type === "Base building" ? "Target weekly volume" : "Weekly ceiling"} ({unitLabel(units)})
            <input type="number" min="0" step="0.1" bind:value={draft.peakVolume} onblur={() => left.volume = true} /></label>
        {/if}
      </div>
      {#if showError("volume")}<p class="error">{showError("volume")}</p>{/if}
      <h2>Fitness anchor</h2>
      {#if draft.raceResult || draft.hardEfforts.length}<p>{anchor}</p>
      {:else if session.athlete.runs.length}<p class="notice">No race or hard effort yet, so paces are estimated from your easy runs: VDOT 42.1. Enter a race result or tick a hard effort to set them from a real effort.</p>
      {:else}<p class="muted">None yet</p>{/if}
      <div><button onclick={() => { modal = "race"; formError = ""; }}>Add a race result</button></div>
      <div class="stack">
        <h3>Hard efforts</h3><small>Tick runs that were races or workouts</small>
        {#if !session.athlete.runs.length}<p class="muted">No recent runs.</p>{/if}
        {#each runs as run (run.id)}
          <label class="choice run"><input type="checkbox" checked={draft.hardEfforts.includes(run.id)} onchange={() => toggleEffort(run.id)} />
            <span>{run.title} · {shortDate(run.day)}</span><small>{distance(run.miles, units)} · {duration(run.minutes)}</small>
          </label>
        {/each}
        {#if session.athlete.runs.length}
          <div><button class="ghost" onclick={() => allRuns = !allRuns}>{allRuns ? "Show likely races and workouts" : `Show all ${session.athlete.runs.length} runs`}</button></div>
        {/if}
      </div>
    </section>
  {:else}
    <section class="card stack">
      <h2>Plan details</h2>
      {#if selected}
        <label class="field">Plan
          <select value={selected.id} onchange={(e) => planId = e.currentTarget.value}>
            {#each session.athlete.plans as plan (plan.id)}<option value={plan.id}>{plan.name}{plan.id === session.athlete.appliedPlanId ? " · Applied" : ""}</option>{/each}
          </select>
        </label>
        <p>{selected.request.type} · {selected.request.method}</p><p>Start: {displayDate(selected.request.start)}</p>
        {#if selected.request.type === "Race"}
          <p>Race date: {displayDate(selected.request.race)}</p>
          <div class="row">Race goal <strong class="numeric">{selected.request.goal || "Not set"}</strong>
            <button disabled={locked} onclick={() => modal = "goal"}>Edit goal</button></div>
        {/if}
        <div><button class="primary" disabled={locked || selected.id === applied?.id}
          onclick={() => { pending = undefined; allDays = false; formError = ""; modal = "replace"; }}>Apply plan</button></div>
      {:else}<p class="muted">No plan is applied.</p>{/if}
    </section>
  {/if}
  <section class="card stack preview">
    <div class="row spread"><h2>Preview</h2>{#if shown}<span class="tag">{shown.name}</span>{/if}</div>
    {#if shown}
      <div class="row metrics">
        <div><p class="caption">Weeks</p><strong>{shown.weeks.length}</strong></div>
        <div><p class="caption">Runs</p><strong>{shown.weeks.reduce((n, w) => n + w.workouts.length, 0)}</strong></div>
        <div><p class="caption">Peak week</p><strong>{distance(Math.max(0, ...shown.weeks.map(w => w.miles)), units)}</strong></div>
        <div><p class="caption">VDOT</p><strong>{shown.request.raceResult ? "41.1" : "42.1"}</strong></div>
      </div>
      {#if shown.request.type === "Race" && shown.request.raceDistance === "Marathon" && shown.request.startVolume < 30}
        <p class="notice warning">Not yet in a good spot to finish a marathon</p>
      {/if}
      <h3>Weekly volume</h3>
      <Bars label={`Weekly volume (${unitLabel(units)})`} values={shown.weeks.map(w => distanceIn(w.miles, units))}
        phases={shown.weeks.map(w => w.phase)} away={shown.weeks.flatMap((w, i) => w.away ? [i] : [])} />
      <div class="row muted"><small>Base · Build · Taper</small><small>Down week</small><small>Time off</small></div>
      <div class="stack">
        {#each shown.weeks.slice(0, allWeeks ? undefined : 2) as week, i (week.start)}
          <details><summary>Week {i + 1} · {shortDate(week.start)} · {week.phase} · {distance(week.miles, units)}{week.away ? " · Time off" : ""}{week.down ? " · Down week" : ""}</summary>
            <ul>{#each week.workouts as workout (workout.id)}<li>{shortDate(workout.day)} · {workout.title}</li>{:else}<li>Rest</li>{/each}</ul>
          </details>
        {/each}
        <div><button class="ghost" onclick={() => allWeeks = !allWeeks}>{allWeeks ? "Hide the other weeks" : "Show all weeks"}</button></div>
      </div>
      <Fitness points={shown.fitness} display={session.preferences.form} title="Fitness projection" formChart />
    {:else if mode === "builder"}
      <p>The preview builds as soon as the plan has what it needs. Nothing is written to intervals.icu until you create it.</p>
      <ul class="checklist">
        <li>Method: {draft.method}</li>
        {#if raceSelected}<li>Race distance: {draft.raceDistance.toLowerCase()}</li>
          <li>{draft.race ? `Race date: ${displayDate(parseDay(draft.race) ?? today)}` : "Race date — still needed"}</li>{/if}
        <li>Start: {parseDay(draft.start) ? displayDate(parseDay(draft.start) ?? today) : "still needed"}</li>
        <li>Fitness anchor: {anchor}</li>
      </ul>
      {#if validation.request && !previewError}<p class="muted" role="status">Building preview…</p>
      {:else if previewError}<p class="error" role="alert">{previewError}</p>{/if}
    {:else}<p class="muted">Choose a plan to see its preview.</p>{/if}
    {#if formError && !modal}<p class="error" role="alert">{formError}</p>{/if}
    {#if mode === "builder"}
      <div class="row spread actions">
        <small>{validation.errors.race ?? `“Create and apply” also puts it on ${athlete}'s calendar.`}</small>
        <div class="row"><button disabled={locked} onclick={() => create(false)}>Create only</button>
          <button class="primary" disabled={locked} onclick={() => create(true)}>Create and apply</button></div>
      </div>
    {/if}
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
  <Modal title={`Apply the ${pending ? "new" : "selected"} plan to ${athlete}'s calendar?`} close={() => modal = undefined}>
    <p>{(pending ?? selected)?.name} · review before applying</p>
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
{:else if modal === "goal" && selected}
  <Modal title="Edit goal" close={() => modal = undefined}><GoalForm plan={selected} {services} close={() => modal = undefined} /></Modal>
{:else if modal === "realign" && applied}
  <Realign plan={applied} {services} {units} close={() => modal = undefined}
    applied={() => { modal = undefined; notice = "Realigned plan applied."; mode = "plans"; planId = ""; }} />
{/if}

<style>
  .plan-layout { display: grid; grid-template-columns: minmax(0, 5fr) minmax(0, 6fr); align-items: start; gap: var(--gap); }
  .fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
  legend, .builder :global(.field) { color: var(--secondary); font-size: .9rem; }
  .builder :global(input), .builder :global(select) { color: var(--ink); }
  .method { display: grid; gap: 8px; }
  .method label:has(input:checked) { border-color: var(--accent); background: var(--active); }
  .method label span { display: grid; gap: 2px; }
  .stepper { gap: 5px; background: var(--page); border-radius: 9px; }
  .stepper button { padding-inline: 8px; }
  .stepper output { min-width: 20px; text-align: center; }
  .run { justify-content: flex-start; }
  .run small { margin-left: auto; }
  .metrics { gap: 22px; }
  .actions { border-top: 1px solid var(--border); padding-top: var(--gap); }
  .checklist { margin: 0; padding-left: 19px; }
  @media (max-width: 1050px) { .plan-layout { grid-template-columns: 1fr; } }
  @media (max-width: 430px) { .fields { grid-template-columns: 1fr; } }
</style>
