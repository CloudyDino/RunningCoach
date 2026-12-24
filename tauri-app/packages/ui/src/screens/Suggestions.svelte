<script lang="ts">
  import { tick, untrack } from "svelte";
  import DateField from "../components/DateField.svelte";
  import GoalForm from "../components/GoalForm.svelte";
  import Modal from "../components/Modal.svelte";
  import Realign from "../components/Realign.svelte";
  import Recovery from "../components/Recovery.svelte";
  import SpanForm from "../components/SpanForm.svelte";
  import { openSpanEditorPolicy, validateSpanResolve } from "../services/spanEditor";
  import { displayDate, parseDay, shortDate } from "../dates";
  import { distanceIn, duration, unitLabel } from "../format";
  import type { AppState, Services, Span, Suggestion, SuggestionFilter, SuggestionReview } from "../services/types";

  let { session, services, shortcuts }: { session: AppState; services: Services; shortcuts: boolean } = $props();
  let modal = $state<"review" | "injury" | "resolve" | "away" | "threshold" | "goal">();
  let selected = $state("");
  let review = $state.raw<SuggestionReview>();
  let reviewing = $state(false);
  let away = $state.raw<{ span: Span; workouts: SuggestionReview["changes"][number]["before"][] }>();
  let pace = $state("");
  let resolved = $state<string>(untrack(() => session.today));
  let analysing = $state(false);
  let error = $state("");
  let receipt = $state("");
  let receiptElement = $state<HTMLElement>();
  const today = $derived(session.today);
  const holder = $derived(session.suggestions);
  const filter = $derived(holder.filter);
  const recovery = $derived(session.athlete.recovery.find(r => r.kind === "Suggestions"));
  const locked = $derived(!!session.lock || !!recovery);
  const athlete = $derived(session.athletes.find(a => a.id === session.athleteId)?.name ?? "the athlete");
  const units = $derived(session.preferences.units);
  const perUnit = $derived(distanceIn(1, units));
  const applied = $derived(session.athlete.plans.find(p => p.id === session.athlete.appliedPlanId));
  const plan = $derived(session.athlete.plans.find(p => p.id === holder.planId));
  const awayPeriods = $derived(holder.away);
  const active = $derived(holder.groups.filter(g => g.group !== "For information").flatMap(g => g.items));
  const visible = $derived(filter === "To review" ? active : holder.groups.find(g => g.group === filter)?.items ?? []);
  const realignShown = $derived(!!applied && (session.realign.open || (filter === "To review" && !!holder.realign)));

  function setFilter(next: SuggestionFilter) { void services.setFilter(next); }
  async function analyse() {
    analysing = true;
    error = "";
    try { await services.analyse(); }
    catch (e) { error = (e as Error).message; }
    finally { analysing = false; }
  }
  async function show(item: Suggestion) {
    error = "";
    selected = item.id;
    review = undefined;
    reviewing = true;
    modal = "review";
    try { review = await services.reviewSuggestion(item.id); }
    catch (e) { error = (e as Error).message; }
    finally { reviewing = false; }
  }
  async function mutate(action: () => Promise<void>, success: string) {
    error = "";
    try { await action(); receipt = success; modal = undefined; }
    catch (e) { error = (e as Error).message; }
  }
  /** After a decision, focus moves to the next row to review, or to the receipt when none is left. */
  async function decide(accept: boolean, item = review?.suggestion) {
    if (!item || locked) return;
    const next = visible[visible.findIndex(s => s.id === item.id) + 1] ?? visible[visible.findIndex(s => s.id === item.id) - 1];
    await mutate(() => services.decideSuggestion(item.id, accept, accept ? review : undefined),
      accept ? "Changes applied." : item.group === "For information" ? "Suggestion dismissed." : "Suggestion rejected. No changes were made.");
    if (modal) return;
    await tick();
    const row = next && document.getElementById(`review-${next.id}`);
    if (row) { selected = next.id; row.focus(); }
    else receiptElement?.focus();
  }
  function rejectRealign() {
    void services.closeRealign();
    if (holder.realign) void mutate(() => services.decideSuggestion(holder.realign!.id, false), "Suggestion rejected. No changes were made.");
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
    } else if (index >= 0 && key === "a") void show(visible[index]);
    else if (index >= 0 && key === "r") void decide(false, visible[index]);
    else return;
    e.preventDefault();
  }
</script>

<svelte:window onkeydown={shortcut} />

<div class="row spread">
  <div class="row">
    {#if session.athlete.plans.length}
      <label class="row">Plan
        <select value={plan?.id ?? ""} onchange={(e) => { void services.selectSuggestionsPlan(e.currentTarget.value); selected = ""; }}>
          {#each session.athlete.plans as p (p.id)}<option value={p.id}>{p.name} · {p.request.method}</option>{/each}
        </select>
      </label>
    {/if}
    {#if holder.analysedAt}<small>Analysed {new Date(holder.analysedAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" })}</small>{/if}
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
{#if holder.injury}
  {const injury = $derived(holder.injury)}
  <div class="notice row spread">
    <p>Injury or illness since {displayDate(injury.start)}: {injury.note || injury.kind}</p>
    <button disabled={locked} onclick={() => { resolved = today; modal = "resolve"; error = ""; }}>Mark resolved</button>
  </div>
{/if}
{#if receipt}<p class="notice success" role="status" tabindex="-1" bind:this={receiptElement}>{receipt}</p>{/if}
{#if error && !modal}<p class="notice error" role="alert">{error}</p>{/if}

<div class="row filters" aria-label="Suggestion filters">
  <button aria-pressed={filter === "To review"} onclick={() => setFilter("To review")}>To review <small>{holder.toReview}</small></button>
  {#if awayPeriods.length}<button aria-pressed={filter === "Away"} onclick={() => setFilter("Away")}>Away <small>{awayPeriods.length}</small></button>{/if}
  {#each holder.groups as { group, items } (group)}
    <button aria-pressed={filter === group} onclick={() => setFilter(group)}>{group} <small>{items.length}</small></button>
  {/each}
  <button aria-pressed={filter === "Receipts"} onclick={() => setFilter("Receipts")}>Receipts <small>{holder.history.length}</small></button>
</div>

{#if (filter === "To review" || filter === "Away") && awayPeriods.length}
  <section class="group">
    <header class="row"><h2>Away periods</h2><small>{awayPeriods.length}</small></header>
    {#each awayPeriods as item (item.span.id)}
      <div class="suggestion-row">
        <span class="tag">{shortDate(item.span.start)} – {shortDate(item.span.end)}</span>
        <div><h3>{item.span.note || "Away"}</h3>
          <p class="muted">{applied ? "Review the workouts during your away period." : "Away revisions require the plan applied to the athlete's calendar."}</p></div>
        <button onclick={() => { away = item; modal = "away"; error = ""; }}>Review</button>
      </div>
    {/each}
  </section>
{/if}
{#each holder.groups.filter(g => filter === g.group || (filter === "To review" && g.group !== "For information")) as { group, items } (group)}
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
    {#each holder.history as item (item.id)}
      <div class="notice"><h3>{item.title}</h3><p>{item.status} · {item.receipt}</p></div>
    {:else}<p class="muted">No suggestions have been reviewed.</p>{/each}
  </section>
{:else if !visible.length && !(awayPeriods.length && (filter === "Away" || filter === "To review"))}
  <section class="card stack"><h2>No suggestions</h2><p class="muted">Nothing to accept for this athlete.</p></section>
{/if}
{#if realignShown && applied}
  <Realign plan={applied} {services} {units} {athlete} {today} close={rejectRealign}
    applied={() => { receipt = `Applied to ${athlete}'s calendar.`; }} />
{/if}
{#if filter === "To review"}
  {#if session.athlete.threshold}
    <section class="card stack"><h2>Run threshold pace</h2>
      <p class="numeric">{duration(session.athlete.threshold / perUnit / 60)} /{unitLabel(units)}</p>
      <div><button disabled={locked} onclick={() => {
        pace = duration(session.athlete.threshold / perUnit / 60); error = ""; modal = "threshold";
      }}>Change threshold</button></div>
    </section>
  {/if}
{/if}

{#if modal === "review" && !review}
  <Modal title="Review suggestion" close={() => modal = undefined}>
    {#if reviewing}<p class="muted" role="status">Loading the change…</p>{/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row"><button class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
  </Modal>
{:else if modal === "review" && review}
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
    <p>{displayDate(away.span.start)} – {displayDate(away.span.end)}{away.span.note ? ` · ${away.span.note}` : ""}</p>
    {#if applied}
      <p>{away.span.availability === "Unavailable" ? "Remove planned workouts during this period." : "Review training availability during this period."}</p>
      <ul>{#each away.workouts as w (w.id)}
        <li>{shortDate(w.day)} · {w.title}</li>
      {:else}<li>No workouts in this period.</li>{/each}</ul>
    {:else}<p class="muted">Away revisions require the plan applied to the athlete's calendar.</p>{/if}
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row">
      <button class="primary" disabled={locked || !applied} onclick={() => away && mutate(() => services.applyAway(away?.span.id ?? ""), "Away revision applied.")}>Apply</button>
      <button disabled={locked || !applied} onclick={() => { modal = undefined; setFilter("To review"); void services.openRealign(); }}>Realign</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button>
    </div>
  </Modal>
{:else if modal === "threshold"}
  <Modal title="Change the Run threshold pace?" close={() => modal = undefined}>
    <p>Current threshold: {duration(session.athlete.threshold / perUnit / 60)} /{unitLabel(units)}</p>
    <form class="stack" onsubmit={(e) => {
      e.preventDefault();
      void mutate(() => services.setThreshold(pace), "Run threshold pace changed.");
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
{:else if modal === "resolve" && holder.injury}
  {const injury = $derived(holder.injury)}
  <Modal title="Mark resolved" close={() => modal = undefined}>
    <form class="stack" onsubmit={(e) => {
      e.preventDefault(); const day = parseDay(resolved); const item = injury;
      if (day && item) void mutate(async () => {
        if (!item.checkedRowRef) throw new Error("Review the injury report again.");
        const ticket = await services.openSpanEditor({ kind: "existing", checkedRowRef: item.checkedRowRef });
        const resolution = validateSpanResolve(openSpanEditorPolicy(ticket), day, today);
        const result = await services.resolveSpan(resolution.checkedRowRef, resolution.resolvedOn);
        if (!["saved", "alreadyThere"].includes(result.kind)) {
          throw new Error("message" in result ? result.message : "reason" in result ? result.reason : "The resolution needs another review.");
        }
      }, "Injury or illness marked resolved.");
    }}>
      <DateField label="Resolved on" bind:value={resolved} min={injury.start} max={today} />
      {#if error}<p class="error" role="alert">{error}</p>{/if}
      <div class="row"><button class="primary" disabled={locked}>Resolve</button><button type="button" class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
    </form>
  </Modal>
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
