<script lang="ts">
  import { untrack } from "svelte";
  import { goalValid } from "../planForm";
  import type { Plan, Services } from "../services/types";
  let { plan, services, close }: { plan: Plan; services: Services; close: () => void } = $props();
  let goal = $state(untrack(() => plan.request.goal));
  let busy = $state(false);
  let error = $state("");
  async function save(e: SubmitEvent) {
    e.preventDefault();
    if (!goalValid(goal)) { error = "Enter a time as h:mm:ss or m:ss."; return; }
    busy = true;
    try { await services.updateGoal(plan.id, goal.trim()); close(); }
    catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

<form class="stack" onsubmit={save}>
  <label class="field">Goal time <input bind:value={goal} placeholder="h:mm:ss" aria-invalid={error ? true : undefined} /></label>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <div class="row"><button class="primary" disabled={busy}>Save goal</button><button type="button" class="ghost" onclick={close}>Cancel</button></div>
</form>
