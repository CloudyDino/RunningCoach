<script lang="ts">
  import type { Recovery, Services } from "../services/types";
  let { recovery, locked, services }: { recovery: Recovery; locked: boolean; services: Services } = $props();
  let result = $state("");
  let error = $state("");
  let checking = $state(false);
  async function recover(action: "check" | "release") {
    checking = true;
    result = "";
    error = "";
    try {
      await services.recover({
        pendingId: recovery.pendingId,
        action,
        attestation: action === "release" ? { confirmed: true } : undefined,
      });
      if (action === "check") result = "Check this athlete's calendar. The earlier request could still arrive after release.";
    } catch (e) { error = (e as Error).message; }
    finally { checking = false; }
  }
</script>

<section class="notice stack">
  <h2>Pending write</h2>
  <p>{recovery.message}</p>
  {#if result}<p role="status">{result}</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <div class="row">
    <button disabled={locked || checking} onclick={() => recover("check")}>{checking ? "Checking…" : "Check again"}</button>
    <button disabled={locked || checking} onclick={() => recover("release")}>I've checked intervals.icu — release</button>
  </div>
</section>
