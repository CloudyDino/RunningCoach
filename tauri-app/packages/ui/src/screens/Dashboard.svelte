<script lang="ts">
  import Bars from "../components/Bars.svelte";
  import Fitness from "../components/Fitness.svelte";
  import Icon from "../components/Icon.svelte";
  import Profile from "../components/Profile.svelte";
  import { addDays, displayDate, shortDate, today, weekday, weekdays, weekStart } from "../dates";
  import type { Day } from "../dates";
  import { distance, distanceIn, duration, paceRange, paceValue, unitLabel } from "../format";
  import { usePageHeader } from "../header.svelte";
  import { countdown, marker, planWeek, position, season, spans, weeksLeftText } from "../season";
  import type { SeasonWeek } from "../season";
  import { mainSet, stepRows, zoneCode, zoneColor } from "../services/steps";
  import type { AppState, Services, Tab, Workout } from "../services/types";
  import { actionableCount, countOf, suggestionSummary } from "../summary";
  let { session, services, navigate }: { session: AppState; services: Services; navigate: (tab: Tab) => void } = $props();
  const dashboard = $derived(session.connection ? services.dashboard() : undefined);
  const plan = $derived(session.athlete.plans.find(p => p.id === session.athlete.appliedPlanId));
  const strip = $derived(plan ? season(plan) : undefined);
  usePageHeader(() => ({ detail: plan && strip ? [plan.name, planWeek(strip)].filter(Boolean).join(", ") : undefined }));
  const monday = weekStart(today);
  const weekIndex = $derived(plan ? plan.weeks.findIndex(w => w.start === monday) : -1);
  const units = $derived(session.preferences.units);
  const history = $derived(dashboard?.weeklyDistance ?? []);
  const chartHistory = $derived(history.map(w => w.easy + w.quality + w.unplanned));
  const chartFuture = $derived(weekIndex >= 0 ? plan?.weeks.slice(weekIndex + 1, weekIndex + 5) ?? [] : []);
  const thisWeek = $derived(chartHistory.at(-1) ?? 0);
  const planned = $derived(weekIndex >= 0 ? plan?.weeks[weekIndex] : undefined);
  const doneIds = $derived(new Set(dashboard?.runs.map(r => r.workoutId).filter(Boolean)));
  const done = $derived(planned ? planned.workouts.filter(w => doneIds.has(w.id)).length
    : dashboard?.runs.filter(r => r.day >= monday && r.day <= today).length ?? 0);
  const toGo = $derived(planned ? planned.workouts.filter(w => !doneIds.has(w.id)).reduce((sum, w) => sum + w.miles, 0) : 0);
  const average = $derived(chartHistory.slice(0, -1).reduce((sum, miles) => sum + miles, 0) / Math.max(1, chartHistory.length - 1));
  const runCount = $derived(dashboard?.runs.filter(r => r.day >= addDays(monday, -84)).length ?? 0);
  const chartStacks = $derived(history.map(w => [
    { value: distanceIn(w.unplanned, units), color: "var(--history)" },
    { value: distanceIn(w.easy, units), color: "var(--cyan)" },
    { value: distanceIn(w.quality, units), color: "var(--tempo)" },
  ]));
  const period = $derived(history.length ? `${shortDate(history[0].start)} – ${shortDate(addDays((chartFuture.at(-1) ?? history.at(-1))!.start, 6))} ${addDays((chartFuture.at(-1) ?? history.at(-1))!.start, 6).slice(0, 4)}` : "");
  const workout = $derived(dashboard?.upcoming.find(w => w.day === today));
  const workoutSet = $derived(workout?.steps ? mainSet(workout.steps) : undefined);
  const next = $derived(dashboard?.upcoming.find(w => w.day > today));
  const nextDays = $derived(Array.from({ length: 7 }, (_, i) => {
    const day = addDays(today, i);
    return { day, workout: dashboard?.upcoming.find(w => w.day === day) };
  }));
  const summary = $derived(suggestionSummary(session.athlete.suggestions));
  const count = $derived(actionableCount(session.athlete.suggestions));
  const recent = $derived(dashboard?.runs.slice(0, 10) ?? []);
  const dayLabel = (day: Day) => `${weekdays[weekday(day)]} ${Number(day.slice(-2))}`;
  const kindColor = (kind: Workout["kind"]) => kind === "Threshold" ? zoneColor.Threshold : kind === "Intervals" ? zoneColor.Interval
    : kind === "Race" ? "var(--race-color)" : kind === "Strength" ? zoneColor.Rest : zoneColor.Easy;
  const seasonColor = (week: SeasonWeek) => week.race ? "var(--race-color)" : week.phase === "Peak" ? "var(--pink)"
    : week.phase === "Build" ? "var(--tempo)" : week.phase === "Taper" ? "var(--accent)" : "var(--past)";
  const sliceStep = $derived(strip ? 100 / strip.weeks.length : 0);
  const readinessTitle = $derived(!dashboard?.readiness ? "" : dashboard.readiness.verdict === "Easier" ? "Take it easier today"
    : dashboard.readiness.verdict === "Unknown" ? "Not enough wellness data"
      : !workout ? "Ready to train" : workout.kind === "Threshold" ? "Ready for today's threshold session"
        : workout.kind === "Intervals" ? "Ready for today's interval session" : "Ready for today's run");
</script>

{#if dashboard}
  {#if strip}
    {const days = $derived(countdown(strip))}
    <section class="card season" aria-label="Season">
      <div class="season-title">
        {#if strip.race}
          <p class="caption">Race · {strip.planName}</p>
          <h2>{displayDate(strip.race.date)}</h2>
          {#if strip.race.distance || strip.race.goal}<small>{[strip.race.distance, strip.race.goal && `goal ${strip.race.goal}`].filter(Boolean).join(" · ")}</small>{/if}
        {:else}
          <p class="caption">Plan</p>
          <h2>{strip.planName}</h2>
          <small>{weeksLeftText(strip)}</small>
        {/if}
      </div>
      <div class="ribbon" role="img" aria-label={`${position(strip)}. ${spans(strip).map(s => s.text).join(", ")}`}>
        {#if strip.current !== undefined}
          <span class="marker" style:left={`${(strip.current + .5) * sliceStep}%`}>{marker(strip)}</span>
        {/if}
        <div class="weeks">
          {#each strip.weeks as week, i (i)}
            <span class={{ "season-week": true, down: week.down && !week.race }} style:background={seasonColor(week)}></span>
            {#if i === strip.current}<span class="now" style:left={`${(i + .5) * sliceStep}%`}></span>{/if}
          {/each}
        </div>
        <div class="labels">
          {#each spans(strip) as span (span.first)}
            <small style:left={`${span.first * sliceStep}%`} style:width={`${(span.last - span.first + 1) * sliceStep}%`}>{span.text}</small>
          {/each}
        </div>
      </div>
      <div class="season-count">
        {#if days}<strong class="countdown">{days.join(" ")}</strong>{/if}
        <small>{position(strip)}</small>
      </div>
    </section>
  {/if}
  <div class="week">
    <section class="stack figures" aria-label="This week">
      <p class="caption">This week · {shortDate(monday)} – {shortDate(addDays(monday, 6))} {monday.slice(0, 4)}</p>
      <p><strong class="big">{distanceIn(thisWeek, units).toFixed(1)}</strong> <span class="muted unit">{unitLabel(units)}</span></p>
      {#if planned}<p>{done} of {planned.workouts.length} planned runs done, {distance(toGo, units)} to go.</p>
      {:else}<p>{done} {done === 1 ? "run" : "runs"} this week.</p>{/if}
      <div class="row metrics">
        <div><p class="caption">Last week</p><strong>{distanceIn(chartHistory.at(-2) ?? 0, units).toFixed(1)}</strong> <small>{unitLabel(units)}</small></div>
        <div><p class="caption">12-wk avg</p><strong>{distanceIn(average, units).toFixed(1)}</strong> <small>{unitLabel(units)}</small></div>
        <div><p class="caption">Runs</p><strong>{runCount}</strong> <small>in 13 wk</small></div>
      </div>
    </section>
    <section class="card stack">
      <header class="row spread"><h2>Running distance by week</h2>
        {#if history.length}<small>{period}{chartFuture.length ? ` · ${countOf(chartFuture.length, "week")} planned` : ""}</small>{/if}
      </header>
      <div class="row muted legend"><span>Easy</span><span>Threshold and faster</span><span>Not in the plan</span><span>Planned</span><span>Ceiling</span></div>
      {#if chartHistory.length}
        <Bars label={`Running distance by week (${unitLabel(units)})`} unit={unitLabel(units)}
          values={[...chartHistory, ...chartFuture.map(w => w.miles)].map(v => distanceIn(v, units))} stacks={chartStacks}
          planned={planned ? distanceIn(planned.miles, units) : undefined}
          highlight={history.length - 1} outlined={chartFuture.map((_, i) => i + history.length)}
          ceiling={distanceIn(session.preferences.ceiling, units)} />
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
  </div>
  <div class="today-grid">
    <section class="card stack">
      <p class="caption">Today · {weekdays[weekday(today)]} {shortDate(today)}</p>
      {#if workout}
        <div class="today-head">
          <h2>{workout.title}</h2>
          <div class="today-figures">
            <strong class="numeric">{workout.kind === "Strength" ? duration(workout.minutes) : distance(workout.miles, units)}</strong>
            {#if workoutSet?.pace}<small class="numeric" style:color={zoneColor[workoutSet.zone]}>{zoneCode[workoutSet.zone] ?? workoutSet.zone} pace {paceRange(workoutSet.pace, units)}</small>{/if}
          </div>
        </div>
        <Profile kind={workout.kind} steps={workout.steps} />
        {#if workout.steps?.length}<small>{stepRows(workout.steps, units === "Kilometres").map(r => r.text).join(" · ")}</small>{/if}
      {:else if plan}<h2>Rest day</h2>
      {:else}<p class="muted">No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.</p>{/if}
      {#if next}<small>{next.day === addDays(today, 1) ? `Tomorrow: ${next.title}` : `Next: ${dayLabel(next.day)} · ${next.title}`}</small>{/if}
    </section>
    <section class="card stack">
      <p class="caption">Readiness · last 7 days</p>
      {#if dashboard.readiness}
        <div class="verdict">
          <span class={["verdict-icon", dashboard.readiness.verdict]} aria-hidden="true">{dashboard.readiness.verdict === "Ready" ? "✓" : dashboard.readiness.verdict === "Easier" ? "!" : "?"}</span>
          <div><h2>{readinessTitle}</h2><small>{dashboard.readiness.detail}</small></div>
        </div>
        <div class="readiness">
          {#each dashboard.readiness.rows as metric (metric.label)}
            <span>{metric.label}</span>
            <svg viewBox="0 0 150 14" width="100%" height="14" aria-hidden="true">
              <rect x="0" y="5" width="150" height="5" rx="2.5" fill="var(--active)" />
              <rect x={metric.start * 150} y="5" width={(metric.end - metric.start) * 150} height="5" rx="2.5" fill="var(--good)" opacity=".45" />
              {#if metric.marker !== undefined}<rect x={metric.marker * 150 - 1.25} y="1" width="2.5" height="13" rx="1" fill={metric.worse ? "var(--warning)" : "var(--ink)"} />{/if}
            </svg>
            <strong class="numeric">{metric.value}</strong>
          {/each}
        </div>
        <details><summary>Show 14-day trends</summary>
          {#each dashboard.readiness.rows as metric (metric.label)}
            {const low = $derived(Math.min(...metric.trend))}
            {const high = $derived(Math.max(...metric.trend))}
            <h3>{metric.label}</h3>
            <svg viewBox="0 0 200 30" width="100%" height="35" role="img" aria-label={`${metric.label}, last 14 days`}>
              <polyline points={metric.trend.map((p, i) => `${i * 200 / Math.max(1, metric.trend.length - 1)},${27 - (p - low) * 25 / Math.max(1, high - low)}`).join(" ")}
                fill="none" stroke="var(--cyan)" stroke-width="1.5" />
            </svg>
          {/each}
        </details>
      {:else}<h2>Not enough wellness data</h2>{/if}
    </section>
    <section class="card stack suggestions">
      <header class="row"><h2>Suggestions</h2>{#if count}<span class="tag">{count}</span>{/if}</header>
      {#each summary as row (row.title)}
        <button class="ghost summary-row" onclick={() => navigate("Suggestions")}>
          <span><strong>{row.title}</strong><small>{row.detail}</small></span><Icon name="Next" />
        </button>
      {:else}
        <p class="muted">{plan ? "Nothing to change right now." : session.athlete.workouts.length ? "Nothing to change in your calendar workouts." : "No plan is applied."}</p>
      {/each}
    </section>
  </div>
  <Fitness points={dashboard.fitness} display={session.preferences.form} />
  <div class="bottom-grid">
    <section class="card stack">
      <header class="row spread"><h2>Recent runs</h2>
        {#if recent.length}<small>Last {recent.length} · {shortDate(recent.at(-1)!.day)} – {shortDate(recent[0].day)} {recent[0].day.slice(0, 4)}</small>{/if}
      </header>
      {#if recent.length}
        <div class="table-wrap"><table class="runs">
          <thead><tr><th class="caption">Date</th><th class="caption">Run</th><th class="caption num">Distance</th><th class="caption num">Elapsed</th><th class="caption num">Pace</th><th class="caption num">Avg HR</th></tr></thead>
          <tbody>{#each recent as run (run.id)}
            <tr><td class="muted">{shortDate(run.day)}</td><td>{run.title}</td><td class="numeric num">{distance(run.miles, units)}</td>
              <td class="numeric num">{duration(run.minutes)}</td><td class="numeric num">{run.pace ? paceValue(run.pace, units) : "–"}</td>
              <td class="numeric num">{run.heartRate ? `${run.heartRate} bpm` : "–"}</td></tr>
          {/each}</tbody>
        </table></div>
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
    <div class="stack">
      <section class="card stack">
        <header class="row spread"><h2>Current paces</h2>{#if dashboard.paces}<strong class="numeric">VDOT {dashboard.paces.vdot.toFixed(1)}</strong>{/if}</header>
        {#if dashboard.paces}
          <table class="paces"><tbody>{#each dashboard.paces.rows as row (row.label)}
            <tr><th scope="row"><span class="dot" style:background={zoneColor[row.zone]}></span>{row.label}</th><td class="numeric num">{paceRange(row.pace, units)}</td></tr>
          {/each}</tbody></table>
        {:else}<p class="muted">No anchor</p>{/if}
      </section>
      <section class="card stack">
        <header class="row spread"><h2>Next 7 days</h2><small>{shortDate(today)} – {shortDate(addDays(today, 6))}</small></header>
        <ul class="next-days">{#each nextDays as item (item.day)}
          <li><span class="muted">{dayLabel(item.day)}</span>
            {#if item.workout}
              <span class="chip" style:border-color={kindColor(item.workout.kind)}><span class="dot" style:background={kindColor(item.workout.kind)}></span>
                <span class="grow">{item.workout.title}</span><small class="numeric">{distance(item.workout.miles, units)}</small></span>
            {:else}<span class="muted">Rest</span>{/if}
          </li>
        {/each}</ul>
      </section>
    </div>
  </div>
{/if}

<style>
  .season { display: grid; grid-template-columns: minmax(150px, 1fr) minmax(220px, 2.6fr) auto; gap: calc(var(--gap) * 1.5); align-items: center; }
  .season h2 { margin: 4px 0 2px; font-size: 1.15rem; }
  .ribbon { position: relative; padding-top: 18px; }
  .weeks { display: flex; gap: 3px; height: 12px; }
  .season-week { flex: 1; border-radius: 3px; }
  .season-week.down { filter: brightness(.55); }
  .now { position: absolute; top: 14px; width: 2px; height: 20px; background: var(--ink); transform: translateX(-1px); }
  .marker { position: absolute; top: 0; transform: translateX(-50%); font: 600 .72rem var(--mono); white-space: nowrap; }
  .labels { position: relative; height: 18px; margin-top: 4px; }
  .labels small { position: absolute; font-size: .74rem; white-space: nowrap; overflow: hidden; }
  .season-count { display: grid; justify-items: end; gap: 2px; }
  .countdown { color: var(--figure); font-size: 2rem; line-height: 1.1; }
  .week { display: grid; grid-template-columns: minmax(215px, 4fr) minmax(0, 7fr); gap: var(--gap); align-items: center; }
  .big { color: var(--figure); font-size: clamp(3.55rem, 6.4vw, 5.2rem); line-height: 1.05; }
  .unit { font-size: 1.55rem; }
  .figures > p:not(.caption) { font-size: 1.25rem; }
  .metrics { gap: 18px; }
  .metrics strong { font-size: 1.1rem; }
  .legend { font-size: .86rem; gap: 14px; }
  .legend span::before { content: ""; display: inline-block; width: 9px; height: 9px; background: var(--cyan); border-radius: 2px; margin-right: 6px; }
  .legend span:nth-child(2)::before { background: var(--tempo); }
  .legend span:nth-child(3)::before { background: var(--history); }
  .legend span:nth-child(4)::before { background: none; border: 1px dashed var(--secondary); }
  .legend span:nth-child(5)::before { height: 1px; width: 14px; background: none; border-top: 1px dashed var(--secondary); vertical-align: middle; }
  .today-grid { display: grid; grid-template-columns: 5fr 4fr 3fr; gap: var(--gap); }
  .today-grid h2 { font-size: 1.12rem; }
  .today-head { display: flex; justify-content: space-between; align-items: start; gap: var(--gap); }
  .today-head h2 { font-size: 1.3rem; }
  .today-figures { display: grid; justify-items: end; gap: 4px; }
  .today-figures strong { font-size: 1.15rem; }
  .verdict { display: flex; gap: 12px; align-items: center; }
  .verdict-icon { display: grid; place-items: center; flex: 0 0 34px; height: 34px; border-radius: 50%; background: color-mix(in srgb, var(--good) 18%, var(--panel)); color: var(--good); font-weight: 700; }
  .verdict-icon.Easier { background: color-mix(in srgb, var(--warning) 18%, var(--panel)); color: var(--warning); }
  .verdict-icon.Unknown { background: var(--active); color: var(--secondary); }
  .readiness { display: grid; grid-template-columns: 6.5em minmax(0, 1fr) 5.5em; gap: 10px 14px; align-items: center; }
  .readiness strong { text-align: right; }
  .suggestions header { gap: 10px; }
  .summary-row { display: flex; align-items: center; gap: 10px; text-align: left; padding: 6px 0; border-radius: 6px; }
  .summary-row span { flex: 1; min-width: 0; display: grid; }
  .summary-row small { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .bottom-grid { display: grid; grid-template-columns: minmax(0, 7fr) minmax(0, 5fr); gap: var(--gap); align-items: start; }
  .runs td, .runs th, .paces td, .paces th { padding: 8px 6px; }
  .num { text-align: right; }
  .paces th { color: var(--ink); font-size: 1rem; }
  .paces tr:last-child > * { border-bottom: 0; }
  .dot { display: inline-block; width: 8px; height: 8px; border-radius: 2px; margin-right: 10px; flex: 0 0 8px; }
  .next-days { list-style: none; margin: 0; padding: 0; display: grid; gap: 8px; }
  .next-days li { display: grid; grid-template-columns: 4.5em minmax(0, 1fr); align-items: center; gap: 10px; font-size: .9rem; }
  .chip { display: flex; align-items: center; border: 1px solid; border-radius: 7px; padding: 3px 8px; min-width: 0; }
  .chip .grow { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @media (max-width: 999px) {
    .today-grid, .week, .bottom-grid { grid-template-columns: 1fr; }
  }
  @media (max-width: 899px) {
    .season { grid-template-columns: 1fr auto; }
    .ribbon { grid-column: 1 / -1; grid-row: 2; }
  }
</style>
