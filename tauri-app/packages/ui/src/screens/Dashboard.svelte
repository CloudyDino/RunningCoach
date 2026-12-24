<script lang="ts">
  import Bars from "../components/Bars.svelte";
  import Fitness from "../components/Fitness.svelte";
  import Icon from "../components/Icon.svelte";
  import Profile from "../components/Profile.svelte";
  import { addDays, displayDate, shortDate, weekday, weekdays } from "../dates";
  import type { Day } from "../dates";
  import { distance, distanceIn, duration, paceRange, paceValue, unitLabel } from "../format";
  import { usePageHeader } from "../header.svelte";
  import { mainSet, stepRows, zoneCode, zoneColor } from "../workoutSteps";
  import type { AppState, SeasonState, Tab, Workout } from "../services/types";
  let { session, navigate }: { session: AppState; navigate: (tab: Tab) => void } = $props();
  const state = $derived(session.dashboard);
  const dashboard = $derived(state.value);
  const strip = $derived(dashboard?.season);
  usePageHeader(() => ({ detail: strip?.headerDetail }));
  const today = $derived(session.today);
  const units = $derived(session.preferences.units);
  const week = $derived(dashboard?.week);
  const history = $derived(dashboard?.history ?? []);
  const ahead = $derived(dashboard?.ahead ?? []);
  const chartHistory = $derived(history.map(w => w.easy + w.quality + w.unplanned));
  const chartStacks = $derived(history.map(w => [
    ...(!w.splitKnown ? [{ value: distanceIn(w.unplanned, units), color: "var(--history)" }] : [
      { value: distanceIn(w.unplanned, units), color: "var(--history)" },
      { value: distanceIn(w.easy, units), color: "var(--cyan)" },
      { value: distanceIn(w.quality, units), color: "var(--tempo)" },
    ]),
  ]));
  const lastStart = $derived((ahead.at(-1) ?? history.at(-1))?.start);
  const noPlan = $derived(dashboard?.noPlanApplied === true || !!dashboard && !dashboard.planApplied && !dashboard.planUnavailable);
  const period = $derived(history.length && lastStart ? `${shortDate(history[0].start)} – ${shortDate(addDays(lastStart, 6))} ${addDays(lastStart, 6).slice(0, 4)}` : "");
  const chartTicks = $derived([...history, ...ahead].map(w => w.start));
  const workouts = $derived(dashboard?.today ?? []);
  const workoutSet = (workout: Workout) => workout.steps ? mainSet(workout.steps) : undefined;
  const recent = $derived(dashboard?.runs ?? []);
  const dayLabel = (day: Day) => `${weekdays[weekday(day)]} ${Number(day.slice(-2))}`;
  const kindColor = (kind: Workout["kind"]) => kind === "Threshold" ? zoneColor.Threshold : kind === "Intervals" ? zoneColor.Interval
    : kind === "Race" ? "var(--race-color)" : kind === "Strength" ? zoneColor.Rest : zoneColor.Easy;
  const seasonColor = (item: SeasonState["weeks"][number]) => item.race ? "var(--race-color)" : item.phase === "Peak" ? "var(--pink)"
    : item.phase === "Build" ? "var(--tempo)" : item.phase === "Taper" ? "var(--accent)" : "var(--past)";
  const sliceStep = $derived(strip ? 100 / strip.weeks.length : 0);
  const countdown = (value: SeasonState) => value.daysToGo == null ? undefined
    : value.daysToGo === 0 ? ["Race day"] : [`${value.daysToGo}`, value.daysToGo === 1 ? "day" : "days"];
  const metricText = (values: number[], format: string) => values.map(v => format === "sleep"
    ? `${Math.floor(v / 3600)}h ${Math.round(v % 3600 / 60)}m` : `${Math.round(v)}`).join(", ");
</script>

{#if state.error}<div class="notice" role="alert">{state.error}</div>{/if}
{#if !dashboard}<p class="notice muted" role="status">{state.loading ? "Loading your weeks…" : "Nothing to show yet."}</p>
{:else if week}
  {#if strip}
    {const days = $derived(countdown(strip))}
    <section class="card season" aria-label="Season">
      <div class="season-title">
        {#if strip.race}
          <p class="caption">Race · {strip.planName}</p>
          <h2>{displayDate(strip.race.date)}</h2>
          {#if strip.race.distance || strip.race.goal || strip.race.distanceM != null || strip.race.goalSeconds != null}
            <small>{[
              strip.race.distanceM != null ? distance(strip.race.distanceM / 1609.344, units) : strip.race.distance,
              strip.race.goalSeconds != null ? `goal ${duration(strip.race.goalSeconds / 60)}` : strip.race.goal && `goal ${strip.race.goal}`,
            ].filter(Boolean).join(" · ")}</small>
          {/if}
        {:else}
          <p class="caption">Plan</p>
          <h2>{strip.planName}</h2>
          <small>{strip.weeksLeft} {strip.weeksLeft === 1 ? "week" : "weeks"} left</small>
        {/if}
      </div>
      <div class="ribbon" role="img" aria-label={`${strip.position}. ${strip.spans.map(s => s.text).join(", ")}`}>
        {#if strip.current !== undefined}
          <span class="marker" style:left={`${(strip.current + .5) * sliceStep}%`}>{strip.marker}</span>
        {/if}
        <div class="weeks">
          {#each strip.weeks as week, i (i)}
            <span class={{ "season-week": true, down: week.down && !week.race }} style:background={seasonColor(week)}></span>
            {#if i === strip.current}<span class="now" style:left={`${(i + .5) * sliceStep}%`}></span>{/if}
          {/each}
        </div>
        <div class="labels">
          {#each strip.spans as span (span.first)}
            <small style:left={`${span.first * sliceStep}%`} style:width={`${(span.last - span.first + 1) * sliceStep}%`}>{span.text}</small>
          {/each}
        </div>
      </div>
      <div class="season-count">
        {#if days}<strong class="countdown">{days.join(" ")}</strong>{/if}
        <small>{strip.position}</small>
      </div>
    </section>
  {/if}
  <div class="week">
    <section class="stack figures" aria-label="This week">
      <p class="caption">This week · {shortDate(week.start)} – {shortDate(addDays(week.start, 6))} {week.start.slice(0, 4)}</p>
      <p><strong class="big">{distanceIn(week.miles, units).toFixed(1)}</strong> <span class="muted unit">{unitLabel(units)}</span></p>
      {#if week.planned}<p>{week.planned.done} of {week.planned.runs} planned runs done, {distance(week.planned.toGo, units)} to go.</p>
      {:else}<p>{week.runs} {week.runs === 1 ? "run" : "runs"} this week.</p>{/if}
      <div class="row metrics">
        <div><p class="caption">Last week</p><strong>{distanceIn(week.lastWeek, units).toFixed(1)}</strong> <small>{unitLabel(units)}</small></div>
        <div><p class="caption">12-wk avg</p><strong>{distanceIn(week.average, units).toFixed(1)}</strong> <small>{unitLabel(units)}</small></div>
        <div><p class="caption">Runs</p><strong>{week.recentRuns}</strong> <small>in 13 wk</small></div>
      </div>
    </section>
    <section class="card stack">
      <header class="row spread"><h2>Running distance by week</h2>
        {#if history.length}<small>{period}{ahead.length ? ` · ${ahead.length} ${ahead.length === 1 ? "week" : "weeks"} planned` : ""}</small>{/if}
      </header>
      <div class="row muted legend"><span>Easy</span><span>Threshold and faster</span><span>Not in the plan</span>
        {#if history.some(week => !week.splitKnown)}<span>Unclassified</span>{/if}<span>Planned</span><span>Ceiling</span></div>
      {#if chartHistory.length}
        <Bars label={`Running distance by week (${unitLabel(units)})`} unit={unitLabel(units)}
          values={[...chartHistory, ...ahead.map(w => w.miles)].map(v => distanceIn(v, units))} stacks={chartStacks}
          planned={week.planned ? distanceIn(week.planned.miles, units) : undefined} described={chartTicks.map(day => `Week of ${shortDate(day)}`)}
          highlight={history.length - 1} outlined={ahead.map((_, i) => i + history.length)}
          ceiling={distanceIn(dashboard.ceiling ?? session.preferences.ceiling, units)} />
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
  </div>
  <div class="today-grid">
    <section class="card stack">
      <p class="caption">Today · {weekdays[weekday(today)]} {shortDate(today)}</p>
      {#if workouts.length}
        {#each workouts as workout (workout.id)}
          <div class="today-workout">
            <div class="today-head">
              <h2>{workout.title}</h2>
              <div class="today-figures">
                <strong class="numeric">{workout.kind === "Strength" ? duration(workout.minutes) : workout.distanceMissing ? "–" : distance(workout.miles, units)}</strong>
                {#if workoutSet(workout)?.pace}<small class="numeric pace"><i style:background={zoneColor[workoutSet(workout)!.zone]} aria-hidden="true"></i>{zoneCode[workoutSet(workout)!.zone] ?? workoutSet(workout)!.zone} pace {paceRange(workoutSet(workout)!.pace!, units)}</small>{/if}
              </div>
            </div>
            <Profile kind={workout.kind} steps={workout.steps} />
            {#if workout.steps?.length}<small>{stepRows(workout.steps, units === "Kilometres").map(r => r.text).join(" · ")}</small>{/if}
          </div>
        {/each}
      {:else if dashboard.planApplied}<h2>Rest day</h2>
      {:else if noPlan}<p class="muted">No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.</p>
      {:else if dashboard.planUnavailable}<p class="muted">Today's workouts could not be read.</p>
      {:else}<p class="muted">No plan is applied. Generate one on the Plan page, or apply one in intervals.icu.</p>{/if}
      {#if dashboard.next}{const next = $derived(dashboard.next)}<small>{next.day === addDays(today, 1) ? `Tomorrow: ${next.title}` : `Next: ${dayLabel(next.day)} · ${next.title}`}</small>{/if}
    </section>
    <section class="card stack">
      <p class="caption">Readiness · last 7 days</p>
      {#if dashboard.readiness}
        <div class="verdict">
          <span class={["verdict-icon", dashboard.readiness.verdict]} aria-hidden="true">{dashboard.readiness.verdict === "Ready" ? "✓" : dashboard.readiness.verdict === "Easier" ? "!" : "?"}</span>
          <div><h2>{dashboard.readiness.title}</h2><small>{dashboard.readiness.detail}</small></div>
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
        {#if dashboard.readiness.rows.some(metric => metric.trend.length > 0)}
        <details><summary>Show 14-day trends</summary>
          {#each dashboard.readiness.rows as metric (metric.label)}
            {const low = $derived(Math.min(...metric.trend))}
            {const high = $derived(Math.max(...metric.trend))}
            <h3>{metric.label}</h3>
            <svg viewBox="0 0 200 30" width="100%" height="35" role="img" aria-label={`${metric.label}, last 14 days: ${metricText(metric.trend, metric.format)}`}>
              <polyline points={metric.trend.map((p, i) => `${i * 200 / Math.max(1, metric.trend.length - 1)},${27 - (p - low) * 25 / Math.max(1, high - low)}`).join(" ")}
                fill="none" stroke="var(--cyan)" stroke-width="1.5" />
            </svg>
          {/each}
        </details>
        {/if}
      {:else}<h2>Not enough wellness data</h2>{/if}
    </section>
    <section class="card stack suggestions">
      <header class="row"><h2>Suggestions</h2>{#if dashboard.analysis.writableCount}<span class="tag">{dashboard.analysis.writableCount}</span>{/if}</header>
      {#if dashboard.analysis.error}<p class="notice" role="status">{dashboard.analysis.error}</p>{/if}
      {#if dashboard.analysis.loading}<p class="muted" role="status">Analysing…</p>{:else}
      {#each dashboard.analysis.rows as row (row.title)}
        <button class="ghost summary-row" onclick={() => navigate("Suggestions")}>
          <span><strong>{row.title}</strong><small>{row.detail}</small></span><Icon name="Next" />
        </button>
      {:else}
        <p class="muted">{dashboard.planApplied ? "Nothing to change right now." : dashboard.calendarWorkouts ? "Nothing to change in your calendar workouts." : "No plan is applied."}</p>
      {/each}
      {/if}
    </section>
  </div>
  {#if dashboard.fitness}<Fitness fitness={dashboard.fitness} />
  {:else}<section class="card stack"><h2>Fitness</h2><p class="muted">{dashboard.read.error ? "Fitness could not be read from intervals.icu." : "Reading fitness…"}</p></section>{/if}
  <div class="bottom-grid">
    <section class="card stack">
      <header class="row spread"><h2>Recent runs</h2>
        {#if recent.length}<small>Last {recent.length} · {shortDate(recent.at(-1)!.day)} – {shortDate(recent[0].day)} {recent[0].day.slice(0, 4)}</small>{/if}
      </header>
      {#if recent.length}
        <div class="table-wrap"><table class="runs">
          <thead><tr><th class="caption">Date</th><th class="caption">Run</th><th class="caption num">Distance</th><th class="caption num">Elapsed</th><th class="caption num">Pace</th><th class="caption num">Avg HR</th></tr></thead>
          <tbody>{#each recent as run (run.id)}
            <tr><td class="muted">{shortDate(run.day)}</td><td>{run.title}</td><td class="numeric num">{run.distanceMissing ? "–" : distance(run.miles, units)}</td>
              <td class="numeric num">{run.elapsedSeconds === null ? "–" : duration((run.elapsedSeconds ?? run.minutes * 60) / 60)}</td><td class="numeric num">{run.pace != null ? paceValue(run.pace, units) : "–"}</td>
              <td class="numeric num">{run.heartRate != null ? `${run.heartRate} bpm` : "–"}</td></tr>
          {/each}</tbody>
        </table></div>
      {:else}<p class="muted">No runs in the last 12 weeks.</p>{/if}
    </section>
    <div class="stack">
      <section class="card stack">
        <header class="row spread"><h2>Current paces</h2>{#if dashboard.paces?.vdot != null}<strong class="numeric">VDOT {dashboard.paces.vdot.toFixed(1)}</strong>{/if}</header>
        {#if dashboard.paces}
          <table class="paces"><tbody>{#each dashboard.paces.rows as row (row.label)}
            <tr><th scope="row"><span class="dot" style:background={zoneColor[row.zone]}></span>{row.label}</th><td class="numeric num">{row.pace ? paceRange(row.pace, units) : "–"}</td></tr>
          {/each}</tbody></table>
          {#if dashboard.paces.beforeStart}
            <small>Paces are from the plan before it starts.</small>
          {:else if dashboard.paces.projected}
            <small>Paces use the plan's projected fitness anchor.</small>
          {:else if dashboard.paces.estimated}
            <small>Paces are estimated from recent runs.</small>
          {:else if dashboard.paces.startDate}
            <small>Paces are from the applied plan.</small>
          {/if}
        {:else}<p class="muted">No anchor</p>{/if}
      </section>
      <section class="card stack">
        <header class="row spread"><h2>Next 7 days</h2><small>{shortDate(today)} – {shortDate(addDays(today, 6))}</small></header>
        <ul class="next-days" aria-label="Next seven days">{#each dashboard.upcoming as item (item.day)}
          <li><span class="muted">{dayLabel(item.day)}</span>
            {#if item.workouts.length}
              <span class="day-workouts">{#each item.workouts as workout (workout.id)}
                <span class="chip" style:border-color={kindColor(workout.kind)}><span class="dot" style:background={kindColor(workout.kind)}></span>
                  <span class="grow">{workout.title}</span><small class="numeric">{workout.distanceMissing ? "–" : distance(workout.miles, units)}</small></span>
              {/each}</span>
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
  .today-workout + .today-workout { border-top: 1px solid var(--active); padding-top: var(--gap); }
  .today-figures { display: grid; justify-items: end; gap: 4px; }
  .today-figures strong { font-size: 1.15rem; }
  .pace { display: inline-flex; align-items: center; gap: 6px; }
  .pace i { width: 8px; height: 8px; border-radius: 2px; }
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
  .day-workouts { display: grid; gap: 5px; min-width: 0; }
  .chip .grow { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @media (max-width: 999px) {
    .today-grid, .week, .bottom-grid { grid-template-columns: 1fr; }
  }
  @media (max-width: 899px) {
    .season { grid-template-columns: 1fr auto; }
    .ribbon { grid-column: 1 / -1; grid-row: 2; }
  }
</style>
