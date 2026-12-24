<script lang="ts">
  import { displayDate, shortDate, weekday, weekdays } from "../dates";
  import type { FitnessState } from "../services/types";
  let { fitness, title = "Fitness", formChart = false }: { fitness: FitnessState; title?: string; formChart?: boolean } = $props();
  const headingId = $props.id();
  const points = $derived(fitness.points);
  const percent = $derived(fitness.percent);
  const current = $derived(fitness.current);
  const zones = $derived(fitness.zones);
  const floors = $derived(fitness.floors);
  const zoneColors = ["var(--danger)", "var(--good)", "var(--history)", "var(--cyan)", "var(--warning)"];
  const scale = $derived<[number, number]>(percent ? [-40, 30] : [-40, 35]);
  const share = (value: number) => (Math.min(Math.max(value, scale[0]), scale[1]) - scale[0]) / (scale[1] - scale[0]);
  const edges = $derived([scale[0], ...floors, scale[1]]);
  const figure = (value: number | null | undefined) => value == null ? "–" : `${Math.round(value)}`.replace("-", "−");
  const displayForm = (point: FitnessState["points"][number]) =>
    point.formDisplay !== undefined ? point.formDisplay : point.form;
  const plotForm = (point: FitnessState["points"][number]) =>
    point.formPlot !== undefined ? point.formPlot : point.form;
  const currentForm = $derived(current ? displayForm(current) : null);
  const currentPlotForm = $derived(current ? plotForm(current) ?? 0 : 0);

  const chartWidth = 640;
  const plotRight = 560;
  const plotHeight = 100;
  const maximum = $derived(Math.max(...points.flatMap(p => [p.fitness, p.fatigue])) * 1.05);
  const minimum = $derived(Math.min(...points.flatMap(p => [p.fitness, p.fatigue])) * .9);
  const x = (i: number) => 4 + (plotRight - 4) * i / Math.max(1, points.length - 1);
  const rate = (n: number) => 22 + plotHeight - (n - minimum) / Math.max(1, maximum - minimum) * plotHeight;
  const anchor = $derived(points.findIndex(p => p.projected));
  const todayIndex = $derived(anchor === -1 ? points.length - 1 : anchor - 1);
  const line = (field: "fitness" | "fatigue", projected: boolean) => points
    .map((p, i) => (projected ? i >= Math.max(0, todayIndex) : i <= todayIndex) ? `${x(i)},${rate(p[field])}` : "")
    .filter(Boolean).join(" ");
  const mondays = $derived(points.map((p, i) => ({ p, i })).filter(({ p }) => weekday(p.day) === 0));
  const formMin = $derived(Math.min(scale[0], ...points.map(plotForm).filter((v): v is number => v != null)));
  const formMax = $derived(Math.max(scale[1], ...points.map(plotForm).filter((v): v is number => v != null)));
  const formY = (n: number) => 6 + 96 - (n - formMin) / (formMax - formMin) * 96;
  const last = $derived(points.at(-1));
</script>

<section class="card stack" aria-labelledby={headingId}>
  <header class="row spread"><h2 id={headingId}>{title}</h2>
    {#if current}<small>{current.projected ? "Projected" : "Today"} · {weekdays[weekday(current.day)]} {shortDate(current.day)}</small>{/if}
  </header>
  {#if current}
    <div class="fitness-layout">
      <div class="stack summary">
        <div><p class="caption">Form</p>
          <div class="row"><strong class="form-value numeric">{figure(currentForm)}{percent ? "%" : ""}</strong>
            <span class="tag">{current.zone}</span></div>
          <small>Fitness <span class="fit">{Math.round(current.fitness)}</span> · Fatigue <span class="fatigue">{Math.round(current.fatigue)}</span></small>
        </div>
        <svg viewBox="0 0 300 34" width="100%" role="img" aria-label={`Form zone: ${current.zone}`}>
          {#each zones as zone, i (zone)}
            {const from = $derived(share(edges[i]) * 300)}
            {const to = $derived(share(edges[i + 1]) * 300)}
            <rect x={from + 1} y="6" width={Math.max(1, to - from - 2)} height="7" rx="2" fill={zoneColors[i]} opacity=".5" />
            <text x={(from + to) / 2} y="30" text-anchor="middle">{zone}</text>
          {/each}
          {#if currentForm != null}<circle cx={share(currentPlotForm) * 300} cy="9.5" r="5.5" fill="var(--ink)" stroke="var(--panel)" stroke-width="1.5" />{/if}
        </svg>
      </div>
      <div>
        <svg viewBox={`0 0 ${chartWidth} 146`} width="100%" role="img" aria-label="Fitness and fatigue over time">
          {#if anchor > 0}
            <rect x={x(todayIndex)} y="20" width={plotRight - x(todayIndex)} height={plotHeight + 4} fill="var(--active)" opacity=".6" />
            <line x1={x(todayIndex)} x2={x(todayIndex)} y1="16" y2={plotHeight + 30} stroke="var(--secondary)" />
            <text x={x(todayIndex) - 5} y="12" text-anchor="end">Today</text>
            <text x={x(todayIndex) + 5} y="12">Projected</text>
          {/if}
          {#each ["fatigue", "fitness"] as const as field (field)}
            {const color = $derived(field === "fitness" ? "var(--cyan)" : "var(--accent)")}
            <polyline points={line(field, false)} fill="none" stroke={color} stroke-width="1.8" stroke-linejoin="round" />
            <polyline points={line(field, true)} fill="none" stroke={color} stroke-width="1.6" stroke-dasharray="5 4" opacity=".75" />
            {#if todayIndex >= 0}<circle cx={x(todayIndex)} cy={rate(points[todayIndex][field])} r="3.2" fill={color} />{/if}
            {#if last}
              <text class={field} x={plotRight + 6} y={rate(last[field]) + (field === "fatigue" ? -3 : 9)}>{field === "fitness" ? "Fitness" : "Fatigue"} {Math.round(last[field])}</text>
            {/if}
          {/each}
          {#each mondays as { p, i } (p.day)}
            <text x={x(i)} y="142" text-anchor="middle">{shortDate(p.day)}</text>
          {/each}
        </svg>
        {#if formChart}
          <h3 class="caption">Form{percent ? " percent" : ""}</h3>
          <svg viewBox={`0 0 ${chartWidth} 108`} width="100%" role="img" aria-label="Form over time with training zones">
            {#each zones as zone, i (zone)}
              {const low = $derived(i ? floors[i - 1] : formMin)}
              {const high = $derived(i < floors.length ? floors[i] : formMax)}
              <rect x="4" y={formY(high)} width={plotRight - 4} height={formY(low) - formY(high)} fill={zoneColors[i]} opacity=".12" />
            {/each}
            <polyline points={points.flatMap((p, i) => plotForm(p) == null ? [] : [`${x(i)},${formY(plotForm(p)!)}`]).join(" ")} fill="none" stroke="var(--accent)" stroke-width="1.5" />
          </svg>
        {/if}
      </div>
    </div>
    <details>
      <summary>Show Fitness chart as text</summary>
      <div class="table-wrap">
        <table>
          <thead><tr><th>Date</th><th>Fitness</th><th>Fatigue</th><th>Form{percent ? " (%)" : ""}</th></tr></thead>
          <tbody>{#each points as point (point.day)}
            <tr><th scope="row">{displayDate(point.day)}{point.projected ? " · Projected" : ""}</th><td>{Math.round(point.fitness)}</td><td>{Math.round(point.fatigue)}</td><td>{figure(displayForm(point))}</td></tr>
          {/each}</tbody>
        </table>
      </div>
    </details>
  {:else}
    <p class="muted">No fitness on record in intervals.icu for these weeks.</p>
  {/if}
</section>

<style>
  .fitness-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 2fr); gap: calc(var(--gap) * 2); align-items: center; }
  .form-value { font-size: 2.8rem; }
  .fit, text.fitness { color: var(--figure); fill: var(--cyan); }
  .fatigue, text.fatigue { color: var(--accent); fill: var(--accent); }
  svg { display: block; }
  text { fill: var(--secondary); font-size: 9.5px; }
  .summary text { font-size: 8.5px; }
  @media (max-width: 999px) { .fitness-layout { grid-template-columns: 1fr; } }
</style>
