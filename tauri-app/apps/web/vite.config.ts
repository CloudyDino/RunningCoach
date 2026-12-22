import { defineConfig } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

export default defineConfig({
  base: "/RunningCoach/",
  plugins: [svelte()],
  // Inlined assets become data: URLs, which the CSP's font-src 'self' and img-src 'self' refuse.
  build: { assetsInlineLimit: 0 },
});
