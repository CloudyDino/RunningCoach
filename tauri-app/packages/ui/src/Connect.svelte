<script lang="ts">
  import type { PlatformChrome } from "./platform";
  import type { AuthState, Connection, Services } from "./services/types";
  let { chrome, services, auth }: { chrome: PlatformChrome; services: Services; auth?: AuthState } = $props();
  let key = $state("");
  let id = $state("");
  let remember = $state(false);
  let seededAuth = $state(false);
  let observedRemember: boolean | undefined;
  let connecting = $state<Connection["method"]>();
  let error = $state("");
  let controller: AbortController | undefined;
  $effect(() => {
    const nextRemember = auth?.remember ?? false;
    if (observedRemember === nextRemember) return;
    if (!seededAuth) id = auth?.ownerId ?? "";
    remember = nextRemember;
    observedRemember = nextRemember;
    seededAuth = true;
  });
  async function connect(method: Connection["method"]) {
    if (connecting) return;
    error = "";
    connecting = method;
    controller = new AbortController();
    try { await services.signIn(method, remember, id, key, controller.signal); key = ""; }
    catch (e) { if (!controller.signal.aborted) error = (e as Error).message; }
    finally { connecting = undefined; }
  }
  async function persistRemember() {
    const desired = remember;
    try { await services.setRememberCredentials(desired); }
    catch (e) { remember = !desired; error = (e as Error).message; }
  }
</script>

<main class="connect" id="main">
  <form class="stack" aria-busy={!!connecting || auth?.starting || auth?.saving}
    onsubmit={(e) => { e.preventDefault(); void connect("API key"); }}>
    <strong class="brand">RunningCoach</strong>
    <h1>Connect intervals.icu</h1>
    <p class="muted">RunningCoach reads your runs, wellness and calendar, and writes plans back to your intervals.icu account.</p>
    <button class="primary" type="button" disabled={!!connecting} onclick={() => connect("OAuth")}>
      {connecting ? "Connecting…" : "Sign in with intervals.icu"}
    </button>
    {#if connecting === "OAuth"}
      <p class="muted" role="status">{chrome.connectingHelp}</p>
      <button class="ghost" type="button" onclick={() => controller?.abort()}>Cancel sign-in</button>
    {/if}
    <p class="muted">Or connect with an API key:</p>
    <label class="field">API key <input type="password" bind:value={key} autocomplete="off" /><small>{chrome.keyHelp}</small></label>
    <label class="field">Your athlete id <input bind:value={id} placeholder="i123456" autocapitalize="off" /><small>Shown on the same intervals.icu page.</small></label>
    <button class="primary" disabled={!!connecting}>{connecting === "API key" ? "Connecting…" : "Connect"}</button>
    {#if chrome.capabilities.offersRemember}
      <label class="choice"><input type="checkbox" bind:checked={remember} disabled={!!connecting}
        onchange={() => void persistRemember()} /> Remember me on this device</label>
    {/if}
    <p class="notice muted">Coach other athletes? Add them by id in <strong>Settings → Athletes</strong> once you're connected.</p>
    {#if error || auth?.error}<p class="error" role="alert">{error || auth?.error}</p>{/if}
    {#if auth?.oauthRevokeWarning}<p class="error" role="alert">{auth.oauthRevokeWarning}</p>{/if}
  </form>
</main>

<style>
  .connect { display: grid; place-items: center; min-height: 94dvh; padding: 32px 18px;
    background: radial-gradient(ellipse at 50% -25%, color-mix(in srgb, var(--accent) 12%, transparent), transparent 56%); }
  form { width: min(100%, 440px); }
  h1 { font-size: 2rem; }
  .brand::before { content: ""; display: inline-block; margin-right: 8px; width: 10px; height: 10px; border-radius: 50%; background: var(--brand); }
</style>
