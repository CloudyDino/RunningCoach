<script lang="ts">
  let { label, values, ceiling, highlight, outlined = [], phases = [], away = [], ticks, stacks, planned }: {
    label: string; values: number[]; ceiling?: number; highlight?: number; outlined?: number[];
    phases?: string[]; away?: number[]; ticks?: string[];
    stacks?: { value: number; color: string }[][]; planned?: number;
  } = $props();
  const patternId = $props.id();
  const top = 14;
  const height = 153;
  const width = 540;
  const left = 32;
  const step = $derived((width - left - 7) / Math.max(1, values.length));
  const max = $derived(Math.max(10, Math.ceil(Math.max(ceiling ?? 0, planned ?? 0, ...values) / 10) * 10));
  const y = (value: number) => top + height - value / max * height;
  const bars = $derived(values.map((value, i) => ({
    value, x: left + i * step + step * .14, height: Math.max(away.includes(i) ? 5 : 1, (value / max) * height),
  })));
</script>

<svg viewBox={`0 0 ${width} 187`} width="100%" role="img" aria-label={`${label}: ${values.map(Math.round).join(", ")}`}>
  <defs>
    <pattern id={patternId} width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <rect width="6" height="6" fill="var(--active)" />
      <path d="M0 0v6" stroke="var(--away)" stroke-width="2" />
    </pattern>
  </defs>
  {#each [max, max * 2 / 3, max / 3, 0] as tick}
    <line x1={left} x2={width - 7} y1={y(tick)} y2={y(tick)} stroke="var(--border)" opacity=".55" />
    <text x={left - 7} y={y(tick) + 3} text-anchor="end">{Math.round(tick)}</text>
  {/each}
  {#if ceiling !== undefined && ceiling > 0}
    <line x1={left} x2={width - 7} y1={y(ceiling)} y2={y(ceiling)} stroke="var(--secondary)" stroke-dasharray="6 6" />
    <text x={width - 8} y={y(ceiling) - 4} text-anchor="end">ceiling {Math.round(ceiling)}</text>
  {/if}
  {#each bars as bar, i}
    {#if stacks?.[i]}
      {#each stacks[i] as part, j}
        <rect x={bar.x} y={y(stacks[i].slice(0, j + 1).reduce((sum, item) => sum + item.value, 0))}
          width={step * .72} height={part.value / max * height} fill={part.color} />
      {/each}
    {:else}
      <rect x={bar.x} y={top + height - bar.height} width={step * .72} height={bar.height} rx="2"
        fill={away.includes(i) ? `url(#${patternId})` : outlined.includes(i) ? "none" : i === highlight ? "var(--cyan)"
          : phases[i] === "Build" ? "var(--accent)" : phases[i] === "Taper" ? "var(--tempo)" : "var(--past)"}
        stroke={outlined.includes(i) ? "var(--secondary)" : "none"} stroke-dasharray="4 4">
        <title>{Math.round(bar.value)}</title>
      </rect>
    {/if}
    {#if i === highlight && planned !== undefined}
      <rect x={bar.x} y={y(planned)} width={step * .72} height={planned / max * height} rx="2"
        fill="none" stroke="var(--cyan)" stroke-dasharray="3 3" />
    {/if}
    {#if step >= 16 || i % 4 === 0}<text x={bar.x + step * .36} y="182" text-anchor="middle">{ticks?.[i] ?? Math.round(bar.value)}</text>{/if}
  {/each}
</svg>

<style>
  svg { display: block; min-width: 0; }
  text { fill: var(--secondary); font-size: 8px; font-family: var(--mono); }
</style>
