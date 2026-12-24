<script lang="ts">
  import type { Recovery, RecoveryChallenge, Services } from "../services/types";
  let { recovery, locked, services }: { recovery: Recovery; locked: boolean; services: Services } = $props();
  let result = $state("");
  let error = $state("");
  let checking = $state(false);
  let challenge = $state<RecoveryChallenge | undefined>(undefined);
  async function recover(action: "check" | "sendAgain" | "release") {
    checking = true;
    result = "";
    error = "";
    try {
      if (action !== "check" && recovery.kind === "Plan" && !challenge) {
        throw new Error("Check this pending Plan write again before continuing.");
      }
      const receipt = await services.recover({
        pendingId: recovery.pendingId,
        action,
        attestation: action === "check"
          ? undefined
          : { confirmed: true, challenge: recovery.kind === "Plan" ? challenge : undefined },
      });
      if (action === "check") {
        challenge = receipt?.challenge;
        result = "Check this athlete's calendar. The earlier request could still arrive after release.";
      } else {
        challenge = undefined;
      }
    } catch (e) { error = (e as Error).message; }
    finally { checking = false; }
  }
</script>

<section class="notice stack">
  <h2>Pending write</h2>
  <p>{recovery.message}</p>
  {#if challenge}<p class="warning">{challenge.warning}</p>{/if}
  {#if result}<p role="status">{result}</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
  <div class="row">
    <button disabled={locked || checking} onclick={() => recover("check")}>{checking ? "Checking…" : "Check again"}</button>
    {#if recovery.kind === "Plan"}
      <button disabled={locked || checking || !challenge} onclick={() => recover("sendAgain")}>Send this step again</button>
    {/if}
    <button disabled={locked || checking || (recovery.kind === "Plan" && !challenge)} onclick={() => recover("release")}>I've checked intervals.icu — release</button>
  </div>
</section>
