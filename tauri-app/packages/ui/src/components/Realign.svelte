<script lang="ts">
  import { untrack } from "svelte";
  import { addDays, parseDay, today } from "../dates";
  import { distanceIn, unitLabel } from "../format";
  import type { Plan, PlanPreview, Services, Units } from "../services/types";
  import Bars from "./Bars.svelte";
  import DateField from "./DateField.svelte";
  import Modal from "./Modal.svelte";
  let { plan, services, units, close, applied }: {
    plan: Plan; services: Services; units: Units; close: () => void; applied: () => void;
  } = $props();
  let date = $state<string>(untrack(() => plan.request.race));
  let projection = $state.raw<PlanPreview>();
  let busy = $state(false);
  let error = $state("");
  const start = addDays(today, 1);
  const race = $derived(parseDay(date));
  $effect(() => {
    const value = race;
    projection = undefined;
    error = "";
    if (!value || (plan.request.type === "Race" && value <= start)) return;
    let active = true;
    void services.buildPlan({ ...plan.request, start, race: value }).then(
      p => { if (active) projection = p; }, e => { if (active) error = (e as Error).message; },
    );
    return () => { active = false; };
  });
  async function apply() {
    if (!projection || !race) return;
    busy = true;
    try { await services.realign(plan.id, race); applied(); }
    catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

<Modal title="Realign the plan" {close}>
  <p>{plan.name}</p>
  {#if plan.request.type === "Race"}<DateField label="Race date" bind:value={date} min={addDays(start, 1)} />{/if}
  {#if projection}
    <Bars label={`Realigned weekly volume (${unitLabel(units)})`} values={projection.weeks.map(w => distanceIn(w.miles, units))}
      phases={projection.weeks.map(w => w.phase)} />
    <details><summary>Show all {projection.weeks.length} weeks</summary>
      <ol>{#each projection.weeks as week (week.start)}<li>{week.phase} · {week.workouts.length} workouts</li>{/each}</ol>
    </details>
    <details><summary>Show workout text</summary><ol>{#each projection.weeks.flatMap(w => w.workouts).slice(0, 7) as w (w.id)}<li>{w.title} · {w.notes}</li>{/each}</ol></details>
  {:else if race && (plan.request.type !== "Race" || race > start)}<p role="status">Realigning…</p>
  {:else}<p class="error">The race date must be after the start date.</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <div class="row"><button class="primary" onclick={apply} disabled={!projection || busy}>Apply</button>
    <button class="ghost" onclick={close} disabled={busy}>Reject</button></div>
</Modal>
