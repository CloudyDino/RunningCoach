<script lang="ts">
  import Bars from "../components/Bars.svelte";
  import Fitness from "../components/Fitness.svelte";
  import Profile from "../components/Profile.svelte";
  import { addDays, daysBetween, shortDate, today, weekday, weekdays, weekStart } from "../dates";
  import type { Day } from "../dates";
  import { distance, distanceIn, duration, unitLabel } from "../format";
  import type { AppState, Services, Tab } from "../services/types";
  let { session, services, navigate }: { session: AppState; services: Services; navigate: (tab: Tab) => void } = $props();
  const dashboard = $derived(session.connection ? services.dashboard() : undefined);
  const plan = $derived(session.athlete.plans.find(p => p.id === session.athlete.appliedPlanId));
  const seasonStep = $derived(650 / (plan?.weeks.length || 1));
  const monday = weekStart(today);
  const weekIndex = $derived(plan ? plan.weeks.findIndex(w => w.start === monday) : -1);
  const units = $derived(session.preferences.units);
  const history = $derived(dashboard?.weeklyDistance ?? []);
  const chartHistory = $derived(history.map(w => w.easy + w.quality + w.unplanned));
  const chartFuture = $derived(weekIndex >= 0 ? plan?.weeks.slice(weekIndex + 1, weekIndex + 5) ?? [] : []);
  const thisWeek = $derived(chartHistory.at(-1) ?? 0);
  const planned = $derived(weekIndex >= 0 ? plan?.weeks[weekIndex] : undefined);
  const done = $derived(dashboard?.runs.filter(r => r.day >= monday && r.day <= today &&
    (!planned || planned.workouts.some(w => w.id === r.workoutId))).length ?? 0);
  const average = $derived(chartHistory.slice(0, -1).reduce((sum, miles) => sum + miles, 0) /
    Math.max(1, chartHistory.length - 1));
  const chartStacks = $derived(history.map(w => [
    { value: distanceIn(w.unplanned, units), color: "var(--history)" },
    { value: distanceIn(w.easy, units), color: "var(--cyan)" },
    { value: distanceIn(w.quality, units), color: "var(--tempo)" },
  ]));
  const workout = $derived(dashboard?.upcoming.find(w => w.day === today));
  const tomorrow = $derived(dashboard?.upcoming.find(w => w.day === addDays(today, 1)));
  const nextDays = $derived(Array.from({ length: 7 }, (_, i) => {
    const day = addDays(today, i);
    return { day, title: dashboard?.upcoming.find(w => w.day === day)?.title ?? "Rest" };
  }));
  const openCount = $derived(session.athlete.suggestions.filter(s => s.status === "Open").length);
  const displayShort = (day: Day) => `${weekdays[weekday(day)]} ${shortDate(day)}`;
</script>

{#if dashboard}
  {#if plan}
    <section class="card season">
      <div><p class="caption">Plan</p>
        <h2>{plan.name}</h2>
        {#if dashboard.race}<small class="race-date">{shortDate(dashboard.race.day)} · {daysBetween(today, dashboard.race.day)} days to race</small>{/if}
      </div>
      <svg viewBox="0 0 650 38" width="100%" role="img" aria-label={`Season: week ${weekIndex + 1} of ${plan.weeks.length}`}>
        {#each plan.weeks as week, i (week.start)}
          <rect x={i * seasonStep + 1} y="15" rx="3" width={Math.max(1, seasonStep - 3)} height="12"
            fill={week.away ? "var(--away)" : "var(--cyan)"}
            opacity={i < weekIndex ? ".55" : "1"}><title>Week {i + 1} · {week.phase}</title></rect>
        {/each}
        {#if weekIndex >= 0}
          <line x1={(weekIndex + .5) * seasonStep} x2={(weekIndex + .5) * seasonStep} y1="11" y2="31" stroke="var(--ink)" stroke-width="2" />
          <text x={(weekIndex + .5) * seasonStep} y="9" text-anchor="middle">you · wk {weekIndex + 1}</text>
        {/if}
      </svg>
      <div class="season-count"><strong class="figure">{Math.max(0, plan.weeks.length - Math.max(0, weekIndex))}</strong> <small>weeks left</small></div>
    </section>
  {/if}
  <div class="week">
    <section class="stack figures" aria-label="This week">
      <p class="caption">This week · {shortDate(monday)} – {shortDate(addDays(monday, 6))} {monday.slice(0, 4)}</p>
      <p><strong class="big">{distanceIn(thisWeek, units).toFixed(1)}</strong> <span class="muted unit">{unitLabel(units)}</span></p>
      {#if planned}<p>{done} of {planned.workouts.length} planned runs done, {distance(Math.max(0, planned.miles - thisWeek), units)} to go.</p>
      {:else}<p>{done} {done === 1 ? "run" : "runs"} this week.</p>{/if}
      <div class="row metrics">
        <div><p class="caption">Last week</p><strong>{distance(chartHistory.at(-2) ?? 0, units)}</strong></div>
        <div><p class="caption">12-wk avg</p><strong>{distance(average, units)}</strong></div>
        <div><p class="caption">Runs</p><strong>{dashboard.runs.length}</strong> <small>in 13 wk</small></div>
      </div>
    </section>
    <section class="card stack">
      <h2>Running distance by week</h2>
      <div class="row muted legend"><span>Easy</span><span>Threshold and faster</span><span>Not in the plan</span><span>Planned</span><span>Ceiling</span></div>
      {#if chartHistory.length}
        <Bars label={`Running distance by week (${unitLabel(units)})`}
          values={[...chartHistory, ...chartFuture.map(w => w.miles)].map(v => distanceIn(v, units))}
          ticks={[...history, ...chartFuture].map(w => String(Number(w.start.slice(-2))))} stacks={chartStacks}
          planned={planned ? distanceIn(planned.miles, units) : undefined}
          highlight={history.length - 1} outlined={chartFuture.map((_, i) => i + history.length)}
          ceiling={distanceIn(session.preferences.ceiling, units)} />
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
  </div>
  <div class="today-grid">
    <section class="card stack">
      <p class="caption">Today · {displayShort(today)}</p>
      {#if workout}
        <div class="row spread"><h2>{workout.title}</h2><strong class="numeric">{distance(workout.miles, units)}</strong></div>
        <Profile kind={workout.kind} />
        <p class="muted workout-notes">{workout.notes.replaceAll("\n", " · ")}</p>
        {#if tomorrow}<small>Tomorrow: {tomorrow.title}</small>{/if}
        <div><button class="ghost" onclick={() => navigate("Calendar")}>Open Calendar</button></div>
      {:else if plan}<h2>Rest day</h2>
      {:else}<p class="muted">No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.</p><div><button onclick={() => navigate("Plan")}>Open Plan</button></div>{/if}
    </section>
    <section class="card stack">
      <p class="caption">Readiness · last 7 days</p>
      {#if dashboard.readiness.length}
        <div><h2>{workout?.kind === "Threshold" ? "Ready for today's threshold session" : "Ready to train"}</h2>
          <small>All three are within your normal range.</small></div>
        <div class="readiness">
          {#each dashboard.readiness as metric (metric.label)}
            <span>{metric.label}</span>
            <svg viewBox="0 0 130 14" width="100%" height="14" aria-hidden="true">
              <rect x="0" y="5" width="130" height="5" rx="2" fill="var(--active)" />
              <rect x="34" y="5" width="61" height="5" rx="2" fill="var(--good)" opacity=".52" />
              <line x1={metric.percent * 1.3} x2={metric.percent * 1.3} y1="2" y2="13" stroke="var(--ink)" stroke-width="2" />
            </svg>
            <strong class="numeric">{metric.value}</strong>
          {/each}
        </div>
        <details><summary>Show 14-day trends</summary>
          {#each dashboard.readiness as metric (metric.label)}
            <h3>{metric.label}</h3>
            <svg viewBox="0 0 200 30" width="100%" height="35" role="img" aria-label={`${metric.label}: ${metric.trend.join(", ")}`}>
              <polyline points={metric.trend.map((p, i) => `${i * 15},${27 - (p - Math.min(...metric.trend)) * 25 / Math.max(1, Math.max(...metric.trend) - Math.min(...metric.trend))}`).join(" ")}
                fill="none" stroke="var(--cyan)" stroke-width="1.5" />
            </svg>
          {/each}
        </details>
      {:else}<p class="muted">Not enough wellness data</p>{/if}
    </section>
    <section class="card stack">
      <h2>Suggestions</h2>
      {#if openCount}<button class="ghost suggestions-link" onclick={() => navigate("Suggestions")}>{openCount} {openCount === 1 ? "suggestion" : "suggestions"} to review ›</button>
      {:else}<p class="muted">No suggestions right now.</p>{/if}
    </section>
  </div>
  <Fitness points={dashboard.fitness} display={session.preferences.form} />
  <div class="columns">
    <section class="card stack">
      <h2>Recent runs</h2>
      {#if dashboard.runs.length}
        <div class="table-wrap"><table>
          <thead><tr><th>Date</th><th>Run</th><th>Distance</th><th>Time</th></tr></thead>
          <tbody>{#each dashboard.runs.slice(0, 7) as run (run.id)}
            <tr><td>{shortDate(run.day)}</td><td>{run.title}</td><td class="numeric">{distance(run.miles, units)}</td><td class="numeric">{duration(run.minutes)}</td></tr>
          {/each}</tbody>
        </table></div>
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
    <section class="card stack">
      <h2>Current paces</h2>
      {#if dashboard.runs.length}
        <p class="figure">VDOT 41.1</p>
        <table><tbody>{#each [["Easy", 530, 580], ["Marathon", 463, 485], ["Threshold", 425, 435], ["Interval", 392, 410]] as [label, fast, slow]}
          <tr><th scope="row">{label}</th><td class="numeric">{duration(Number(fast) / 60 / distanceIn(1, units))}–{duration(Number(slow) / 60 / distanceIn(1, units))} /{unitLabel(units)}</td></tr>
        {/each}</tbody></table>
      {:else}<p class="muted">No anchor</p>{/if}
    </section>
    <section class="card stack">
      <h2>Next 7 days</h2>
      <table><tbody>{#each nextDays as next (next.day)}
        <tr><th scope="row">{displayShort(next.day)}</th><td>{next.title}</td></tr>
      {/each}</tbody></table>
    </section>
  </div>
{/if}

<style>
  .season { display: grid; grid-template-columns: minmax(125px, 1fr) minmax(200px, 2fr) auto; gap: var(--gap); align-items: center; }
  .season h2 { margin: 4px 0; }
  .season-count { display: grid; justify-items: end; }
  .race-date { display: none; }
  svg text { fill: var(--ink); font: 10px var(--mono); }
  .week { display: grid; grid-template-columns: minmax(215px, 3fr) minmax(0, 5fr); gap: var(--gap); align-items: center; }
  .big { color: var(--figure); font-size: clamp(3.55rem, 6.4vw, 5.2rem); line-height: 1.05; }
  .unit { font-size: 1.55rem; }
  .figures > p:not(.caption) { font-size: 1.35rem; }
  .metrics { gap: 18px; }
  .legend span::before { content: ""; display: inline-block; width: 9px; height: 9px; background: var(--cyan); border-radius: 2px; margin-right: 5px; }
  .legend span:nth-child(2)::before { background: var(--tempo); }
  .legend span:nth-child(3)::before { background: var(--history); }
  .legend span:nth-child(4)::before { background: none; border: 1px dashed var(--secondary); }
  .legend span:nth-child(5)::before { height: 1px; background: none; border-top: 1px dashed var(--secondary); vertical-align: middle; }
  .today-grid { display: grid; grid-template-columns: 5fr 4fr 3fr; gap: var(--gap); }
  .today-grid h2 { font-size: 1.17rem; }
  .readiness { display: grid; grid-template-columns: auto minmax(0, 1fr) auto; gap: 8px; align-items: center; }
  .readiness strong { text-align: right; }
  .suggestions-link { text-align: left; }
  @media (max-width: 939px) {
    .today-grid, .week { grid-template-columns: 1fr; }
  }
  @media (max-width: 599px) {
    .season { grid-template-columns: 1fr; }
    .race-date { display: block; }
    .season-count { display: none; }
  }
</style>
