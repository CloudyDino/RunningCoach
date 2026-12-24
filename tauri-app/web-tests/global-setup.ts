import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:net";
import { randomUUID } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const ROOT = fileURLToPath(new URL("../", import.meta.url));

async function freePort(): Promise<number> {
  const server = createServer();
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const address = server.address();
  if (!address || typeof address === "string") throw new Error("Could not reserve a test port.");
  const port = address.port;
  await new Promise<void>((resolve, reject) => server.close(error => error ? reject(error) : resolve()));
  return port;
}

async function run(command: string, args: string[], env = process.env): Promise<void> {
  const child = spawn(command, args, { cwd: ROOT, env, stdio: ["ignore", "pipe", "pipe"] });
  let output = "";
  child.stdout.on("data", data => { output += data; });
  child.stderr.on("data", data => { output += data; });
  const [code] = await once(child, "exit");
  if (code !== 0) throw new Error(`${command} ${args.join(" ")} failed\n${output}`);
}

async function readyLine(child: ChildProcessWithoutNullStreams): Promise<{
  upstreamUrl: string;
  controlUrl: string;
}> {
  let text = "";
  return await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error("Loopback upstream did not start.")), 30_000);
    child.stderr.on("data", data => { text += data; });
    child.stdout.on("data", data => {
      text += data;
      const line = text.split(/\r?\n/).find(candidate => candidate.trim().startsWith("{"));
      if (!line) return;
      clearTimeout(timeout);
      try { resolve(JSON.parse(line)); }
      catch { reject(new Error("Loopback upstream emitted invalid readiness.")); }
    });
    child.once("exit", code => {
      clearTimeout(timeout);
      reject(new Error(`Loopback upstream exited before readiness (${code}).\n${text}`));
    });
  });
}

async function waitFor(url: string, child: ChildProcessWithoutNullStreams): Promise<void> {
  const deadline = Date.now() + 30_000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null) throw new Error(`Wasm preview exited (${child.exitCode}).`);
    try {
      if ((await fetch(url)).ok) return;
    } catch {
      // Still starting.
    }
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  throw new Error("Wasm preview did not become ready.");
}

async function stop(child: ChildProcessWithoutNullStreams): Promise<void> {
  if (child.exitCode !== null) return;
  child.stdin.end();
  await Promise.race([
    once(child, "exit"),
    new Promise<void>(resolve => setTimeout(() => {
      if (child.exitCode === null) child.kill("SIGTERM");
      resolve();
    }, 2_000)),
  ]);
}

export default async function globalSetup() {
  const runner = spawn(
    "cargo",
    ["run", "--quiet", "-p", "runningcoach-test-upstream", "--bin", "runningcoach-loopback-runner"],
    { cwd: ROOT, stdio: ["pipe", "pipe", "pipe"] },
  );
  const ready = await readyLine(runner);
  const port = Number(process.env.RC_WASM_TEST_PORT ?? await freePort());
  await run("npm", ["run", "wasm:test", "-w", "runningcoach-web"], {
    ...process.env,
    RUNNINGCOACH_TEST_UPSTREAM_URL: ready.upstreamUrl,
  });
  await run("npm", ["run", "build:wasm-test", "-w", "runningcoach-web"]);
  const preview = spawn(
    "npm",
    [
      "run", "preview:wasm-test", "-w", "runningcoach-web", "--",
      "--host", "127.0.0.1", "--port", String(port), "--strictPort",
    ],
    { cwd: ROOT, stdio: ["pipe", "pipe", "pipe"] },
  );
  const appUrl = `http://127.0.0.1:${port}/RunningCoach/`;
  await waitFor(appUrl, preview);

  process.env.RC_WASM_TEST_APP_URL = appUrl;
  process.env.RC_WASM_TEST_UPSTREAM_URL = ready.upstreamUrl;
  process.env.RC_WASM_TEST_CONTROL_URL = ready.controlUrl;
  process.env.RC_WASM_TEST_LOCK_DIR = join(tmpdir(), `runningcoach-wasm-test-${randomUUID()}`);

  return async () => {
    await stop(preview);
    await stop(runner);
  };
}
