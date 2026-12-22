<script lang="ts">
  import type { Snippet } from "svelte";
  import Icon from "./Icon.svelte";
  let { title, close, children }: { title: string; close: () => void; children: Snippet } = $props();
  const headingId = $props.id();
  let dialog: HTMLDialogElement;
  $effect(() => {
    dialog.showModal();
    return () => dialog.close();
  });
</script>

<dialog bind:this={dialog} aria-labelledby={headingId} oncancel={close}>
  <div class="stack">
    <header class="row spread">
      <h2 id={headingId}>{title}</h2>
      <button class="ghost" aria-label="Close" onclick={close}><Icon name="Close" /></button>
    </header>
    {@render children()}
  </div>
</dialog>
