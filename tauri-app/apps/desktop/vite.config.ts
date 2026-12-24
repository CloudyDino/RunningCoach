import { defineConfig, type Plugin } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

// @ts-expect-error process is a nodejs global
const host = process.env.TAURI_DEV_HOST;

// https://vite.dev/config/
export default defineConfig(({ mode }) => {
  const fixtureEntry: Plugin | undefined = mode === "fixtures" ? {
    name: "fixture-entry",
    transformIndexHtml: {
      order: "pre",
      handler: html => html.replace("/src/main.ts", "/src/test-main.ts"),
    },
  } : undefined;
  return {
  plugins: [svelte(), ...(fixtureEntry ? [fixtureEntry] : [])],
  // Inlined assets become data: URLs, which the CSP's font-src 'self' and img-src 'self' refuse.
  build: { assetsInlineLimit: 0 },

  // Vite options tailored for Tauri development and only applied in `tauri dev` or `tauri build`
  //
  // 1. prevent Vite from obscuring rust errors
  clearScreen: false,
  // 2. tauri expects a fixed port, fail if that port is not available
  server: {
    port: 1420,
    strictPort: true,
    host: host || false,
    hmr: host
      ? {
          protocol: "ws",
          host,
          port: 1421,
        }
      : undefined,
    watch: {
      // 3. tell Vite to ignore watching `src-tauri`
      ignored: ["**/src-tauri/**"],
    },
  },
  };
});