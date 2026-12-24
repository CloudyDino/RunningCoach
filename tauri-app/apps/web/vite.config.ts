import { defineConfig, type Plugin } from "vite";
import { svelte } from "@sveltejs/vite-plugin-svelte";

export default defineConfig(({ mode }) => {
  const testEntry = mode === "fixtures" ? "/src/test-main.ts"
    : mode === "wasm-test" ? "/src/wasm-test-main.ts"
    : undefined;
  const testHtml: Plugin | undefined = testEntry ? {
    name: "test-entry",
    transformIndexHtml: {
      order: "pre",
      handler: html => {
        const entry = html.replace("/src/main.ts", testEntry);
        return mode === "wasm-test"
          ? entry.replace(
            "connect-src 'self' https://intervals.icu",
            "connect-src 'self' http://127.0.0.1:* http://localhost:*",
          )
          : entry;
      },
    },
  } : undefined;
  return {
    base: "/RunningCoach/",
    plugins: [svelte(), ...(testHtml ? [testHtml] : [])],
    publicDir: mode === "wasm-test" ? "public-wasm-test" : "public",
    // Inlined assets become data: URLs, which the CSP's font-src 'self' and img-src 'self' refuse.
    build: { assetsInlineLimit: 0 },
  };
});
