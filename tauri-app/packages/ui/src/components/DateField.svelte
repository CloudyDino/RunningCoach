<script lang="ts">
  import { displayDate, parseDay } from "../dates";
  import type { Day } from "../dates";
  let { label, value = $bindable(""), min, max, required = true }: {
    label: string; value?: string; min?: Day; max?: Day; required?: boolean;
  } = $props();
  const day = $derived(parseDay(value));
</script>

<label class="field">
  {label}
  <input type="date" bind:value {min} {max} {required} />
  <small>{day ? displayDate(day) : "Choose a date"}</small>
</label>
