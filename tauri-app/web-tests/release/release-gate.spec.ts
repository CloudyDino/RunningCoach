import { expect, test, type Page } from '@playwright/test';
import { readFile, readdir } from 'node:fs/promises';
import http from 'node:http';
import { extname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const appUrl = 'http://127.0.0.1:5901/RunningCoach/';
const appOrigin = 'http://127.0.0.1:5901';
const appPrefix = '/RunningCoach/';
const distDirectory = fileURLToPath(new URL('../../apps/web/dist', import.meta.url));
const syntheticWorkerPath = '/__release_gate__/pass-through-worker.js';
const forbiddenArtifactPattern =
  /(?:^|[/_.-])(fixtures?|playwright|previews?|test-results?|screenshots?|service-worker|sw\.js|dist-wasm-test|public-wasm-test)(?:[/_.-]|$)/i;
const forbiddenBytes = [
  'browser_configure_test',
  'RUNNINGCOACH_TEST_UPSTREAM_URL',
  '__runningCoachWasmTest',
  'playwright-pending-plan',
  'dist-wasm-test',
  'public-wasm-test',
  'http://127.0.0.1:',
];

type RawResponse = {
  body: string;
  headers: http.IncomingHttpHeaders;
  status: number;
};

async function listFiles(directory: string): Promise<string[]> {
  const entries = await readdir(directory, { withFileTypes: true });
  const files = await Promise.all(
    entries.map(async (entry) => {
      const path = join(directory, entry.name);
      return entry.isDirectory() ? listFiles(path) : [path];
    }),
  );
  return files.flat();
}

function rawRequest(path: string, method = 'GET'): Promise<RawResponse> {
  return new Promise((resolvePromise, reject) => {
    const request = http.request(
      {
        host: '127.0.0.1',
        method,
        path,
        port: 5901,
      },
      (response) => {
        const chunks: Buffer[] = [];
        response.on('data', (chunk: Buffer) => chunks.push(chunk));
        response.on('end', () =>
          resolvePromise({
            body: Buffer.concat(chunks).toString('utf8'),
            headers: response.headers,
            status: response.statusCode ?? 0,
          }),
        );
      },
    );
    request.on('error', reject);
    request.end();
  });
}

function pngDimensions(bytes: Buffer): { height: number; width: number } {
  expect(bytes.subarray(1, 4).toString('ascii')).toBe('PNG');
  return { height: bytes.readUInt32BE(20), width: bytes.readUInt32BE(16) };
}

async function installSafetyProbes(page: Page) {
  const pageErrors: string[] = [];
  const consoleErrors: string[] = [];
  page.on('pageerror', (error) => pageErrors.push(error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') consoleErrors.push(message.text());
  });
  await page.addInitScript(() => {
    const state = {
      cspViolations: [] as string[],
      idbOpens: 0,
      storageAccesses: 0,
    };
    Object.defineProperty(window, '__releaseGateProbes', { configurable: true, value: state });
    document.addEventListener('securitypolicyviolation', (event) =>
      state.cspViolations.push(`${event.effectiveDirective}: ${event.blockedURI}`),
    );

    for (const method of ['clear', 'getItem', 'key', 'removeItem', 'setItem'] as const) {
      const original = Storage.prototype[method] as (...args: unknown[]) => unknown;
      Object.defineProperty(Storage.prototype, method, {
        configurable: true,
        value: function (...args: unknown[]) {
          state.storageAccesses += 1;
          return original.apply(this, args);
        },
      });
    }
    const originalOpen = IDBFactory.prototype.open;
    Object.defineProperty(IDBFactory.prototype, 'open', {
      configurable: true,
      value: function (...args: Parameters<typeof originalOpen>) {
        state.idbOpens += 1;
        return originalOpen.apply(this, args);
      },
    });
  });
  return { consoleErrors, pageErrors };
}

async function probeState(page: Page) {
  return page.evaluate(() => {
    const state = (
      window as Window & {
        __releaseGateProbes: {
          cspViolations: string[];
          idbOpens: number;
          storageAccesses: number;
        };
      }
    ).__releaseGateProbes;
    return { ...state };
  });
}

test('release candidate contains only referenced production resources', async ({ page, request }) => {
  const allFiles = await listFiles(distDirectory);
  const relativeFiles = allFiles.map((file) => relative(distDirectory, file).replaceAll('\\', '/'));
  for (const file of relativeFiles) {
    expect(file, `preview/test artifact: ${file}`).not.toMatch(forbiddenArtifactPattern);
    expect(extname(file), `source map shipped: ${file}`).not.toBe('.map');
  }

  const textFiles = allFiles.filter((file) =>
    ['.css', '.gitignore', '.html', '.js', '.json', '.svg', '.ts', '.webmanifest'].includes(
      extname(file) || relative(distDirectory, file).split('/').pop()!,
    ),
  );
  for (const file of textFiles) {
    const contents = await readFile(file, 'utf8');
    for (const marker of forbiddenBytes) {
      expect(contents, `${marker} leaked into ${relative(distDirectory, file)}`).not.toContain(marker);
    }
    expect(contents, `source map reference in ${relative(distDirectory, file)}`).not.toContain(
      'sourceMappingURL=',
    );
    expect(contents, `inline data asset in ${relative(distDirectory, file)}`).not.toMatch(
      /\b(?:data|blob):/i,
    );
  }

  const response = await request.get(appUrl);
  expect(response.status()).toBe(200);
  const html = await response.text();
  expect(html).not.toMatch(/<script(?![^>]*\bsrc=)[^>]*>/i);
  expect(html).not.toMatch(/<style\b/i);
  expect(html).not.toMatch(/\b(?:data|blob):/i);

  const indexReferences = [...html.matchAll(/\b(?:href|src)="([^"]+)"/gi)].map((match) => match[1]!);
  expect(indexReferences).toContain('/RunningCoach/manifest.webmanifest');
  for (const reference of indexReferences.filter((value) => !value.startsWith('#'))) {
    if (reference.startsWith('/')) expect(reference.startsWith(appPrefix)).toBe(true);
    const url = new URL(reference, appUrl);
    expect(url.origin).toBe(appOrigin);
    expect(url.pathname.startsWith(appPrefix)).toBe(true);
    const asset = await request.get(url.href);
    expect(asset.status(), `${reference} did not resolve`).toBe(200);
  }
  const scriptReference = indexReferences.find((reference) => /\/assets\/.*\.js$/u.test(reference));
  const styleReference = indexReferences.find((reference) => /\/assets\/.*\.css$/u.test(reference));
  expect(scriptReference).toMatch(/\/assets\/[^/]+-[A-Za-z0-9_-]{8,}\.js$/);
  expect(styleReference).toMatch(/\/assets\/[^/]+-[A-Za-z0-9_-]{8,}\.css$/);

  await page.goto(appUrl);
  const body = await page.locator('body').innerText();
  expect(body).not.toMatch(/\b(?:fixture|preview|test|demo|fake|stub)\b/i);
  const inlineAssetReferences = await page.locator('[src], [href], style').evaluateAll((elements) =>
    elements.flatMap((element) =>
      [element.getAttribute('src'), element.getAttribute('href'), element.getAttribute('style')].filter(
        (value): value is string => Boolean(value),
      ),
    ),
  );
  expect(inlineAssetReferences.some((value) => /(?:data|blob):/i.test(value))).toBe(false);
});

test('privacy page is preserved and static', async ({ request, page }) => {
  const response = await request.get(`${appUrl}privacy.html`);
  expect(response.status()).toBe(200);
  const privacy = await response.text();
  expect(privacy).toMatch(/RunningCoach privacy policy/i);
  expect(privacy).toMatch(/credentials|API key|OAuth token/i);
  expect(privacy).toMatch(/delete|remove/i);
  expect(privacy).toMatch(/update checks?/i);
  expect(privacy).toContain('https://intervals.icu');
  expect(privacy).not.toMatch(/<script\b/i);

  await page.goto(`${appUrl}privacy.html`);
  await expect(page.getByRole('heading', { name: /privacy/i })).toBeVisible();
  await expect(page.locator('meta[name="referrer"]')).toHaveAttribute('content', 'no-referrer');
  await expect(page.getByRole('link', { name: 'Settings', exact: true })).toHaveAttribute(
    'href',
    'https://intervals.icu/settings',
  );
  expect(await page.locator('script, [style]').count()).toBe(0);
});

test('PWA metadata is complete and remains scoped to the exact deployment path', async ({
  page,
  request,
}) => {
  await page.goto(appUrl);
  await expect(page.locator('link[rel="manifest"]')).toHaveAttribute(
    'href',
    '/RunningCoach/manifest.webmanifest',
  );
  expect(await page.locator('meta[name="apple-mobile-web-app-capable"]').count()).toBe(0);
  expect(await page.locator('meta[name="mobile-web-app-capable"]').count()).toBe(0);

  const themes = await page.locator('meta[name="theme-color"]').evaluateAll((elements) =>
    elements.map((element) => ({
      content: element.getAttribute('content'),
      media: element.getAttribute('media'),
    })),
  );
  expect(themes).toEqual(
    expect.arrayContaining([
      { content: '#FFFFFF', media: '(prefers-color-scheme: light)' },
      { content: '#0F0F1A', media: '(prefers-color-scheme: dark)' },
    ]),
  );

  const manifestResponse = await request.get(`${appUrl}manifest.webmanifest`);
  expect(manifestResponse.status()).toBe(200);
  const manifest = (await manifestResponse.json()) as {
    background_color: string;
    display: string;
    icons: Array<{ purpose?: string; sizes: string; src: string }>;
    id: string;
    scope: string;
    start_url: string;
    theme_color: string;
  };
  expect(manifest).toMatchObject({
    background_color: '#0F0F1A',
    display: 'minimal-ui',
    id: '/RunningCoach/',
    scope: '/RunningCoach/',
    start_url: '/RunningCoach/',
    theme_color: '#0F0F1A',
  });

  const expectedIcons = [
    ['icons/icon-192.png', '192x192', 'any', 192],
    ['icons/icon-512.png', '512x512', 'any', 512],
    ['icons/icon-maskable-512.png', '512x512', 'maskable', 512],
  ] as const;
  for (const [src, sizes, purpose, dimension] of expectedIcons) {
    const icon = manifest.icons.find(
      (candidate) =>
        candidate.src === src &&
        candidate.sizes === sizes &&
        (candidate.purpose ?? undefined) === purpose,
    );
    expect(icon, `${src} missing from manifest`).toBeTruthy();
    const iconResponse = await request.get(new URL(src, appUrl).href);
    expect(iconResponse.status()).toBe(200);
    expect(iconResponse.headers()['content-type']).toBe('image/png');
    expect(pngDimensions(await iconResponse.body())).toEqual({ height: dimension, width: dimension });
  }

  const appleIcon = await request.get(`${appUrl}icons/apple-touch-icon.png`);
  expect(appleIcon.status()).toBe(200);
  expect(pngDimensions(await appleIcon.body())).toEqual({ height: 180, width: 180 });
  expect(await page.evaluate(() => navigator.serviceWorker.getRegistrations())).toEqual([]);
});

test('CSP and referrer metadata permit Wasm without permitting inline or eval', async ({ page }) => {
  const probes = await installSafetyProbes(page);
  await page.goto(appUrl);
  await expect(page.getByRole('heading', { name: 'Connect intervals.icu' })).toBeVisible();

  const csp = await page.locator('meta[http-equiv="Content-Security-Policy"]').getAttribute('content');
  expect(csp).toBeTruthy();
  const directives = new Map(
    csp!
      .split(';')
      .map((directive) => directive.trim())
      .filter(Boolean)
      .map((directive) => {
        const [name, ...values] = directive.split(/\s+/u);
        return [name!, values] as const;
      }),
  );
  expect([...directives]).toEqual(
    expect.arrayContaining([
      ['default-src', ["'none'"]],
      ['script-src', ["'self'", "'wasm-unsafe-eval'"]],
      ['connect-src', ["'self'", 'https://intervals.icu']],
      ['img-src', ["'self'"]],
      ['style-src', ["'self'"]],
      ['font-src', ["'self'"]],
      ['manifest-src', ["'self'"]],
      ['base-uri', ["'none'"]],
      ['form-action', ["'none'"]],
      ['object-src', ["'none'"]],
    ]),
  );
  expect(csp).not.toMatch(/frame-ancestors/i);
  const sources = [...directives.values()].flat();
  expect(sources).not.toContain("'unsafe-eval'");
  expect(sources).not.toContain("'unsafe-inline'");
  expect(sources).not.toContain('data:');
  expect(sources).not.toContain('*');
  expect(csp).not.toContain("'wasm-unsafe-eval' 'wasm-unsafe-eval'");
  await expect(page.locator('meta[name="referrer"]')).toHaveAttribute('content', 'no-referrer');
  expect(await probeState(page)).toMatchObject({ cspViolations: [] });
  expect(probes.pageErrors).toEqual([]);
  expect(probes.consoleErrors).toEqual([]);
});

test('cross-origin framing is refused before application startup', async ({ page }) => {
  await installSafetyProbes(page);
  const appRequests: string[] = [];
  page.on('request', (request) => {
    if (request.url().startsWith(appOrigin)) appRequests.push(request.url());
  });
  await page.goto('http://127.0.0.1:5902/frame.html');
  const frame = page.frameLocator('iframe');
  await expect(
    frame.getByText('RunningCoach does not run inside another page.', { exact: false }),
  ).toBeVisible();
  const escapeLink = frame.getByRole('link', { name: 'Open RunningCoach in its own tab' });
  await expect(escapeLink).toHaveAttribute('href', appUrl);
  await expect(escapeLink).toHaveAttribute('target', '_top');

  const appFrame = page.frames().find((candidate) => candidate.url() === appUrl);
  expect(appFrame).toBeTruthy();
  expect(await appFrame!.locator('.app').count()).toBe(0);
  expect(appRequests.some((url) => url.endsWith('.wasm'))).toBe(false);
  expect(appRequests.some((url) => url.startsWith('https://intervals.icu'))).toBe(false);
  expect(await probeStateInFrame(appFrame!)).toMatchObject({ idbOpens: 0, storageAccesses: 0 });
});

test('an externally controlling pass-through service worker is refused', async ({
  browserName,
  page,
}) => {
  test.skip(browserName === 'firefox', 'Playwright does not support this service-worker setup in Firefox');
  await installSafetyProbes(page);
  await page.goto(appUrl);
  await expect(page.getByRole('heading', { name: 'Connect intervals.icu' })).toBeVisible();

  await page.evaluate(
    async ({ scope, script }) => {
      await navigator.serviceWorker.register(script, { scope });
      await navigator.serviceWorker.ready;
    },
    { scope: '/RunningCoach/', script: syntheticWorkerPath },
  );
  await expect
    .poll(() => page.evaluate(() => Boolean(navigator.serviceWorker.controller)))
    .toBe(true);

  const wasmRequests: string[] = [];
  const intervalRequests: string[] = [];
  page.on('request', (request) => {
    if (request.url().endsWith('.wasm')) wasmRequests.push(request.url());
    if (request.url().startsWith('https://intervals.icu')) intervalRequests.push(request.url());
  });
  await page.reload();
  await expect(
    page.getByText('a service worker it does not install controls this page', { exact: false }),
  ).toBeVisible();
  await expect(page.locator('.app')).toHaveCount(0);
  expect(wasmRequests).toEqual([]);
  expect(intervalRequests).toEqual([]);
  expect(await probeState(page)).toMatchObject({ idbOpens: 0, storageAccesses: 0 });
});

test('top-level anonymous startup loads hashed Wasm successfully', async ({ page }) => {
  const probes = await installSafetyProbes(page);
  const failedResponses: string[] = [];
  const intervalRequests: string[] = [];
  const requests: string[] = [];
  const wasmResponses: Array<{ contentType: string | undefined; status: number; url: string }> = [];

  page.on('request', (request) => requests.push(request.url()));
  page.on('request', (request) => {
    if (request.url().startsWith('https://intervals.icu')) intervalRequests.push(request.url());
  });
  page.on('response', (response) => {
    if (response.status() >= 400) failedResponses.push(`${response.status()} ${response.url()}`);
    if (new URL(response.url()).pathname.endsWith('.wasm')) {
      wasmResponses.push({
        contentType: response.headers()['content-type'],
        status: response.status(),
        url: response.url(),
      });
    }
  });

  const response = await page.goto(appUrl);
  expect(response?.status()).toBe(200);
  expect(page.url()).toBe(appUrl);
  await expect(page.locator('main.connect#main')).toBeVisible();
  await expect(page.getByRole('heading', { name: 'Connect intervals.icu' })).toBeVisible();
  await expect(page.locator('.app[data-theme]')).toHaveCount(1);

  expect(wasmResponses).toHaveLength(1);
  expect(wasmResponses[0]).toMatchObject({
    contentType: 'application/wasm',
    status: 200,
  });
  expect(wasmResponses[0]!.url).toMatch(
    /\/RunningCoach\/wasm\/runningcoach_wasm_core_bg-[a-f0-9]{8,}\.wasm$/,
  );
  expect(requests.filter((url) => url.endsWith('.wasm'))).toHaveLength(1);
  expect(intervalRequests).toEqual([]);
  expect(failedResponses).toEqual([]);
  expect(await probeState(page)).toMatchObject({ cspViolations: [] });
  expect(probes.pageErrors).toEqual([]);
  expect(probes.consoleErrors).toEqual([]);
  for (const url of requests) {
    const parsed = new URL(url);
    expect(['http:', 'https:']).toContain(parsed.protocol);
    expect(parsed.origin).toBe(appOrigin);
    expect(parsed.pathname.startsWith(appPrefix)).toBe(true);
  }
});

test('unknown and off-prefix paths return exact 404s while malformed paths return 400', async () => {
  for (const path of [
    '/',
    '/RunningCoach',
    '/RunningCoach/no-such-file',
    '/RunningCoach/assets/no-such-file.js',
    '/RunningCoach/directory/',
    '/outside/RunningCoach/',
  ]) {
    const response = await rawRequest(path);
    expect(response.status, path).toBe(404);
    expect(response.body, path).toBe('Not found\n');
    expect(response.headers['content-type'], path).toBe('text/plain; charset=utf-8');
  }

  for (const path of [
    '/RunningCoach/%',
    '/RunningCoach/%ZZ',
    '/RunningCoach/%E0%A4%A',
    '/RunningCoach/%2E%2E/index.html',
    '/RunningCoach/%2Fsecret',
  ]) {
    const response = await rawRequest(path);
    expect(response.status, path).toBe(400);
    expect(response.body, path).toBe('Bad request\n');
    expect(response.headers['content-type'], path).toBe('text/plain; charset=utf-8');
  }
});

test('preview, fixture, fake, test, and stub query modes do not alter the candidate', async () => {
  const baseline = await rawRequest('/RunningCoach/');
  expect(baseline.status).toBe(200);
  for (const mode of ['preview', 'fixture', 'fake', 'test', 'stub', 'demo']) {
    const response = await rawRequest(`/RunningCoach/?${mode}=1`);
    expect(response.status, mode).toBe(200);
    expect(response.body, mode).toBe(baseline.body);
  }

  for (const path of [
    '/RunningCoach/preview.html',
    '/RunningCoach/test.html',
    '/RunningCoach/fixture.json',
    '/RunningCoach/fake-api',
    '/RunningCoach/stub',
  ]) {
    const response = await rawRequest(path);
    expect(response.status, path).toBe(404);
    expect(response.body, path).toBe('Not found\n');
  }
});

async function probeStateInFrame(frame: Awaited<ReturnType<Page['frame']>>) {
  return frame!.evaluate(() => {
    const state = (
      window as Window & {
        __releaseGateProbes: {
          cspViolations: string[];
          idbOpens: number;
          storageAccesses: number;
        };
      }
    ).__releaseGateProbes;
    return { ...state };
  });
}
