<script lang="ts">
  import { onMount } from "svelte";
  import AthleteForm from "./components/AthleteForm.svelte";
  import Icon from "./components/Icon.svelte";
  import Modal from "./components/Modal.svelte";
  import Connect from "./Connect.svelte";
  import Calendar from "./screens/Calendar.svelte";
  import Dashboard from "./screens/Dashboard.svelte";
  import Plan from "./screens/Plan.svelte";
  import Suggestions from "./screens/Suggestions.svelte";
  import Settings from "./screens/Settings.svelte";
  import { provideToday } from "./clock";
  import { providePageHeader, updatedText } from "./header.svelte";
  import type { PlatformChrome } from "./platform";
  import type { AppState, ServiceFailure, Services, Tab } from "./services/types";

  let { chrome, services }: { chrome: PlatformChrome; services: Services } = $props();
  const tabs: Tab[] = ["Dashboard", "Calendar", "Plan", "Suggestions", "Settings"];
  let tab = $state<Tab>("Dashboard");
  let session = $state.raw<AppState>();
  let loading = $state(true);
  let ready = $state(false);
  let error = $state("");
  let serviceFailure = $state<ServiceFailure>();
  let panelError = $state("");
  let overlay = $state<"athletes" | "add" | "shortcuts">();
  const athlete = $derived(session?.athletes.find(a => a.id === session?.athleteId));
  const initials = $derived(athlete?.name.split(" ").slice(0, 2).map(p => p[0]).join("") ?? "");
  const athleteDetail = $derived(session && (session.athleteId === session.connection?.ownerId
    ? `You · coaching ${session.athletes.length - 1}` : session.athleteId));
  const reviewCount = $derived(session?.suggestions.actionable ?? 0);
  const mac = typeof navigator !== "undefined" && /Mac/.test(navigator.platform);
  const cmd = mac ? "⌘" : "Ctrl";
  const suggestionCountId = $props.id();
  const header = providePageHeader();
  provideToday(() => session!.today);
  let now = $state(Date.now());

  onMount(() => {
    const dispose = services.subscribe(event => {
      if (event.type === "loading") loading = true;
      else if (event.type === "failure") { serviceFailure = event.failure; loading = false; }
      else if (event.type === "calendar") {
        if (session) {
          session = { ...session, calendar: { ...session.calendar, read: event.calendar } };
          loading = false;
        }
      } else { session = event.state; serviceFailure = undefined; loading = false; ready = true; }
    });
    void refresh();
    const tick = setInterval(() => now = Date.now(), 60_000);
    return () => { dispose(); clearInterval(tick); };
  });

  async function refresh() {
    error = "";
    serviceFailure = undefined;
    try { await services.refresh(); ready = true; now = Date.now(); }
    catch (e) { error = (e as Error).message; }
    finally { loading = false; }
  }
  async function selectAthlete(id: string) {
    panelError = "";
    try { if (id !== session?.athleteId) await services.selectAthlete(id); overlay = undefined; }
    catch (e) { panelError = (e as Error).message; }
  }
  function navigate(next: Tab) {
    tab = next;
    overlay = undefined;
    window.scrollTo({ top: 0 });
  }
  function shortcut(event: KeyboardEvent) {
    if (!chrome.capabilities.shortcuts || !session?.connection || event.defaultPrevented || event.altKey || event.shiftKey) return;
    if (!(mac ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey)) return;
    if (document.querySelector("dialog[open]") && !(event.key === "/" && overlay === "shortcuts")) return;
    const next = /^[1-5]$/.test(event.key) ? tabs[Number(event.key) - 1] : undefined;
    if (next) navigate(next);
    else if (event.key.toLowerCase() === "r") void refresh();
    else if (event.key === "/") overlay = overlay === "shortcuts" ? undefined : "shortcuts";
    else return;
    event.preventDefault();
  }
</script>

<svelte:window onkeydown={shortcut} />

<div class="app" data-theme={session?.preferences.theme ?? "Match system"}>
  <a class="skip" href="#main">Skip to content</a>
  {#if !session}
    <main class="notice" id="main" role={serviceFailure || error ? "alert" : "status"}>
      {#if serviceFailure}{serviceFailure.message}
      {:else if error}{error}
      {:else}RunningCoach · Loading…{/if}
    </main>
  {:else if !session.connection}
    <Connect {chrome} {services} auth={session.auth} />
    {#if chrome.note || chrome.links.length}
      <footer class="web-footer row">
        {#if chrome.note}<small>{chrome.note}</small>{/if}
        {#each chrome.links as link (link.label)}<a href={link.href}>{link.label}</a>{/each}
      </footer>
    {/if}
  {:else}
    <div class="shell">
      <aside class="rail" aria-label="RunningCoach sidebar">
        <strong class="brand">RunningCoach</strong>
        <button class="switcher" onclick={() => { panelError = ""; overlay = "athletes"; }}>
          <span class="sr-only">Switch athlete:</span>
          <span class="avatar" aria-hidden="true">{initials}</span>
          <span class="athlete-name"><strong>{athlete?.name}</strong><small>{athleteDetail}</small></span>
          <Icon name="Chevron" />
        </button>
        <nav aria-label="Main navigation">
          {#each tabs as page (page)}
            <button aria-current={tab === page ? "page" : undefined}
              aria-describedby={page === "Suggestions" && reviewCount ? suggestionCountId : undefined}
              title={page} class={{ ghost: true, bottom: page === "Settings" }} onclick={() => navigate(page)}>
              <Icon name={page} /><span>{page}</span>
              {#if page === "Suggestions" && reviewCount}
                <small class="nav-count tag" aria-hidden="true" data-count={reviewCount}></small>
                <span id={suggestionCountId} hidden>{reviewCount} to review</span>
              {/if}
            </button>
          {/each}
        </nav>
        <div class="connection muted" title="Connected to intervals.icu"><span class="dot"></span><span>Connected to intervals.icu</span></div>
      </aside>
      <div class="content">
        {#if chrome.note}<p class="top-note">{chrome.note}</p>{/if}
        {#if session.auth.oauthRevokeWarning}<p class="notice error" role="alert">{session.auth.oauthRevokeWarning}</p>{/if}
        <main class="stack page" id="main" tabindex="-1" aria-busy={loading}>
          <div class="page-heading">
            <h1>{header.title ?? tab}</h1>
            <small class="context">{header.context ?? athlete?.name}{header.detail ? ` · ${header.detail}` : ""}</small>
            {#if header.leading}<div class="row leading">{@render header.leading()}</div>{/if}
            <span class="grow"></span>
            {#if chrome.capabilities.shortcuts}
              <button class="ghost shortcuts" onclick={() => overlay = "shortcuts"} aria-label="Keyboard shortcuts"><kbd>{cmd}</kbd> <kbd>/</kbd> shortcuts</button>
            {/if}
            {#if tab === "Dashboard" && session.updatedAt}
              <small class="stamp">{updatedText(session.updatedAt, now)}</small>
            {/if}
            {#if header.tools}{@render header.tools()}{/if}
            <button class="icon" aria-label="Refresh" title="Refresh" disabled={loading} onclick={refresh}><Icon name="Refresh" /></button>
            {#if header.actions}{@render header.actions()}{/if}
          </div>
          {#if session.lock}
            <div class="notice row" role="status">
              <span>{session.lock.reason}</span>
            </div>
          {/if}
          {#if serviceFailure}<div class="notice" role="alert">{serviceFailure.message}</div>{/if}
          {#if loading}<p class="notice muted" role="status">Loading…</p>{/if}
          {#if error}<div class="notice row"><p class="error" role="alert">{error}</p><button onclick={refresh}>Try again</button></div>{/if}
          {#if ready}
            {#if session.availableTabs && !session.availableTabs.includes(tab)}
              <section class="notice" role="status">
                <h2>{tab} is not connected yet</h2>
                <p class="muted">This migration build exposes account and sign-in state here; this screen remains owned by a later slice.</p>
              </section>
            {:else}
              {#key session.athleteId}
                {#if tab === "Dashboard"}<Dashboard {session} {navigate} />
                {:else if tab === "Calendar"}<Calendar {session} {services} shortcuts={chrome.capabilities.shortcuts} />
                {:else if tab === "Plan"}<Plan {session} {services} viewCalendar={() => navigate("Calendar")} />
                {:else if tab === "Suggestions"}<Suggestions {session} {services} shortcuts={chrome.capabilities.shortcuts} />
                {:else if tab === "Settings"}<Settings {session} {services} {chrome} {navigate} />{/if}
              {/key}
            {/if}
          {/if}
        </main>
        {#if chrome.links.length}
          <footer class="web-footer row">{#each chrome.links as link (link.label)}<a href={link.href}>{link.label}</a>{/each}</footer>
        {/if}
      </div>
    </div>
    {#if overlay === "athletes"}
      <Modal title="Switch athlete" close={() => overlay = undefined}>
        {#each session.athletes as item (item.id)}
          <button aria-pressed={item.id === session.athleteId} onclick={() => selectAthlete(item.id)} disabled={!!session.lock}>
            {item.name} · {item.id}
          </button>
        {/each}
        <button onclick={() => overlay = "add"} disabled={!!session.lock}>Add athlete</button>
        <button onclick={() => navigate("Settings")}>Settings</button>
        <p class="row status muted"><span class="dot"></span><span class="grow">Connected to intervals.icu</span>
          {#if chrome.capabilities.updatedStamp && session.updatedAt}<small>{updatedText(session.updatedAt, now)}</small>{/if}</p>
        {#if panelError}<p class="error" role="alert">{panelError}</p>{/if}
      </Modal>
    {:else if overlay === "add"}
      <Modal title="Add athlete" close={() => overlay = undefined}><AthleteForm {services} onAdded={() => overlay = "athletes"} /></Modal>
    {:else if overlay === "shortcuts"}
      <Modal title="Keyboard shortcuts" close={() => overlay = undefined}>
        <dl>
          <div><dt><kbd>{cmd} 1–5</kbd></dt><dd>Open Dashboard, Calendar, Plan, Suggestions or Settings</dd></div>
          <div><dt><kbd>{cmd} R</kbd></dt><dd>Refresh</dd></div>
          <div><dt><kbd>{cmd} /</kbd></dt><dd>Show or hide keyboard shortcuts</dd></div>
          <div><dt><kbd>←</kbd> <kbd>→</kbd> <kbd>T</kbd></dt><dd>Previous month, next month, today</dd></div>
          <div><dt><kbd>J</kbd> <kbd>K</kbd> <kbd>A</kbd> <kbd>R</kbd></dt><dd>Next, previous, accept or reject a suggestion</dd></div>
          <div><dt><kbd>Esc</kbd></dt><dd>Close</dd></div>
        </dl>
      </Modal>
    {/if}
  {/if}
</div>

<style>
  .shell { display: grid; grid-template-columns: 237px minmax(0, 1fr); min-height: 100dvh; }
  .rail { position: sticky; top: 0; height: 100dvh; display: flex; flex-direction: column; gap: 18px; padding: 18px 10px; background: var(--rail); border-right: 1px solid var(--border); }
  .brand { display: flex; align-items: center; gap: 8px; padding-inline: 10px; font-size: 1.1rem; }
  .brand::before { content: ""; flex: 0 0 10px; width: 10px; height: 10px; border-radius: 50%; background: var(--brand); }
  .switcher { text-align: left; display: flex; gap: 9px; align-items: center; width: 100%; padding: 10px 9px; }
  .avatar { display: grid; place-items: center; flex: 0 0 30px; height: 30px; border-radius: 100%; font-size: .78rem; font-weight: 750; background: var(--cyan); color: #0f0f1a; }
  .athlete-name { flex: 1; min-width: 0; display: grid; }
  .athlete-name strong, .athlete-name small { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  nav { display: flex; flex: 1; flex-direction: column; gap: 3px; }
  nav button { display: flex; gap: 12px; align-items: center; min-height: 41px; text-align: left; color: var(--secondary); }
  nav button[aria-current] { color: var(--ink); }
  .nav-count { margin-left: auto; }
  .nav-count::before { content: attr(data-count); }
  .bottom { margin-top: auto; }
  .connection { border-top: 1px solid var(--border); display: flex; align-items: center; gap: 10px; padding: 14px 10px 5px; font-size: .82rem; }
  .status .grow { flex: 1; }
  .dot { width: 7px; height: 7px; border-radius: 100%; background: var(--good); flex: 0 0 7px; }
  .content { min-width: 0; display: flex; flex-direction: column; }
  .page { padding: 28px; flex: 1; }
  .top-note { background: var(--rail); color: var(--secondary); padding: 8px 28px; }
  .web-footer { justify-content: center; gap: 16px; padding: 10px 20px; }
  kbd { border: 1px solid var(--border); border-radius: 4px; padding: 1px 3px; font-family: var(--mono); font-size: .8rem; }
  dl { display: grid; gap: 12px; margin: 0; }
  dl div { display: grid; grid-template-columns: 120px 1fr; }
  dd { margin: 0; }
  @media (max-width: 1099px) and (min-width: 600px) {
    .shell { grid-template-columns: 80px minmax(0, 1fr); }
    .rail { align-items: stretch; }
    .brand { font-size: 0; justify-content: center; }
    .switcher { justify-content: center; }
    .athlete-name { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
    .switcher :global(svg), .connection span:last-child, .nav-count { display: none; }
    nav button { flex-direction: column; justify-content: center; gap: 2px; padding: 5px 0; font-size: .72rem; }
    .page { padding: 20px; }
  }
  @media (max-width: 599px) {
    .shell { display: block; padding-bottom: calc(60px + env(safe-area-inset-bottom)); }
    :global(html) { scroll-padding-bottom: calc(64px + env(safe-area-inset-bottom)); }
    .rail { z-index: 1; height: auto; padding: 6px 12px; flex-direction: row; justify-content: space-between; border: 0; border-bottom: 1px solid var(--border); }
    .brand { padding: 0; }
    .switcher { width: auto; max-width: 52%; padding: 4px 8px; }
    .athlete-name small, .connection { display: none; }
    .nav-count { display: none; }
    nav { position: fixed; z-index: 1; inset: auto 0 0; display: grid; grid-template-columns: repeat(5, 1fr); gap: 0; padding: 4px 3px env(safe-area-inset-bottom); background: var(--rail); border-top: 1px solid var(--border); }
    nav button { flex-direction: column; justify-content: center; gap: 3px; font-size: .72rem; padding: 3px 0; }
    .bottom { margin-top: 0; }
    .page { padding: 14px 12px; }
    .top-note { padding-inline: 12px; font-size: .8rem; }
  }
  /* Kotlin's short window, a phone held sideways: a compact rail with the avatar and four tabs; Settings opens from the athlete sheet. */
  @media (max-height: 479px) and (orientation: landscape) {
    .shell { display: grid; grid-template-columns: 64px minmax(0, 1fr); padding-bottom: 0; }
    :global(html) { scroll-padding-bottom: 0; }
    .rail { position: sticky; top: 0; height: 100dvh; width: 64px; flex-direction: column; justify-content: flex-start; align-items: center;
      gap: 4px; padding: 8px 4px; overflow-y: auto; border: 0; border-right: 1px solid var(--border); }
    .brand, .connection, .bottom, .nav-count { display: none; }
    .switcher { width: 48px; max-width: none; justify-content: center; padding: 4px; }
    .switcher :global(svg) { display: none; }
    .athlete-name { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
    nav { position: static; display: flex; flex-direction: column; gap: 4px; padding: 0; border: 0; background: none; }
    nav button { width: 48px; min-height: 48px; padding: 0; justify-content: center; font-size: 0; gap: 0; }
    nav button span { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
    .page { padding: 12px 16px; }
  }
</style>
