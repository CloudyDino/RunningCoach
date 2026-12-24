import { createReadStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import { createServer } from 'node:http';
import { dirname, extname, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

const mode = process.argv[2];
const host = '127.0.0.1';
const webPort = 5901;
const framePort = 5902;
const testsDirectory = dirname(fileURLToPath(import.meta.url));
const distDirectory = resolve(testsDirectory, '../apps/web/dist');
const appPrefix = '/RunningCoach/';
const workerPath = '/__release_gate__/pass-through-worker.js';

const mimeTypes = new Map([
  ['.css', 'text/css; charset=utf-8'],
  ['.html', 'text/html; charset=utf-8'],
  ['.js', 'text/javascript; charset=utf-8'],
  ['.json', 'application/json; charset=utf-8'],
  ['.png', 'image/png'],
  ['.svg', 'image/svg+xml'],
  ['.wasm', 'application/wasm'],
  ['.webmanifest', 'application/manifest+json'],
  ['.woff2', 'font/woff2'],
]);

function send(request, response, status, body, headers = {}) {
  response.writeHead(status, {
    'content-length': String(Buffer.byteLength(body)),
    'content-type': 'text/plain; charset=utf-8',
    'x-content-type-options': 'nosniff',
    ...headers,
  });
  response.end(request.method === 'HEAD' ? undefined : body);
}

function parsePath(request) {
  const target = request.url ?? '/';
  const queryStart = target.indexOf('?');
  const rawPath = queryStart === -1 ? target : target.slice(0, queryStart);

  try {
    return { decodedPath: decodeURIComponent(rawPath), rawPath };
  } catch {
    return null;
  }
}

async function serveFile(request, response, relativePath) {
  const filePath = resolve(distDirectory, relativePath);
  if (!filePath.startsWith(`${distDirectory}${sep}`)) {
    send(request, response, 400, 'Bad request\n');
    return;
  }

  let file;
  try {
    file = await stat(filePath);
  } catch {
    send(request, response, 404, 'Not found\n');
    return;
  }

  if (!file.isFile()) {
    send(request, response, 404, 'Not found\n');
    return;
  }

  const extension = extname(filePath).toLowerCase();
  const headers = {
    'cache-control': 'no-store',
    'content-length': String(file.size),
    'content-type': mimeTypes.get(extension) ?? 'application/octet-stream',
    'x-content-type-options': 'nosniff',
  };
  response.writeHead(200, headers);
  if (request.method === 'HEAD') {
    response.end();
    return;
  }
  createReadStream(filePath).pipe(response);
}

async function handleWebRequest(request, response) {
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    send(request, response, 405, 'Method not allowed\n', { allow: 'GET, HEAD' });
    return;
  }

  const parsed = parsePath(request);
  if (!parsed) {
    send(request, response, 400, 'Bad request\n');
    return;
  }

  const { decodedPath, rawPath } = parsed;
  if (
    decodedPath.includes('\\') ||
    decodedPath.includes('\0') ||
    /[\u0000-\u001f\u007f]/u.test(decodedPath) ||
    decodedPath.split('/').some((part) => part === '.' || part === '..') ||
    /%(?:2f|5c)/iu.test(rawPath)
  ) {
    send(request, response, 400, 'Bad request\n');
    return;
  }

  if (decodedPath === workerPath) {
    send(
      request,
      response,
      200,
      [
        "self.addEventListener('install', () => self.skipWaiting());",
        "self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));",
        '',
      ].join('\n'),
      {
        'cache-control': 'no-store',
        'content-type': 'text/javascript; charset=utf-8',
        'service-worker-allowed': '/',
      },
    );
    return;
  }

  if (!decodedPath.startsWith(appPrefix)) {
    send(request, response, 404, 'Not found\n');
    return;
  }

  const relativePath = decodedPath.slice(appPrefix.length) || 'index.html';
  if (relativePath.startsWith('/') || relativePath.endsWith('/')) {
    send(request, response, 404, 'Not found\n');
    return;
  }
  await serveFile(request, response, relativePath);
}

function handleFrameRequest(request, response) {
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    send(request, response, 405, 'Method not allowed\n', { allow: 'GET, HEAD' });
    return;
  }

  const parsed = parsePath(request);
  if (!parsed) {
    send(request, response, 400, 'Bad request\n');
    return;
  }
  if (parsed.decodedPath !== '/' && parsed.decodedPath !== '/frame.html') {
    send(request, response, 404, 'Not found\n');
    return;
  }

  const body = `<!doctype html>
<html lang="en">
  <head>
    <meta charset="utf-8">
    <meta name="referrer" content="no-referrer">
    <title>RunningCoach framing probe</title>
  </head>
  <body>
    <iframe title="RunningCoach release candidate" src="http://127.0.0.1:${webPort}${appPrefix}"></iframe>
  </body>
</html>
`;
  response.writeHead(200, {
    'cache-control': 'no-store',
    'content-length': String(Buffer.byteLength(body)),
    'content-type': 'text/html; charset=utf-8',
    'x-content-type-options': 'nosniff',
  });
  response.end(request.method === 'HEAD' ? undefined : body);
}

const modeIsWeb = mode === 'web';
const modeIsFrame = mode === 'frame';
if (!modeIsWeb && !modeIsFrame) {
  console.error('Usage: node release-server.mjs <web|frame>');
  process.exitCode = 2;
} else {
  const port = modeIsWeb ? webPort : framePort;
  const server = createServer(modeIsWeb ? handleWebRequest : handleFrameRequest);
  server.on('error', (error) => {
    console.error(error);
    process.exitCode = 1;
  });
  server.listen(port, host, () => {
    console.log(`RunningCoach release ${mode} server: http://${host}:${port}`);
  });
}
