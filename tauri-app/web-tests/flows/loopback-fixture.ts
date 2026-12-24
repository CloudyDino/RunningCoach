import { mkdir, rmdir } from "node:fs/promises";
import { test as base, expect } from "./guard";

export interface LoopbackControl {
  appUrl: string;
  upstreamUrl: string;
  profileRequests(): Promise<number>;
  tokenRequests(): Promise<number>;
  requestCount(): Promise<number>;
  fault(target: "profile" | "all" | "oauth-scope" | "revoke"): Promise<void>;
  clearFaults(): Promise<void>;
}

async function acquire(lockDirectory: string): Promise<void> {
  while (true) {
    try {
      await mkdir(lockDirectory);
      return;
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error;
    }
    await new Promise(resolve => setTimeout(resolve, 20));
  }
}

async function controlRequest(controlUrl: string, path: string, init?: RequestInit) {
  let failure: unknown;
  let response: Response | undefined;
  for (let attempt = 0; attempt < 5; attempt++) {
    try {
      response = await fetch(`${controlUrl}${path}`, init);
      if (response.ok) return response;
    } catch (error) {
      failure = error;
    }
    await new Promise(resolve => setTimeout(resolve, 20));
  }
  if (failure && !response) throw failure;
  throw new Error(`Loopback control ${path} returned ${response?.status}: ${await response?.text()}`);
}

export const test = base.extend<{ loopback: LoopbackControl }>({
  loopback: async ({}, use) => {
    const appUrl = process.env.RC_WASM_TEST_APP_URL;
    const controlUrl = process.env.RC_WASM_TEST_CONTROL_URL;
    const upstreamUrl = process.env.RC_WASM_TEST_UPSTREAM_URL;
    const lockDirectory = process.env.RC_WASM_TEST_LOCK_DIR;
    if (!appUrl || !controlUrl || !upstreamUrl || !lockDirectory) {
      throw new Error("The global Wasm-test setup did not provide its preview and control endpoints.");
    }
    await acquire(lockDirectory);
    try {
      await controlRequest(controlUrl, "/reset", { method: "POST" });
      const status = async () => await controlRequest(controlUrl, "/status").then(
        response => response.json() as Promise<{
          requestCount: number;
          profileRequests: number;
          tokenRequests: number;
        }>,
      );
      await use({
        appUrl,
        upstreamUrl,
        profileRequests: async () => (await status()).profileRequests,
        tokenRequests: async () => (await status()).tokenRequests,
        requestCount: async () => (await status()).requestCount,
        fault: async target => {
          await controlRequest(controlUrl, `/fault/${target}`, { method: "POST" });
        },
        clearFaults: async () => {
          await controlRequest(controlUrl, "/fault/clear", { method: "POST" });
        },
      });
    } finally {
      await rmdir(lockDirectory);
    }
  },
});

export { expect };
