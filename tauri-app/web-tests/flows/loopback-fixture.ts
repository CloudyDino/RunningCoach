import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:net";
import { fileURLToPath } from "node:url";
import { test as base, expect } from "./guard";

const ROOT = fileURLToPath(new URL("../../", import.meta.url));

export interface LoopbackControl {
  appUrl: string;
  profileRequests(): Promise<number>;
  requestCount(): Promise<number>;
  fault(target: "profile" | "all"): Promise<void>;
  clearFaults(): Promise<void>;
}

interface Ready {
  upstreamUrl: string;
  controlUrl: string;
}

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

async function npm(args: string[], env: NodeJS.ProcessEnv = process.env): Promise<void> {
  const child = spawn("npm", args, { cwd: ROOT, env, stdio: ["ignore", "pipe", "pipe"] });
  let output = "";
  child.stdout.on("data", data => { output += data; });
  child.stderr.on("data", data => { output += data; });
  const [code] = await once(child, "exit");
  if (code !== 0) throw new Error(`Command failed: npm ${args.join(" ")}\n${output}`);
}

async function readyLine(child: ChildProcessWithoutNullStreams): Promise<Ready> {
  let text = "";
  return await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error("Loopback upstream did not start.")), 30_000);
    child.stderr.on("data", data => { text += data; });
    child.stdout.on("data", data => {
      text += data;
      const line = text.split(/\r?\n/).find(candidate => candidate.trim().startsWith("{"));
      if (!line) return;
      try {
        clearTimeout(timeout);
        resolve(JSON.parse(line) as Ready);
      } catch {
        clearTimeout(timeout);
        reject(new Error("Loopback upstream emitted invalid readiness."));
      }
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
    if (child.exitCode !== null) throw new Error(`Wasm-test preview exited (${child.exitCode}).`);
    try {
      const response = await fetch(url);
      if (response.ok) return;
    } catch {
      // The server is still starting.
    }
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  throw new Error("Wasm-test preview did not become ready.");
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

async function controlRequest(url: string, init?: RequestInit): Promise<Response> {
  let lastError: unknown;
  let lastResponse: Response | undefined;
  for (let attempt = 0; attempt < 5; attempt++) {
    try {
      lastResponse = await fetch(url, init);
      if (lastResponse.ok) return lastResponse;
    } catch (error) {
      lastError = error;
    }
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  if (lastError && !lastResponse) throw lastError;
  throw new Error(`Loopback control returned ${lastResponse?.status}: ${await lastResponse?.text()}`);
}

export const test = base.extend<{ loopback: LoopbackControl }>({
  loopback: [async ({}, use) => {
    const runner = spawn(
      "cargo",
      ["run", "--quiet", "-p", "runningcoach-test-upstream", "--bin", "runningcoach-loopback-runner"],
      { cwd: ROOT, stdio: ["pipe", "pipe", "pipe"] },
    );
    const ready = await readyLine(runner);
    const port = Number(process.env.RC_WASM_TEST_PORT ?? await freePort());
    await npm(
      ["run", "wasm:test", "-w", "runningcoach-web"],
      { ...process.env, RUNNINGCOACH_TEST_UPSTREAM_URL: ready.upstreamUrl },
    );
    await npm(["run", "build:wasm-test", "-w", "runningcoach-web"]);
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

    const status = async () => {
      const response = await controlRequest(`${ready.controlUrl}/status`);
      return await response.json() as { requestCount: number; profileRequests: number };
    };
    await use({
      appUrl,
      profileRequests: async () => (await status()).profileRequests,
      requestCount: async () => (await status()).requestCount,
      fault: async target => {
        const response = await controlRequest(`${ready.controlUrl}/fault/${target}`, { method: "POST" });
        expect(response.ok, `synthetic ${target} fault is installed`).toBe(true);
      },
      clearFaults: async () => {
        const response = await controlRequest(`${ready.controlUrl}/fault/clear`, { method: "POST" });
        expect(response.ok, "synthetic faults are cleared").toBe(true);
      },
    });

    await stop(preview);
    await stop(runner);
  }, { scope: "worker" }],
});

export { expect };
