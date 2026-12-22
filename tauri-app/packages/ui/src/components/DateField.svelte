<script lang="ts">
  import { displayDate, parseDay } from "../dates";
  import type { Day } from "../dates";
  let { label, value = $bindable(""), min, max, required = true, error, onblur }: {
    label: string; value?: string; min?: Day; max?: Day; required?: boolean; error?: string; onblur?: () => void;
  } = $props();
  const day = $derived(parseDay(value));
</script>

<label class="field">
  {label}
  <input type="date" bind:value {min} {max} {required} {onblur} aria-invalid={error ? true : undefined} />
  <small>{day ? displayDate(day) : "Choose a date"}</small>
  {#if error}<small class="error">{error}</small>{/if}
</label>
