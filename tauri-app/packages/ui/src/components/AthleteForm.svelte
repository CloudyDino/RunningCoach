<script lang="ts">
  import type { Athlete, Services } from "../services/types";
  let { services, onAdded }: { services: Services; onAdded?: () => void } = $props();
  let id = $state("");
  let athlete = $state.raw<Athlete>();
  let error = $state("");
  let busy = $state(false);
  let lookupError = $state("");
  $effect(() => {
    const value = id.trim().toLowerCase();
    athlete = undefined;
    lookupError = "";
    if (!value) return;
    let active = true;
    const timer = setTimeout(async () => {
      try {
        const found = await services.lookupAthlete(value);
        if (active) athlete = found;
      } catch (e) { if (active) lookupError = (e as Error).message; }
    }, 250);
    return () => { active = false; clearTimeout(timer); };
  });
  async function add(event: SubmitEvent) {
    event.preventDefault();
    if (!athlete || busy) return;
    busy = true;
    error = "";
    try { await services.addAthlete(athlete); id = ""; onAdded?.(); }
    catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

<form class="stack" onsubmit={add}>
  <label class="field">Athlete id <input bind:value={id} placeholder="Athlete id, for example i123456" /></label>
  {#if athlete}<p role="status">{athlete.name}</p>{/if}
  {#if error || lookupError}<p class="error" role="alert">{error || lookupError}</p>{/if}
  <div><button class="primary" disabled={!athlete || athlete.id !== id.trim().toLowerCase() || busy}>Add athlete</button></div>
</form>
