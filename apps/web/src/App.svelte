<script lang="ts">
  import init, { evaluate_race } from "./wasm/runningcoach_wasm_core";

  interface PaceBand {
    fast_display: string;
    slow_display: string;
  }

  interface RaceEvaluation {
    vdot: number;
    e: PaceBand;
    m: PaceBand;
    t: PaceBand;
    i: PaceBand;
    r: PaceBand;
    rest: PaceBand;
  }

  let distanceM = $state<number | undefined>(10_000);
  let timeSec = $state<number | undefined>(3_300);
  let evaluation = $state<RaceEvaluation | null>(null);
  let error = $state("");
  let loading = $state(true);
  const ready = init()
    .then(() => {
      loading = false;
    })
    .catch((cause: unknown) => {
      loading = false;
      error = `Could not load the RunningCoach core: ${String(cause)}`;
    });

  async function recompute() {
    error = "";
    await ready;
    if (
      distanceM === undefined ||
      timeSec === undefined ||
      !Number.isFinite(distanceM) ||
      !Number.isFinite(timeSec) ||
      distanceM <= 0 ||
      timeSec <= 0
    ) {
      error = "Enter a positive race distance and time.";
      evaluation = null;
      return;
    }
    try {
      evaluation = evaluate_race(distanceM, timeSec) as RaceEvaluation;
    } catch (cause) {
      error = String(cause);
      evaluation = null;
    }
  }
</script>

<main>
  <h1>RunningCoach</h1>
  <p class="hint">Rust domain core executed through WebAssembly in the browser.</p>

  <section>
    <label>
      Race distance (m)
      <input type="number" min="1" step="any" required bind:value={distanceM} />
    </label>
    <label>
      Race time (s)
      <input type="number" min="1" step="any" required bind:value={timeSec} />
    </label>
    <button onclick={recompute} disabled={loading}>Compute VDOT &amp; zones</button>
  </section>

  {#if error}
    <pre class="error">{error}</pre>
  {:else if evaluation}
    <p>VDOT: {evaluation.vdot.toFixed(2)}</p>
    <table>
      <tbody>
        <tr><td>Easy</td><td>{evaluation.e.fast_display}–{evaluation.e.slow_display} /mi</td></tr>
        <tr><td>Marathon</td><td>{evaluation.m.fast_display}–{evaluation.m.slow_display} /mi</td></tr>
        <tr><td>Threshold</td><td>{evaluation.t.fast_display}–{evaluation.t.slow_display} /mi</td></tr>
        <tr><td>Interval</td><td>{evaluation.i.fast_display}–{evaluation.i.slow_display} /mi</td></tr>
        <tr><td>Repetition</td><td>{evaluation.r.fast_display}–{evaluation.r.slow_display} /mi</td></tr>
        <tr><td>Rest</td><td>{evaluation.rest.fast_display}–{evaluation.rest.slow_display} /mi</td></tr>
      </tbody>
    </table>
  {:else}
    <p class="hint">{loading ? "Loading the Rust core…" : "Enter a race and press Compute."}</p>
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
</style>
