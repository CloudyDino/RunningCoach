<script lang="ts">
  import DateField from "../components/DateField.svelte";
  import GoalForm from "../components/GoalForm.svelte";
  import Modal from "../components/Modal.svelte";
  import Realign from "../components/Realign.svelte";
  import Recovery from "../components/Recovery.svelte";
  import SpanForm from "../components/SpanForm.svelte";
  import { displayDate, parseDay, shortDate, today } from "../dates";
  import { distanceIn, duration, unitLabel } from "../format";
  import { affectedBy } from "../services/fixtures";
  import type { AppState, Group, Services, Span, Suggestion, SuggestionReview } from "../services/types";

  let { session, services, shortcuts }: { session: AppState; services: Services; shortcuts: boolean } = $props();
  const groups: Group[] = ["Volume", "Long run", "Quality", "Calendar workouts", "For information"];
  let filter = $state<Group | "To review" | "Away" | "Receipts">("To review");
  let modal = $state<"review" | "injury" | "resolve" | "away" | "realign" | "threshold" | "goal">();
  let selected = $state("");
  let planId = $state("");
  let review = $state.raw<SuggestionReview>();
  let away = $state.raw<Span>();
  let analysed = $state<string>();
  let pace = $state("");
  let resolved = $state<string>(today);
  let analysing = $state(false);
  let error = $state("");
  let receipt = $state("");
  const recovery = $derived(session.athlete.recovery.find(r => r.kind === "Suggestions"));
  const locked = $derived(!!session.lock || !!recovery);
  const athlete = $derived(session.athletes.find(a => a.id === session.athleteId)?.name ?? "the athlete");
  const units = $derived(session.preferences.units);
  const perUnit = $derived(distanceIn(1, units));
  const applied = $derived(session.athlete.plans.find(p => p.id === session.athlete.appliedPlanId));
  const plan = $derived(session.athlete.plans.find(p => p.id === planId) ?? applied);
  const injury = $derived(session.athlete.spans.find(s => s.ongoing && !s.resolved));
  const awayPeriods = $derived(session.athlete.spans.filter(s => s.kind === "Away" && s.end >= today && !s.resolved));
  const suggestions = $derived(session.athlete.suggestions.filter(s => s.status === "Open" && (plan?.id === applied?.id || s.group === "Calendar workouts")));
  const history = $derived(session.athlete.suggestions.filter(s => s.status !== "Open"));
  const byGroup = $derived(groups.map(group => ({ group, items: suggestions.filter(s => s.group === group) })).filter(g => g.items.length));
  const active = $derived(suggestions.filter(s => s.group !== "For information"));
  const visible = $derived(filter === "To review" ? active : suggestions.filter(s => s.group === filter));
  const thresholdSeconds = $derived(/^\d{1,2}:[0-5]\d$/.test(pace.trim())
    ? (Number(pace.trim().split(":")[0]) * 60 + Number(pace.trim().split(":")[1])) * perUnit : 0);

  async function analyse() {
    analysing = true;
    error = "";
    try { await services.analyse(); analysed = new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" }); }
    catch (e) { error = (e as Error).message; }
    finally { analysing = false; }
  }
  function show(item: Suggestion) {
    error = "";
    try { review = services.reviewSuggestion(item.id); selected = item.id; modal = "review"; }
    catch (e) { error = (e as Error).message; }
  }
  async function mutate(action: () => Promise<void>, success: string) {
    error = "";
    try { await action(); receipt = success; modal = undefined; }
    catch (e) { error = (e as Error).message; }
  }
  function decide(accept: boolean, item = review?.suggestion) {
    if (!item || locked) return;
    void mutate(() => services.decideSuggestion(item.id, accept, accept ? review : undefined),
      accept ? "Changes applied." : item.group === "For information" ? "Suggestion dismissed." : "Suggestion rejected. No changes were made.");
  }
  function shortcut(e: KeyboardEvent) {
    if (!shortcuts || e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey || e.shiftKey
      || document.querySelector("dialog[open]") || (e.target instanceof HTMLElement && e.target.closest("input, textarea, select, [contenteditable]"))) return;
    const key = e.key.toLowerCase();
    const index = visible.findIndex(s => s.id === selected);
    if (key === "j" || key === "k") {
      const step = key === "j" ? 1 : -1;
      const next = index < 0 && step < 0 ? visible.at(-1) : visible[Math.max(0, Math.min(visible.length - 1, index + step))];
      if (!next) return;
      selected = next.id;
      document.getElementById(`review-${next.id}`)?.focus();
    } else if (index >= 0 && key === "a") show(visible[index]);
    else if (index >= 0 && key === "r") decide(false, visible[index]);
    else return;
    e.preventDefault();
  }
</script>

<svelte:window onkeydown={shortcut} />

<div class="row spread">
  <div class="row">
    {#if session.athlete.plans.length}
      <label class="row">Plan
        <select value={plan?.id ?? ""} onchange={(e) => { planId = e.currentTarget.value; selected = ""; }}>
          {#each session.athlete.plans as p (p.id)}<option value={p.id}>{p.name} · {p.request.method}</option>{/each}
        </select>
      </label>
    {/if}
    {#if analysed}<small>Analysed {analysed}</small>{/if}
  </div>
  <div class="row">
    <button class="ghost" disabled={locked} onclick={() => { modal = "injury"; error = ""; }}>Report injury or illness</button>
    <button disabled={analysing || !!session.lock} onclick={analyse}>{analysing ? "Analysing…" : "Analyse again"}</button>
  </div>
</div>
<div class="notice row spread">
  <p>Accepting writes to {athlete}'s calendar in intervals.icu. You'll see exactly what is added and removed before anything is written.</p>
  {#if shortcuts}<small><kbd>J</kbd> <kbd>K</kbd> move · <kbd>A</kbd> review · <kbd>R</kbd> reject</small>{/if}
</div>
{#if plan?.request.type === "Race"}
  <div class="row">Race goal <strong class="numeric">{plan.request.goal || "Not set"}</strong>
    <button class="ghost" disabled={locked} onclick={() => modal = "goal"}>{plan.request.goal ? "Edit goal" : "Set goal"}</button></div>
{/if}
{#if recovery}<Recovery {recovery} locked={!!session.lock} {services} />{/if}
{#if injury}
  <div class="notice row spread">
    <p>Injury or illness since {displayDate(injury.start)}: {injury.note || injury.kind}</p>
    <button disabled={locked} onclick={() => { resolved = today; modal = "resolve"; error = ""; }}>Mark resolved</button>
  </div>
{/if}
{#if receipt}<p class="notice success" role="status">{receipt}</p>{/if}
{#if error && !modal}<p class="notice error" role="alert">{error}</p>{/if}

<div class="row filters" aria-label="Suggestion filters">
  <button aria-pressed={filter === "To review"} onclick={() => filter = "To review"}>To review <small>{active.length + awayPeriods.length}</small></button>
  {#if awayPeriods.length}<button aria-pressed={filter === "Away"} onclick={() => filter = "Away"}>Away <small>{awayPeriods.length}</small></button>{/if}
  {#each byGroup as { group, items } (group)}
    <button aria-pressed={filter === group} onclick={() => filter = group}>{group} <small>{items.length}</small></button>
  {/each}
  <button aria-pressed={filter === "Receipts"} onclick={() => filter = "Receipts"}>Receipts <small>{history.length}</small></button>
</div>

{#if (filter === "To review" || filter === "Away") && awayPeriods.length}
  <section class="group">
    <header class="row"><h2>Away periods</h2><small>{awayPeriods.length}</small></header>
    {#each awayPeriods as item (item.id)}
      <div class="suggestion-row">
        <span class="tag">{shortDate(item.start)} – {shortDate(item.end)}</span>
        <div><h3>{item.note || "Away"}</h3>
          <p class="muted">{applied ? "Review the workouts during your away period." : "Away revisions require the plan applied to the athlete's calendar."}</p></div>
        <button onclick={() => { away = item; modal = "away"; error = ""; }}>Review</button>
      </div>
    {/each}
  </section>
{/if}
{#each byGroup.filter(g => filter === g.group || (filter === "To review" && g.group !== "For information")) as { group, items } (group)}
  <section class="group">
    <header class="row"><h2>{group}</h2><small>{items.length}</small></header>
    {#if group === "For information"}<p class="group-note muted">Changes RunningCoach won't write; open one to see where to make it instead.</p>{/if}
    {#each items as item (item.id)}
      <div class="suggestion-row" data-selected={selected === item.id}>
        <span class="tag">{item.target ? shortDate(item.target) : group}</span>
        <div><h3>{item.title}</h3><p class="muted">{item.reason}</p></div>
        <button id={`review-${item.id}`} aria-label={`Review: ${item.title}`} onclick={() => show(item)}>Review</button>
      </div>
    {/each}
  </section>
{/each}
{#if filter === "Receipts"}
  <section class="card stack"><h2>Receipts</h2>
    {#each history as item (item.id)}
      <div class="notice"><h3>{item.title}</h3><p>{item.status} · {item.receipt}</p></div>
    {:else}<p class="muted">No suggestions have been reviewed.</p>{/each}
  </section>
{:else if !visible.length && !(awayPeriods.length && (filter === "Away" || filter === "To review"))}
  <section class="card stack"><h2>No suggestions</h2><p class="muted">Nothing to accept for this athlete.</p></section>
{/if}
{#if filter === "To review"}
  {#if applied}
    <section class="card stack"><h2>Realign the plan</h2><p class="muted">Review the remaining weeks of {applied.name}.</p>
      <div><button disabled={locked} onclick={() => modal = "realign"}>Realign</button></div></section>
  {/if}
  {#if session.athlete.threshold}
    <section class="card stack"><h2>Run threshold pace</h2>
      <p class="numeric">{duration(session.athlete.threshold / perUnit / 60)} /{unitLabel(units)}</p>
      <div><button disabled={locked} onclick={() => {
        pace = duration(session.athlete.threshold / perUnit / 60); error = ""; modal = "threshold";
      }}>Change threshold</button></div>
    </section>
  {/if}
{/if}

{#if modal === "review" && review}
  <Modal title={review.suggestion.title} close={() => modal = undefined}>
    <p>{review.suggestion.reason}</p>
    {#if review.changes.length}
      <div class="table-wrap">
        <table><thead><tr><th>Remove</th><th>Add</th></tr></thead><tbody>
          {#each review.changes as { before, after } (before.id)}
            <tr><td>{shortDate(before.day)} · {before.title}</td><td>{shortDate(after.day)} · {after.title}</td></tr>
          {/each}
        </tbody></table>
      </div>
      <p class="muted">Accepting writes to {athlete}'s calendar in intervals.icu.</p>
    {:else}<p class="notice">For information · RunningCoach won't write this change.</p>{/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row">
      {#if review.changes.length}<button class="primary" disabled={locked} onclick={() => decide(true)}>Accept</button>{/if}
      <button disabled={locked} onclick={() => decide(false)}>{review.changes.length ? "Reject" : "Dismiss"}</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button>
    </div>
  </Modal>
{:else if modal === "away" && away}
  <Modal title="Away period" close={() => modal = undefined}>
    <p>{displayDate(away.start)} – {displayDate(away.end)}{away.note ? ` · ${away.note}` : ""}</p>
    {#if applied}
      <p>{away.availability === "Unavailable" ? "Remove planned workouts during this period." : "Review training availability during this period."}</p>
      <ul>{#each session.athlete.workouts.filter(w => w.planId === applied.id && away && affectedBy(away, w.day)) as w (w.id)}
        <li>{shortDate(w.day)} · {w.title}</li>
      {:else}<li>No workouts in this period.</li>{/each}</ul>
    {:else}<p class="muted">Away revisions require the plan applied to the athlete's calendar.</p>{/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row">
      <button class="primary" disabled={locked || !applied} onclick={() => away && mutate(() => services.applyAway(away?.id ?? ""), "Away revision applied.")}>Apply</button>
      <button disabled={locked || !applied} onclick={() => modal = "realign"}>Realign</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button>
    </div>
  </Modal>
{:else if modal === "threshold"}
  <Modal title="Change the Run threshold pace?" close={() => modal = undefined}>
    <p>Current threshold: {duration(session.athlete.threshold / perUnit / 60)} /{unitLabel(units)}</p>
    <form class="stack" onsubmit={(e) => {
      e.preventDefault();
      if (!thresholdSeconds) { error = "Enter a threshold pace as m:ss."; return; }
      void mutate(() => services.setThreshold(thresholdSeconds), "Run threshold pace changed.");
    }}>
      <label class="field">New threshold pace (/{unitLabel(units)}) <input bind:value={pace} placeholder="m:ss" required /></label>
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="row"><button class="primary" disabled={locked}>Change threshold</button><button type="button" class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
    </form>
  </Modal>
{:else if modal === "injury"}
  <Modal title="Report injury or illness" close={() => modal = undefined}>
    <SpanForm {services} initialKind="Injury" report spans={session.athlete.spans}
      close={() => { modal = undefined; }} />
  </Modal>
{:else if modal === "resolve" && injury}
  <Modal title="Mark resolved" close={() => modal = undefined}>
    <form class="stack" onsubmit={(e) => {
      e.preventDefault(); const day = parseDay(resolved); const item = injury;
      if (day && item) void mutate(() => services.resolveSpan(item.id, day), "Injury or illness marked resolved.");
    }}>
      <DateField label="Resolved on" bind:value={resolved} min={injury.start} max={today} />
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="row"><button class="primary" disabled={locked}>Resolve</button><button type="button" class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
    </form>
  </Modal>
{:else if modal === "realign" && applied}
  <Realign plan={applied} {services} {units} close={() => modal = undefined} applied={() => { modal = undefined; receipt = "Realigned plan applied."; planId = ""; }} />
{:else if modal === "goal" && plan}
  <Modal title="Edit goal" close={() => modal = undefined}><GoalForm {plan} {services} close={() => modal = undefined} /></Modal>
{/if}

<style>
  .filters button { border-radius: 24px; min-height: 29px; }
  .filters small { margin-left: 4px; }
  .group { border: 1px solid var(--border); border-radius: 15px; margin: 0; overflow: hidden; background: var(--panel); }
  .group header { background: var(--rail); padding: 11px 16px; }
  .group h2, .group h3 { font-size: 1rem; }
  .suggestion-row { display: grid; grid-template-columns: minmax(75px, auto) minmax(0, 1fr) auto; align-items: center; gap: 16px; padding: 16px; border-top: 1px solid var(--border); }
  .suggestion-row[data-selected="true"] { background: var(--active); }
  .suggestion-row p { font-size: .9rem; }
  .suggestion-row .tag { justify-self: start; }
  .group-note { padding: 8px 16px; }
  ul { margin: 0; }
  kbd { font-family: var(--mono); border: 1px solid var(--border); border-radius: 4px; padding: 0 3px; }
  @media (max-width: 599px) {
    .filters button { min-height: 44px; }
    .suggestion-row { grid-template-columns: minmax(0, 1fr) auto; gap: 8px; padding: 11px; }
    .suggestion-row .tag { grid-column: 1 / -1; }
  }
</style>
