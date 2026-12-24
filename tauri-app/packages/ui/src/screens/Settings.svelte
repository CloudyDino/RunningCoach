<script lang="ts">
  import { untrack } from "svelte";
  import AthleteForm from "../components/AthleteForm.svelte";
  import Modal from "../components/Modal.svelte";
  import SpanForm from "../components/SpanForm.svelte";
  import { displayDate } from "../dates";
  import { distanceIn, inMiles, unitLabel } from "../format";
  import type { PlatformChrome } from "../platform";
  import { editableSpan } from "../services/timeOff";
  import { openSpanEditorPolicy, validateSpanDelete } from "../services/spanEditor";
  import type {
    AppState, Athlete, CeilingEdit, DisplayPreferencePatch, FormDisplay, Services, Span, Tab, Theme, TimeOffRecovery,
    TimeOffRow, Units,
  } from "../services/types";

  let { session, services, chrome, navigate }: {
    session: AppState; services: Services; chrome: PlatformChrome; navigate: (tab: Tab) => void;
  } = $props();
  const unitChoices: Units[] = ["Miles", "Kilometres"];
  const themes: Theme[] = ["Match system", "Light", "Dark"];
  const forms: FormDisplay[] = ["Follow intervals.icu", "Percent of fitness", "Absolute"];
  let modal = $state<"logout" | "key" | "remove" | "span" | "delete">();
  let person = $state.raw<Athlete>();
  let selectedSpan = $state.raw<Span>();
  let key = $state("");
  let clear = $state(false);
  let error = $state("");
  let notice = $state("");
  let changing = $state(false);
  let ceiling = $state<number | undefined>();
  const prefs = $derived(session.preferences);
  const owner = $derived(session.athletes.find(a => a.id === session.connection?.ownerId));
  const logout = $derived(session.connection?.method === "OAuth" ? "Disconnect" : "Log out");
  const locked = $derived(!!session.lock);
  let showOlder = $state(untrack(() => session.timeOff.showOlder));
  const current = $derived(session.timeOff.current);
  const recent = $derived(session.timeOff.recent);
  const older = $derived(session.timeOff.older);
  const ceilingSnapshot = $derived(session.settings?.ceiling);
  const ceilingUnit = $derived(session.generator.volumeUnit === "min" ? "seconds" : "metres");
  const ceilingValue = $derived.by(() => {
    if (ceilingUnit === "seconds") {
      const seconds = ceilingSnapshot?.amountSeconds;
      return seconds == null ? undefined : Number((seconds / 60).toFixed(1));
    }
    const metres = ceilingSnapshot?.amountMeters ?? (session.settings ? undefined : prefs.ceiling * 1609.344);
    return metres == null ? undefined : Number(distanceIn(metres / 1609.344, prefs.units).toFixed(1));
  });
  const ceilingWriteReason = "Volume ceiling writes are not available until plan write enablement completes.";
  const initials = (name: string) => name.split(" ").slice(0, 2).map(p => p[0]).join("");
  const displayAvailability = (row: TimeOffRow) => {
    const cap = row.span.capSec == null ? "" : ` · ≤ ${Math.round(row.span.capSec / 60)} min`;
    const value = row.span.availability[0] + row.span.availability.slice(1).toLowerCase();
    return `${value}${cap}`;
  };

  function open(which: typeof modal) {
    error = "";
    modal = which;
  }
  async function change(action: () => Promise<void>, success = "") {
    if (changing) return;
    changing = true;
    error = "";
    notice = "";
    try { await action(); notice = success; modal = undefined; }
    catch (e) { error = (e as Error).message; }
    finally { changing = false; }
  }
  function set(patch: DisplayPreferencePatch) {
    void change(() => services.setPreferences(patch));
  }
  function saveVolume(e: SubmitEvent) {
    e.preventDefault();
    if (!ceiling || ceiling <= 0) { error = "Enter a weekly ceiling greater than zero."; return; }
    const edit: CeilingEdit = ceilingUnit === "seconds"
      ? { amount: ceiling * 60, unit: "seconds" }
      : { amount: inMiles(ceiling, prefs.units) * 1609.344, unit: "metres" };
    void change(async () => { await services.setCeiling(edit); ceiling = undefined; }, "Weekly ceiling saved.");
  }
  async function recover(pendingId: string, action: "check" | "release") {
    error = "";
    try {
      await services.recover({
        pendingId,
        action,
        attestation: action === "release" ? { confirmed: true } : undefined,
      });
    } catch (e) { error = (e as Error).message; }
  }
</script>

{#snippet rowRecovery(recovery: TimeOffRecovery)}
  {#if recovery.kind === "pending" || recovery.kind === "confirmedMissing"}
    <section class="notice stack" aria-label="Time-off write recovery">
      <strong>{recovery.kind === "confirmedMissing" ? "Write not found" : "Pending write"}</strong>
      <p class="muted">{recovery.kind === "confirmedMissing"
        ? "The earlier write was not found. Check intervals.icu before releasing its reservation."
        : "This time-off change is waiting for confirmation."}</p>
      <div class="row">
        {#if recovery.allowed.includes("checkAgain")}
          <button disabled={locked} onclick={() => recover(recovery.pendingId, "check")}>Check again</button>
        {/if}
        {#if recovery.allowed.includes("release")}
          <button disabled={locked} onclick={() => recover(recovery.pendingId, "release")}>I've checked intervals.icu — release</button>
        {/if}
      </div>
    </section>
  {:else if recovery.kind === "stale"}<p class="warning">{recovery.message}</p>
  {:else if recovery.kind === "removed"}<p class="muted">Removed after a confirmed check.</p>{/if}
{/snippet}

{#snippet spanRow(item: TimeOffRow, span: Span)}
  <div class="setting-row row spread">
    <div>
      <strong>{span.kind} · {displayDate(span.start)}{span.start !== span.end ? ` – ${displayDate(span.end)}` : ""}</strong>
      <p class="muted">{displayAvailability(item)} · intervals.icu{item.span.injuryReport.kind !== "none"
        ? item.span.injuryReport.kind === "active" ? " · Open injury report"
          : ` · Resolved ${displayDate(item.span.injuryReport.resolvedOn)}` : ""}</p>
      {#if span.note}<p class="muted">{span.note}</p>{/if}
      {@render rowRecovery(item.recovery)}
    </div>
    <div class="row">
      <button class="ghost" aria-label={`Edit ${span.kind.toLowerCase()}: ${span.note || displayDate(span.start)}`}
        disabled={locked || !!item.span.canTrainSports?.length}
        onclick={() => { selectedSpan = span; open("span"); }}>Edit</button>
      <button class="danger-button" aria-label={`Delete ${span.kind.toLowerCase()}: ${span.note || displayDate(span.start)}`}
        disabled={locked}
        onclick={() => { selectedSpan = span; open("delete"); }}>Delete</button>
    </div>
  </div>
{/snippet}

{#if notice}<p class="notice success" role="status">{notice}</p>{/if}
{#if error && !modal}<p class="notice error" role="alert">{error}</p>{/if}
<section class="section">
  <div class="label"><h2>Account</h2><p>Your connected intervals.icu account.</p></div>
  <div class="row spread account">
    {#if owner}
      <div class="row person"><span class="avatar" aria-hidden="true">{initials(owner.name)}</span>
        <div><strong>{owner.name}</strong><small class="numeric">{owner.id} · {logout === "Disconnect" ? "OAuth sign-in" : "API-key sign-in"}</small></div></div>
    {/if}
    <div class="row">
      {#if logout === "Log out"}<button disabled={locked} onclick={() => { key = ""; open("key"); }}>Replace key</button>{/if}
      <button class="danger-button" disabled={locked} onclick={() => { clear = false; open("logout"); }}>{logout}</button>
    </div>
  </div>
</section>
<section class="section">
  <div class="label"><h2>Athletes</h2><p>Athletes you coach. Your connection must be able to read each one; RunningCoach checks when you add them.</p></div>
  <div class="stack">
    <div>{#each session.athletes as item, i (item.id)}
      <div class="setting-row row spread">
        <div class="row person"><span class="avatar" data-index={i % 3} aria-hidden="true">{initials(item.name)}</span>
          <div><strong>{item.name}</strong><small class="numeric">{item.id}</small></div></div>
        {#if item.id === owner?.id}<span class="tag">You</span>
        {:else}<button class="ghost" aria-label={`Remove ${item.name}`} disabled={locked} onclick={() => { person = item; open("remove"); }}>Remove</button>{/if}
      </div>
    {/each}</div>
    <AthleteForm {services} />
  </div>
</section>
<section class="section" id="time-off">
  <div class="label"><h2>Time off and injuries</h2><p>Time off from intervals.icu and this app.</p></div>
  <div class="stack">
    <div class="row spread"><p class="muted">Add from the Calendar: click a day or drag across days.</p>
      <button class="ghost" onclick={() => navigate("Calendar")}>Open Calendar</button></div>
    {#if session.timeOff.readError}<p class="notice warning" role="alert">{session.timeOff.readError}</p>{/if}
    {#if current.length || recent.length || older.length}
      <div>{#if current.length}
        <h3 class="caption">Current and upcoming</h3>
        {#each current as item (item.checkedRowRef)}{@render spanRow(item, editableSpan(item))}{/each}
      {/if}
      {#if recent.length}
        <h3 class="caption">Past 90 days</h3>
        {#each recent as item (item.checkedRowRef)}{@render spanRow(item, editableSpan(item))}{/each}
      {/if}
      </div>
      {#if older.length}
        <button class="ghost older-toggle" aria-expanded={showOlder}
          onclick={() => showOlder = !showOlder}>{showOlder ? "Hide" : "Show"} older ({older.length})</button>
        {#if showOlder}
          <div aria-label="Older time off"><h3 class="caption">Older</h3>
            {#each older as item (item.checkedRowRef)}{@render spanRow(item, editableSpan(item))}{/each}</div>
        {/if}
      {/if}
    {:else if !session.timeOff.readError}<p class="muted">No time off or injuries.</p>{/if}
  </div>
</section>
<section class="section">
  <div class="label"><h2>Display</h2></div>
  <div class="stack">
    <fieldset><legend>Units</legend><div class="row segmented">
      {#each unitChoices as units}<button aria-pressed={prefs.units === units} onclick={() => { ceiling = undefined; set({ units }); }} disabled={locked}>{units}</button>{/each}
    </div></fieldset>
    <fieldset><legend>Theme</legend><div class="row segmented">
      {#each themes as theme}<button aria-pressed={prefs.theme === theme} onclick={() => set({ theme })} disabled={locked}>{theme}</button>{/each}
    </div></fieldset>
    <fieldset><legend>Form shown as</legend><div class="row segmented">
      {#each forms as form}<button aria-pressed={prefs.form === form} onclick={() => set({ form })} disabled={locked}>{form}</button>{/each}
    </div></fieldset>
    <form class="row volume" onsubmit={saveVolume}>
      <label class="field">Weekly ceiling ({ceilingUnit === "seconds" ? "min" : unitLabel(prefs.units)})
        <input type="number" step="0.1" min="0.1" max="1000" required value={ceiling ?? ceilingValue ?? ""}
          oninput={(e) => ceiling = e.currentTarget.valueAsNumber} />
      </label>
      <button disabled aria-describedby="ceiling-write-reason">Save ceiling</button>
    </form>
    <p class="muted" id="ceiling-write-reason">{ceilingWriteReason}</p>
  </div>
</section>
<section class="section">
  <div class="label"><h2>AI explanations</h2><p>Optional. Off until a provider can be connected.</p></div>
  <p class="muted">Provider and key settings arrive with the AI feature. AI never writes to intervals.icu.</p>
</section>
<section class="section"><div class="label"><h2>About</h2></div>
  <div class="row muted">RunningCoach · Data from intervals.icu
    {#each chrome.links as link (link.label)}<a href={link.href}>{link.label}</a>{/each}
  </div>
</section>

{#if modal === "key"}
  <Modal title="Replace key" close={() => modal = undefined}>
    <form class="stack" onsubmit={(e) => { e.preventDefault(); void change(() => services.replaceKey(key),
      "Key replaced. RunningCoach now uses the new key."); }}>
      <label class="field">New API key <input type="password" bind:value={key} required autocomplete="off" /></label>
      {#if error || session.auth.keyError}<p class="error" role="alert">{error || session.auth.keyError}</p>{/if}
      <div class="row"><button class="primary" disabled={locked}>Save key</button>
        <button type="button" class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
    </form>
  </Modal>
{:else if modal === "logout"}
  <Modal title={logout === "Disconnect" ? "Disconnect intervals.icu?" : "Log out of intervals.icu?"} close={() => modal = undefined}>
    <p>Choose what happens to the local data.</p>
    <fieldset class="stack"><legend>Local data</legend>
      <label class="notice choice"><input type="radio" name="clear" bind:group={clear} value={false} />
        <span>Keep athletes, plans and settings <small>Reconnect with a key later and pick up where you left off</small></span></label>
      <label class="notice choice"><input type="radio" name="clear" bind:group={clear} value={true} />
        <span>Remove all local data <small>Athletes, plan history, unfinished-write recovery records and display settings; everything returns to its defaults</small></span></label>
    </fieldset>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row"><button class="danger-button" disabled={locked} onclick={() => change(() => services.logOut(clear))}>{logout}</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
  </Modal>
{:else if modal === "remove" && person}
  <Modal title={`Remove ${person.name}?`} close={() => modal = undefined}>
    <p>This removes the athlete from RunningCoach, not from intervals.icu.</p>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row"><button class="danger-button" disabled={locked} onclick={() => person && change(() => services.removeAthlete(person?.id ?? ""))}>Remove</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
  </Modal>
{:else if modal === "span"}
  <Modal title={selectedSpan ? "Edit time off" : "Add away period"} close={() => modal = undefined}>
    <SpanForm {services} span={selectedSpan} spans={current.concat(recent, older).map(editableSpan)}
      initialKind="Away" close={() => modal = undefined} />
  </Modal>
{:else if modal === "delete" && selectedSpan}
  <Modal title="Delete time off?" close={() => modal = undefined}>
    <p>{selectedSpan.kind} · {displayDate(selectedSpan.start)} · {selectedSpan.note}</p>
    {#if error}<p class="error" role="alert">{error}</p>{/if}
    <div class="row"><button class="danger-button" disabled={locked || changing} onclick={() => selectedSpan && change(async () => {
      if (!selectedSpan!.checkedRowRef) throw new Error("Review the time off entry again.");
      const ticket = await services.openSpanEditor({ kind: "existing", checkedRowRef: selectedSpan!.checkedRowRef });
      const result = await services.deleteSpan(validateSpanDelete(openSpanEditorPolicy(ticket)));
      if (result.kind !== "removed") throw new Error("message" in result ? result.message : "reason" in result ? result.reason : "The delete needs another review.");
    }, "Time off deleted.")}>Delete</button>
      <button class="ghost" onclick={() => modal = undefined}>Cancel</button></div>
  </Modal>
{/if}

<style>
  .section { display: grid; grid-template-columns: minmax(140px, 220px) minmax(0, 1fr); gap: 24px; align-items: start; border-bottom: 1px solid var(--border); padding: 3px 0 18px; }
  .section:last-of-type { border: 0; }
  .label { display: grid; gap: 5px; }
  .label h2 { font-size: 1.15rem; }
  .label p { color: var(--secondary); font-size: .9rem; }
  .setting-row { padding-block: 9px; border-bottom: 1px solid var(--border); }
  .person { align-items: center; gap: 12px; }
  .avatar { display: grid; place-items: center; border-radius: 50%; width: 30px; height: 30px; background: var(--cyan); color: #0f0f1a; font-weight: 700; font-size: .82rem; }
  .avatar[data-index="1"] { background: #a598ff; }.avatar[data-index="2"] { background: var(--pink); }
  .person small, .choice small { display: block; }
  .account { padding-block: 7px; }
  legend { color: var(--secondary); }
  .segmented { width: fit-content; gap: 2px; padding: 2px; border: 1px solid var(--border); border-radius: 9px; }
  .segmented button { border: 0; background: transparent; }
  .segmented button[aria-pressed="true"] { background: var(--active); }
  .volume { align-items: end; }
  .older-toggle { align-self: start; }
  @media (max-width: 760px) { .section { grid-template-columns: 1fr; gap: 12px; } }
</style>
