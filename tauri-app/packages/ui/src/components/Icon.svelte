<script lang="ts">
  const paths = {
    Dashboard: "M3 3h7v7H3z M14 3h7v5h-7z M3 14h7v7H3z M14 12h7v9h-7z",
    Calendar: "M4 5h16v16H4z M8 3v4m8-4v4M4 10h16",
    Plan: "M4 4v16h16M7 15l4-4 3 2 6-7",
    Suggestions: "M9 18h6m-5 3h4M8 15a6 6 0 1 1 8 0l-1 2H9z",
    Settings: "M10 3h4l1 3 3-1 2 3-2 2 2 2v3l-3 1-1 3h-4l-1-3-3 1-2-3 2-2-2-2V7l3-1z M14 11a2 2 0 1 0-4 0 2 2 0 0 0 4 0",
    Refresh: "M20 5v5h-5m5 0A8 8 0 1 0 20 15",
    Chevron: "m6 9 6 6 6-6",
    Close: "m6 6 12 12M18 6 6 18",
    Next: "m9 6 6 6-6 6",
    Previous: "m15 6-6 6 6 6",
    Warning: "M12 4 2.5 20h19z M12 10v4.5 M12 17.5v.01",
    Check: "m5 12.5 4.5 4.5L19 7.5",
    Info: "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 11v5 M12 8v.01",
    Add: "M12 5v14M5 12h14",
    Pending: "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 12v.01",
  };
  let { name }: { name: keyof typeof paths } = $props();
</script>

<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor"
  stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
  <path d={paths[name]} />
</svg>
