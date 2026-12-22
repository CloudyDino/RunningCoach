<script lang="ts">
  import { profileBlocks } from "../services/steps";
  import type { Step } from "../services/steps";
  import type { Workout } from "../services/types";
  let { kind, steps }: { kind: Workout["kind"]; steps?: Step[] } = $props();
  const fallback = $derived<Step[]>(kind === "Threshold" || kind === "Intervals"
    ? [{ label: "warm up", zone: "Easy", seconds: 1100 }, { label: "work", zone: "Threshold", reps: 2, steps: [
      { label: "work", zone: "Threshold", seconds: 900 }, { label: "jog", zone: "Rest", seconds: 180 }] },
    { label: "cool down", zone: "Easy", seconds: 830 }]
    : [{ label: "run", zone: "Easy", seconds: 1 }]);
  const blocks = $derived(profileBlocks(steps?.length ? steps : fallback));
  const width = 420;
</script>

<svg viewBox={`0 0 ${width} 43`} preserveAspectRatio="none" width="100%" height="43" role="img" aria-label={`${kind} workout profile`}>
  {#each blocks as block, i (i)}
    <rect x={block.x * width + (i ? 1.5 : 0)} y={41 - block.height} width={Math.max(1, block.width * width - (i ? 3 : 0))}
      height={block.height} rx="2" fill={block.color} />
  {/each}
</svg>
