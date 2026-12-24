import { defineConfig, type Plugin } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

export default defineConfig(({ mode }) => {
  const fixtureEntry: Plugin | undefined = mode === "fixtures" ? {
    name: "fixture-entry",
    transformIndexHtml: {
      order: "pre",
      handler: html => html.replace("/src/main.ts", "/src/test-main.ts"),
    },
  } : undefined;
  return {
    base: "/RunningCoach/",
    plugins: [svelte(), ...(fixtureEntry ? [fixtureEntry] : [])],
    // Inlined assets become data: URLs, which the CSP's font-src 'self' and img-src 'self' refuse.
    build: { assetsInlineLimit: 0 },
  };
});
