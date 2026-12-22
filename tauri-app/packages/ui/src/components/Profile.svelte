<script lang="ts">
  import type { Workout } from "../services/types";
  let { kind }: { kind: Workout["kind"] } = $props();
  const hard = $derived(kind === "Threshold" || kind === "Intervals");
</script>

<svg viewBox="0 0 420 43" preserveAspectRatio="none" width="100%" height="43" role="img" aria-label={`${kind} workout profile`}>
  {#if hard}
    <rect x="0" y="28" width="112" height="13" rx="2" fill="var(--cyan)" />
    <rect x="114" y="8" width="90" height="33" rx="2" fill="var(--tempo)" />
    <rect x="206" y="34" width="17" height="7" rx="2" fill="var(--secondary)" />
    <rect x="225" y="8" width="91" height="33" rx="2" fill="var(--tempo)" />
    <rect x="318" y="34" width="17" height="7" rx="2" fill="var(--secondary)" />
    <rect x="337" y="28" width="83" height="13" rx="2" fill="var(--cyan)" />
  {:else}
    <rect x="0" y="22" width="420" height="19" rx="2" fill="var(--cyan)" />
  {/if}
</svg>
