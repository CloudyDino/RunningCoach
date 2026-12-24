import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { readFile, readdir, stat } from "node:fs/promises";
import { dirname, extname, join, relative, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

const BASE = "/RunningCoach/";
const DIST = fileURLToPath(new URL("../dist/", import.meta.url));
const ROOT = fileURLToPath(new URL("../../../../", import.meta.url));
const EXPECTED_CSP = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; "
  + "connect-src 'self' https://intervals.icu; style-src 'self'; font-src 'self'; "
  + "img-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; object-src 'none'";

async function allFiles(directory) {
  const entries = await readdir(directory, { withFileTypes: true });
  return (await Promise.all(entries.map(entry => {
    const path = join(directory, entry.name);
    return entry.isDirectory() ? allFiles(path) : [path];
  }))).flat();
}

function localPath(url, base = BASE) {
  const parsed = new URL(url, "https://pages.invalid");
  assert.equal(parsed.origin, "https://pages.invalid", `unexpected external resource: ${url}`);
  assert.ok(parsed.pathname.startsWith(base), `resource leaves the Pages base: ${url}`);
  return parsed.pathname.slice(base.length) || "index.html";
}

function refsIn(html) {
  return [...html.matchAll(/\b(?:href|src)="([^"]+)"/g)].map(match => match[1])
    .filter(value => !value.startsWith("http:") && !value.startsWith("https:"));
}

function attribute(tag, name) {
  return tag.match(new RegExp(`\\b${name}="([^"]+)"`, "i"))?.[1];
}

function pngSize(contents) {
  assert.equal(contents.subarray(1, 4).toString("ascii"), "PNG");
  return `${contents.readUInt32BE(16)}x${contents.readUInt32BE(20)}`;
}

const files = await allFiles(DIST);
const relativeFiles = files.map(path => relative(DIST, path).split(sep).join("/")).sort();
const forbiddenPath = /(?:^|\/)(?:preview|test|fixtures|service-worker|sw)(?:[-_.]|\/|$)|dashboard\.png$/i;
assert.equal(relativeFiles.some(path => forbiddenPath.test(path)), false, "production output contains a preview/test/SW resource");

const required = [
  "404.html",
  "favicon.svg",
  "index.html",
  "manifest.webmanifest",
  "privacy.html",
  "style.css",
  "icons/apple-touch-icon.png",
  "icons/icon-192.png",
  "icons/icon-512.png",
  "icons/icon-maskable-512.png",
];
for (const path of required) assert.ok(relativeFiles.includes(path), `missing production resource: ${path}`);
const gluePath = relativeFiles.find(path => /^wasm\/runningcoach_wasm_core-[0-9a-f]{12}\.js$/.test(path));
const binaryPath = relativeFiles.find(path => /^wasm\/runningcoach_wasm_core_bg-[0-9a-f]{12}\.wasm$/.test(path));
assert.ok(gluePath, "missing content-hashed Wasm glue");
assert.ok(binaryPath, "missing content-hashed Wasm binary");
assert.equal(relativeFiles.some(path => /^wasm\/runningcoach_wasm_core(?:_bg)?\.(?:js|wasm)$/.test(path)),
  false, "unhashed Wasm resource");

for (const path of ["privacy.html", "style.css", "favicon.svg"]) {
  assert.deepEqual(
    await readFile(join(DIST, path)),
    await readFile(join(ROOT, "site", path)),
    `built ${path} must preserve the existing site resource`,
  );
}

const html = await readFile(join(DIST, "index.html"), "utf8");
assert.equal(attribute(html.match(/<meta[^>]+http-equiv="Content-Security-Policy"[^>]*>/is)?.[0] ?? "", "content"), EXPECTED_CSP);
assert.equal(attribute(html.match(/<meta[^>]+name="referrer"[^>]*>/i)?.[0] ?? "", "content"), "no-referrer");
assert.equal(html.includes("unsafe-inline"), false);
assert.equal(html.includes("'unsafe-eval'"), false);
assert.equal(/<script(?![^>]*\bsrc=)[^>]*>/i.test(html), false, "index contains an inline script");
assert.equal(/<style(?:\s|>)/i.test(html), false, "index contains an inline stylesheet");
assert.equal(html.includes("data:"), false, "index contains an inlined data URL");

const themes = [...html.matchAll(/<meta[^>]+name="theme-color"[^>]*>/gi)]
  .map(([tag]) => [attribute(tag, "media"), attribute(tag, "content")]);
assert.deepEqual(themes, [
  ["(prefers-color-scheme: light)", "#FFFFFF"],
  ["(prefers-color-scheme: dark)", "#0F0F1A"],
]);
assert.equal(/name="(?:apple-mobile|mobile)-web-app-capable"/i.test(html), false);

const indexRefs = refsIn(html).filter(ref => !ref.startsWith("#"));
assert.deepEqual(indexRefs.sort(), [
  "/RunningCoach/manifest.webmanifest",
  "/RunningCoach/icons/icon-192.png",
  "/RunningCoach/icons/apple-touch-icon.png",
  ...indexRefs.filter(ref => ref.startsWith("/RunningCoach/assets/")),
].sort());
for (const ref of indexRefs) {
  assert.ok(ref.startsWith(BASE), `index resource leaves the Pages base: ${ref}`);
  await stat(join(DIST, localPath(ref)));
}
assert.match(html, /<script[^>]+src="\/RunningCoach\/assets\/index-[A-Za-z0-9_-]+\.js"/);
assert.match(html, /<link[^>]+href="\/RunningCoach\/assets\/index-[A-Za-z0-9_-]+\.css"/);
const mainRef = html.match(/src="(\/RunningCoach\/assets\/index-[A-Za-z0-9_-]+\.js)"/)?.[1];
assert.ok(mainRef);
const main = await readFile(join(DIST, localPath(mainRef)), "utf8");
assert.match(main, /wasm\/runningcoach_wasm_core-[0-9a-f]{12}\.js/);
assert.ok(main.includes(`wasm/${gluePath.slice("wasm/".length)}`), "entrypoint does not reference the built glue");
const glue = await readFile(join(DIST, gluePath), "utf8");
assert.ok(glue.includes(binaryPath.slice("wasm/".length)), "Wasm glue does not reference the built binary");
assert.equal(
  mainRef.match(/index-([A-Za-z0-9_-]+)\.js$/)?.[1],
  createHash("sha256").update(main).digest("hex").slice(0, 12),
  "entrypoint filename does not match its contents",
);
assert.equal(
  gluePath.match(/runningcoach_wasm_core-([0-9a-f]+)\.js$/)?.[1],
  createHash("sha256").update(glue).digest("hex").slice(0, 12),
  "Wasm glue filename does not match its contents",
);
const binary = await readFile(join(DIST, binaryPath));
assert.equal(
  binaryPath.match(/runningcoach_wasm_core_bg-([0-9a-f]+)\.wasm$/)?.[1],
  createHash("sha256").update(binary).digest("hex").slice(0, 12),
  "Wasm filename does not match its contents",
);
const glueImports = [...glue.matchAll(/\bfrom\s+["'](\.\/[^"']+)["']/g)].map(match => match[1].slice(2));
assert.ok(glueImports.length > 0, "Wasm glue has no local snippet imports");
for (const path of glueImports) {
  assert.match(path, /^snippets\/[^/]+-[0-9a-f]+\/[^/]+\.js$/, "Wasm snippet is not content-addressed");
  await stat(join(DIST, "wasm", path));
}

const manifest = JSON.parse(await readFile(join(DIST, "manifest.webmanifest"), "utf8"));
assert.deepEqual({
  id: manifest.id,
  name: manifest.name,
  short_name: manifest.short_name,
  start_url: manifest.start_url,
  scope: manifest.scope,
  display: manifest.display,
  background_color: manifest.background_color,
  theme_color: manifest.theme_color,
}, {
  id: BASE,
  name: "RunningCoach",
  short_name: "RunningCoach",
  start_url: BASE,
  scope: BASE,
  display: "minimal-ui",
  background_color: "#0F0F1A",
  theme_color: "#0F0F1A",
});
const expectedIcons = [
  ["icons/icon-192.png", "192x192", "any"],
  ["icons/icon-512.png", "512x512", "any"],
  ["icons/icon-maskable-512.png", "512x512", "maskable"],
];
assert.deepEqual(manifest.icons.map(icon => [icon.src, icon.sizes, icon.purpose]), expectedIcons);
for (const [path, size, purpose] of expectedIcons) {
  assert.equal(pngSize(await readFile(join(DIST, path))), size, `${purpose} icon dimensions`);
}
assert.equal(pngSize(await readFile(join(DIST, "icons/apple-touch-icon.png"))), "180x180");

const productionText = (await Promise.all(files
  .filter(path => [".html", ".css", ".js", ".mjs", ".json", ".webmanifest"].includes(extname(path)))
  .map(path => readFile(path, "utf8")))).join("\n");
for (const marker of [
  "browser_configure_test",
  "RUNNINGCOACH_TEST_UPSTREAM_URL",
  "http://127.0.0.1:",
  "test-main.ts",
  "wasm-test-main.ts",
  "serviceWorker.register",
  "dist-test",
  "dist-wasm-test",
]) assert.equal(productionText.includes(marker), false, `production artifact contains ${marker}`);
assert.match(productionText, /RunningCoach does not run inside another page\./);
assert.match(productionText, /a service worker it does not install controls this page/);
assert.equal(/\burl\(\s*["']?data:/i.test(productionText), false, "production CSS inlines an asset");
for (const cssPath of relativeFiles.filter(path => path.endsWith(".css"))) {
  const css = await readFile(join(DIST, cssPath), "utf8");
  for (const match of css.matchAll(/url\((?:"([^"]+)"|'([^']+)'|([^)]+))\)/g)) {
    const ref = (match[1] ?? match[2] ?? match[3]).trim();
    assert.equal(ref.startsWith("data:"), false, `inlined asset in ${cssPath}`);
    await stat(ref.startsWith(BASE) ? join(DIST, localPath(ref)) : resolve(DIST, dirname(cssPath), ref));
  }
}

const privacy = await readFile(join(DIST, "privacy.html"), "utf8");
for (const statement of [
  "no analytics and no third-party scripts",
  "connects directly to intervals.icu",
  "Remove all local data",
  "Revoking access",
]) assert.ok(privacy.includes(statement), `privacy policy is missing: ${statement}`);
for (const ref of refsIn(privacy)) {
  if (!ref.startsWith("https:") && ref !== "./") await stat(join(DIST, ref));
}

const notFound = await readFile(join(DIST, "404.html"), "utf8");
assert.equal(notFound.includes('href="/RunningCoach/"'), true);
assert.notEqual(notFound, html);
assert.equal(/<script(?:\s|>)/i.test(notFound), false, "404 page contains executable content");

const MIME = {
  ".css": "text/css; charset=utf-8",
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".json": "application/json",
  ".png": "image/png",
  ".svg": "image/svg+xml",
  ".wasm": "application/wasm",
  ".webmanifest": "application/manifest+json",
};

async function serveArtifact() {
  const root = resolve(DIST);
  return createServer(async (request, response) => {
    let pathname;
    try {
      pathname = decodeURIComponent(new URL(request.url, "http://localhost").pathname);
    } catch {
      response.writeHead(400, { "Content-Type": "text/plain; charset=utf-8" }).end("Bad request");
      return;
    }
    if (!pathname.startsWith(BASE)) {
      response.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" }).end("Not found");
      return;
    }
    let path = resolve(root, pathname.slice(BASE.length) || "index.html");
    if (path !== root && !path.startsWith(root + sep)) {
      response.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" }).end("Not found");
      return;
    }
    try {
      if ((await stat(path)).isDirectory()) path = join(path, "index.html");
      const body = await readFile(path);
      response.writeHead(200, { "Content-Type": MIME[extname(path)] ?? "application/octet-stream" }).end(body);
    } catch {
      const body = await readFile(join(root, "404.html"));
      response.writeHead(404, { "Content-Type": MIME[".html"], "X-Content-Type-Options": "nosniff" }).end(body);
    }
  });
}

const server = await serveArtifact();
await new Promise((resolveListen, rejectListen) => {
  server.once("error", rejectListen);
  server.listen(0, "127.0.0.1", resolveListen);
});
try {
  const address = server.address();
  assert.ok(address && typeof address !== "string");
  const origin = `http://127.0.0.1:${address.port}`;
  const root = await fetch(`${origin}${BASE}`);
  assert.equal(root.status, 200);
  assert.equal(await root.text(), html);

  const callback = await fetch(`${origin}${BASE}?code=synthetic-code&state=synthetic-state`);
  assert.equal(callback.status, 200, "the exact trailing-slash OAuth callback path");
  assert.equal(await callback.text(), html);

  for (const ref of indexRefs) {
    const response = await fetch(new URL(ref, origin));
    assert.equal(response.status, 200, ref);
    assert.equal(response.headers.get("content-type"), MIME[extname(ref)], ref);
  }

  const wasm = await fetch(`${origin}${BASE}${binaryPath}`);
  assert.equal(wasm.status, 200);
  assert.equal(wasm.headers.get("content-type"), "application/wasm");

  const wasmGlue = await fetch(`${origin}${BASE}${gluePath}`);
  assert.equal(wasmGlue.status, 200);
  assert.equal(wasmGlue.headers.get("content-type"), "text/javascript; charset=utf-8");

  const missing = await fetch(`${origin}${BASE}missing/path`);
  assert.equal(missing.status, 404);
  assert.equal(missing.headers.get("x-content-type-options"), "nosniff");
  assert.equal(await missing.text(), notFound);

  const malformed = await fetch(`${origin}${BASE}%E0`);
  assert.equal(malformed.status, 400);
} finally {
  await new Promise(resolveClose => server.close(resolveClose));
}

console.log(`Validated ${relativeFiles.length} production Pages artifacts.`);
