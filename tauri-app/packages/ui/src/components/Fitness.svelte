<script lang="ts">
  import { displayDate, shortDate } from "../dates";
  import type { FitnessPoint, FormDisplay } from "../services/types";
  let { points, display, title = "Fitness" }: { points: FitnessPoint[]; display: FormDisplay; title?: string } = $props();
  const headingId = $props.id();
  const percent = $derived(display === "Percent of fitness");
  const current = $derived(points.filter(p => !p.projected).at(-1) ?? points[0]);
  function form(point: FitnessPoint) {
    const raw = point.fitness - point.fatigue;
    return percent && point.fitness ? Math.round(raw / point.fitness * 100) : raw;
  }
  const zones = ["High risk", "Optimal", "Grey zone", "Fresh", "Transition"];
  const series = ["fitness", "fatigue"] as const;
  const thresholds = $derived([-30, -10, 5, percent ? 25 : 20]);
  const zoneIndex = (value: number) => thresholds.filter(t => value >= t).length;
  const currentForm = $derived(current ? form(current) : 0);
  const maximum = $derived(Math.max(65, ...points.flatMap(p => [p.fitness, p.fatigue])) + 5);
  const minimum = $derived(Math.min(-35, ...points.map(form)) - 2);
  const formMax = $derived(Math.max(30, ...points.map(form)) + 2);
  const edges = $derived([minimum, ...thresholds, formMax]);
  const position = (i: number) => 4 + 490 * i / Math.max(1, points.length - 1);
  const rate = (n: number) => 104 - n / maximum * 102;
  const formY = (n: number) => 104 - (n - minimum) / (formMax - minimum) * 102;
  const anchor = $derived(points.findIndex(p => p.projected));
  const poly = (field: "fitness" | "fatigue", projected: boolean) => points.map((p, i) =>
    ((anchor === -1 && !projected) || (projected ? anchor !== -1 && i >= anchor - 1 : i < anchor))
      ? `${position(i)},${rate(p[field])}` : "").filter(Boolean).join(" ");
</script>

<section class="card stack" aria-labelledby={headingId}>
  <header class="row spread"><h2 id={headingId}>{title}</h2>
    {#if current}<small>{current.projected ? "Projected" : "Today"} · {shortDate(current.day)}</small>{/if}
  </header>
  {#if current}
    <div class="fitness-layout">
      <div class="stack">
        <div><p class="caption">Form</p>
          <div class="row"><strong class="form-value numeric">{currentForm > 0 ? "+" : ""}{currentForm}{percent ? "%" : ""}</strong>
            <span class="tag">{zones[zoneIndex(currentForm)]}</span></div>
          <small>Fitness <span class="fit">{current.fitness}</span> · Fatigue <span class="fatigue">{current.fatigue}</span></small>
        </div>
        <svg viewBox="0 0 300 32" width="100%" role="img" aria-label={`Current form zone: ${zones[zoneIndex(currentForm)]}`}>
          {#each zones as zone, i}
            <rect x={i * 60} y="8" width="57" height="7" rx="2" fill={["var(--pink)", "var(--good)", "var(--secondary)", "var(--cyan)", "var(--warning)"][i]} opacity=".65" />
            <text x={i * 60 + 28} y="29" text-anchor="middle">{zone}</text>
          {/each}
          <circle cx={zoneIndex(currentForm) * 60 + 28} cy="11.5" r="5.5" fill="var(--ink)" stroke="var(--panel)" />
        </svg>
      </div>
      <div>
        <svg viewBox="0 0 548 126" width="100%" role="img" aria-label="Fitness and fatigue over time">
          {#if anchor > 0}
            <rect x={position(anchor - 1)} y="6" width={494 - position(anchor - 1)} height="101" fill="var(--active)" opacity=".65" />
            <text x={position(anchor - 1) - 4} y="11" text-anchor="end">Today</text>
            <text x={position(anchor - 1) + 4} y="11">Projected</text>
          {/if}
          {#each series as field, i}
            <polyline points={poly(field, false)} fill="none" stroke={i ? "var(--accent)" : "var(--cyan)"} stroke-width="1.5" />
            <polyline points={poly(field, true)} fill="none" stroke={i ? "var(--accent)" : "var(--cyan)"} stroke-width="1.5" stroke-dasharray="5 3" opacity=".8" />
            <text x="498" y={rate(points[points.length - 1][field]) + (i ? -3 : 7)}>{i ? "Fatigue" : "Fitness"} {points[points.length - 1][field]}</text>
          {/each}
          {#each points as point, i}
            {#if i % Math.max(1, Math.ceil(points.length / 7)) === 0}<text x={position(i) + 2} y="120">{shortDate(point.day)}</text>{/if}
          {/each}
        </svg>
        <h3 class="caption">Form{percent ? " percent" : ""}</h3>
        <svg viewBox="0 0 500 108" width="100%" role="img" aria-label="Form over time with training zones">
          {#each zones as _, i}
            <rect x="4" y={formY(edges[i + 1])} width="490" height={formY(edges[i]) - formY(edges[i + 1])}
              fill={["var(--pink)", "var(--good)", "var(--secondary)", "var(--cyan)", "var(--warning)"][i]} opacity=".13" />
          {/each}
          <polyline points={points.map((p, i) => `${position(i)},${formY(form(p))}`).join(" ")} fill="none" stroke="var(--accent)" stroke-width="1.4" />
        </svg>
      </div>
    </div>
    <details>
      <summary>Show Fitness chart as text</summary>
      <div class="table-wrap">
        <table>
          <thead><tr><th>Date</th><th>Fitness</th><th>Fatigue</th><th>Form{percent ? " (%)" : ""}</th></tr></thead>
          <tbody>{#each points as point (point.day)}
            <tr><th scope="row">{displayDate(point.day)}{point.projected ? " · Projected" : ""}</th><td>{point.fitness}</td><td>{point.fatigue}</td><td>{form(point)}</td></tr>
          {/each}</tbody>
        </table>
      </div>
    </details>
  {:else}
    <p class="muted">No fitness on record in intervals.icu for these weeks.</p>
  {/if}
</section>

<style>
  .fitness-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 2fr); gap: var(--gap); }
  .form-value { font-size: 2.8rem; }
  .fit { color: var(--figure); }
  .fatigue { color: var(--accent); }
  svg { display: block; }
  text { fill: var(--secondary); font-size: 8px; }
  @media (max-width: 850px) { .fitness-layout { grid-template-columns: 1fr; } }
</style>
