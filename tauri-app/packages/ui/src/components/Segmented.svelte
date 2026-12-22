<script lang="ts" generics="T extends string">
  let { legend, options, value = $bindable(), labels, disabled = false }: {
    legend: string; options: readonly T[]; value: T; labels?: Partial<Record<T, string>>; disabled?: boolean;
  } = $props();
  const name = $props.id();
</script>

<fieldset class="segmented-field" {disabled}>
  <legend>{legend}</legend>
  <div class="segmented">
    {#each options as option (option)}
      <label><input type="radio" {name} value={option} bind:group={value} /><span>{labels?.[option] ?? option}</span></label>
    {/each}
  </div>
</fieldset>

<style>
  legend { font-size: .86rem; font-weight: 600; margin-bottom: 6px; }
  .segmented { display: inline-flex; flex-wrap: wrap; border: 1px solid var(--border); border-radius: 9px; padding: 2px; gap: 2px; }
  label { position: relative; }
  input { position: absolute; opacity: 0; inset: 0; margin: 0; cursor: pointer; }
  span { display: block; padding: 6px 12px; border-radius: 7px; color: var(--secondary); font-size: .9rem; }
  input:checked + span { background: var(--active); color: var(--ink); font-weight: 650; }
  input:focus-visible + span { outline: 2px solid var(--accent); outline-offset: 1px; }
  fieldset:disabled span { opacity: .5; }
</style>
