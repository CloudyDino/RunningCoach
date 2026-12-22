<script lang="ts">
  let { label, values, ceiling, highlight, outlined = [], phases = [], away = [], ticks, stacks, planned, unit = "", ghosts, width = 540, described }: {
    label: string; values: number[]; ceiling?: number; highlight?: number; outlined?: number[]; ghosts?: (number | undefined)[];
    phases?: string[]; away?: number[]; ticks?: string[];
    stacks?: { value: number; color: string }[][]; planned?: number; unit?: string;
    /** The drawing's width in user units; a wide card passes more so its labels keep their size. */
    width?: number;
    /** What each bar is, for the chart's text version; "Week 1" and so on when not given. */
    described?: string[];
  } = $props();
  const patternId = $props.id();
  const top = 8;
  const height = 158;
  const left = 30;
  const step = $derived((width - left - 4) / Math.max(1, values.length));
  const barWidth = $derived(Math.min(step * .62, 30));
  const peak = $derived(Math.max(1, ceiling ?? 0, planned ?? 0, ...values, ...(ghosts ?? []).map(g => g ?? 0)));
  const phaseColor = (phase?: string) => phase === "Build" ? "var(--tempo)" : phase === "Peak" ? "var(--pink)"
    : phase === "Taper" ? "var(--zone-stride)" : phase ? "var(--zone-e)" : "var(--past)";
  // A nice step so the axis holds three or four gridlines, as the Kotlin chart's axis.
  const tickStep = $derived([1, 2, 5, 10, 20, 25, 50, 100, 200, 250, 500].find(s => peak / s <= 3) ?? 1000);
  const max = $derived(Math.ceil(peak / tickStep) * tickStep + (peak % tickStep === 0 ? tickStep : 0));
  const axis = $derived(Array.from({ length: Math.round(max / tickStep) + 1 }, (_, i) => i * tickStep));
  const y = (value: number) => top + height - value / max * height;
  const bars = $derived(values.map((value, i) => ({
    value, x: left + i * step + (step - barWidth) / 2, height: Math.max(away.includes(i) ? 5 : 1, (value / max) * height),
  })));
</script>

<svg viewBox={`0 0 ${width} 190`} width="100%" role="img" aria-label={label}>
  <defs>
    <pattern id={patternId} width="6" height="6" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <rect width="6" height="6" fill="var(--active)" />
      <path d="M0 0v6" stroke="var(--away)" stroke-width="2" />
    </pattern>
  </defs>
  {#each axis as tick (tick)}
    <line x1={left} x2={width - 4} y1={y(tick)} y2={y(tick)} stroke="var(--border)" opacity=".55" />
    <text x={left - 8} y={y(tick) + 3} text-anchor="end">{tick}</text>
  {/each}
  {#if ceiling !== undefined && ceiling > 0}
    <line x1={left} x2={width - 4} y1={y(ceiling)} y2={y(ceiling)} stroke="var(--secondary)" stroke-dasharray="7 6" />
    <text x={width - 6} y={y(ceiling) - 4} text-anchor="end">ceiling {Math.round(ceiling)}{unit ? ` ${unit}` : ""}</text>
  {/if}
  {#each bars as bar, i (i)}
    {#if ghosts?.[i] !== undefined}
      <rect class="ghost" x={bar.x - 4} y={y(ghosts[i]!)} width={barWidth + 8} height={ghosts[i]! / max * height} rx="3"
        fill="none" stroke="var(--secondary)" stroke-dasharray="5 4" />
    {/if}
    {#if i === highlight && planned !== undefined}
      <rect x={bar.x} y={y(planned)} width={barWidth} height={planned / max * height} rx="3" fill="var(--cyan)" opacity=".3" />
    {/if}
    {#if stacks?.[i] && !outlined.includes(i)}
      {const parts = $derived(stacks[i].filter(part => part.value > 0))}
      {#each parts as part, j (j)}
        <rect x={bar.x} y={y(parts.slice(0, j + 1).reduce((sum, item) => sum + item.value, 0))}
          width={barWidth} height={part.value / max * height} fill={part.color} rx={j === parts.length - 1 ? 3 : 0} />
      {/each}
    {:else}
      <rect x={bar.x} y={top + height - bar.height} width={barWidth} height={bar.height} rx="3"
        fill={away.includes(i) ? `url(#${patternId})` : outlined.includes(i) ? "none" : i === highlight ? "var(--cyan)"
          : phaseColor(phases[i])}
        stroke={outlined.includes(i) ? "var(--secondary)" : "none"} stroke-dasharray="5 4">
        <title>{Math.round(bar.value)}</title>
      </rect>
    {/if}
    {#if step >= 16 || i % 4 === 0}
      <text class={{ current: i === highlight }} x={bar.x + barWidth / 2} y="184" text-anchor="middle">{ticks?.[i] ?? Math.round(bar.value)}</text>
    {/if}
  {/each}
</svg>
<table class="sr-only">
  <caption>{label}</caption>
  <thead><tr><th scope="col">Bar</th><th scope="col">{unit ? `Distance (${unit})` : "Value"}</th>{#if ghosts}<th scope="col">Now</th>{/if}</tr></thead>
  <tbody>{#each values as value, i (i)}
    <tr><th scope="row">{described?.[i] ?? `Week ${i + 1}`}{outlined.includes(i) ? ", planned" : ""}{phases[i] ? `, ${phases[i]}` : ""}{away.includes(i) ? ", time off" : ""}</th>
      <td>{value.toFixed(1)}</td>{#if ghosts}<td>{ghosts[i] === undefined ? "–" : ghosts[i]!.toFixed(1)}</td>{/if}</tr>
  {/each}</tbody>
</table>

<style>
  svg { display: block; min-width: 0; }
  text { fill: var(--secondary); font-size: 8.5px; font-family: var(--mono); }
  text.current { fill: var(--cyan); font-weight: 700; }
</style>
