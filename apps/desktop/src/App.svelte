<script lang="ts">
  import { invoke } from "@tauri-apps/api/core";

  interface PaceBand {
    fast_sec_per_mi: number;
    slow_sec_per_mi: number;
    fast_display: string;
    slow_display: string;
  }

  interface PaceZones {
    vdot: number;
    e: PaceBand;
    m: PaceBand;
    t: PaceBand;
    i: PaceBand;
    r: PaceBand;
    rest: PaceBand;
  }

  let distanceM = $state<number | undefined>(10000);
  let timeSec = $state<number | undefined>(3300);
  let zones = $state<PaceZones | null>(null);
  let vdot = $state<number | null>(null);
  let error = $state<string>("");

  async function recompute() {
    error = "";
    if (
      distanceM === undefined ||
      timeSec === undefined ||
      !Number.isFinite(distanceM) ||
      !Number.isFinite(timeSec) ||
      distanceM <= 0 ||
      timeSec <= 0
    ) {
      error = "Enter a positive race distance and time.";
      zones = null;
      vdot = null;
      return;
    }
    try {
      vdot = await invoke<number>("vdot_from_race", { distanceM, timeSec });
      zones = await invoke<PaceZones>("pace_zones", { vdot });
    } catch (e) {
      error =
        typeof e === "object" && e !== null && "message" in e
          ? String((e as { message: unknown }).message)
          : String(e);
      zones = null;
      vdot = null;
    }
  }

  function fmtBand(b: PaceBand | undefined): string {
    if (!b) return "—";
    return `${b.fast_display}–${b.slow_display} /mi`;
  }
</script>

<main>
  <h1>RunningCoach</h1>
  <p class="hint">
    Tauri 2 + Svelte shell. The domain logic lives in the Rust workspace (<code>crates/domain</code>); this panel is
    a smoke test of the bridge while the UI grows.
  </p>

  <section>
    <label>
      Race distance (m)
      <input type="number" min="1" step="any" required bind:value={distanceM} />
    </label>
    <label>
      Race time (s)
      <input type="number" min="1" step="any" required bind:value={timeSec} />
    </label>
    <button onclick={recompute}>Compute VDOT &amp; zones</button>
  </section>

  {#if error}
    <pre class="error">{error}</pre>
  {:else if zones && vdot !== null}
    <p>VDOT: {vdot.toFixed(2)}</p>
    <table>
      <tbody>
        <tr><td>Easy</td><td>{fmtBand(zones.e)}</td></tr>
        <tr><td>Marathon</td><td>{fmtBand(zones.m)}</td></tr>
        <tr><td>Threshold</td><td>{fmtBand(zones.t)}</td></tr>
        <tr><td>Interval</td><td>{fmtBand(zones.i)}</td></tr>
        <tr><td>Repetition</td><td>{fmtBand(zones.r)}</td></tr>
        <tr><td>Rest</td><td>{fmtBand(zones.rest)}</td></tr>
      </tbody>
    </table>
  {:else}
    <p class="hint">Enter a race and press Compute.</p>
  {/if}
</main>

<style>
  main {
    font-family: system-ui, sans-serif;
    max-width: 640px;
    margin: 2rem auto;
    padding: 0 1rem;
  }
  section {
    display: flex;
    gap: 0.75rem;
    align-items: end;
    flex-wrap: wrap;
    margin: 1rem 0;
  }
  label {
    display: flex;
    flex-direction: column;
    font-size: 0.85rem;
    gap: 0.25rem;
  }
  input {
    width: 9rem;
    padding: 0.3rem 0.4rem;
  }
  button {
    padding: 0.35rem 0.9rem;
  }
  table {
    border-collapse: collapse;
    margin-top: 0.5rem;
  }
  td {
    padding: 0.2rem 1rem 0.2rem 0;
    border-bottom: 1px solid #eee;
  }
  .hint {
    color: #666;
  }
  .error {
    color: #b00020;
    white-space: pre-wrap;
  }
  code {
    background: #f4f4f4;
    padding: 0 0.25rem;
  }
</style>