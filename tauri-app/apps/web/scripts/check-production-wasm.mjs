import { readFile, readdir } from "node:fs/promises";
import { join } from "node:path";

const root = new URL("../dist/", import.meta.url);
const forbidden = [
  Buffer.from("browser_configure_test"),
  Buffer.from("RUNNINGCOACH_TEST_UPSTREAM_URL"),
  Buffer.from("http://127.0.0.1:"),
];

async function files(directory) {
  const entries = await readdir(directory, { withFileTypes: true });
  const nested = await Promise.all(entries.map(entry => {
    const path = join(directory, entry.name);
    return entry.isDirectory() ? files(path) : [path];
  }));
  return nested.flat();
}

for (const path of await files(root.pathname)) {
  const contents = await readFile(path);
  for (const marker of forbidden) {
    if (contents.includes(marker)) {
      throw new Error(`Production web output contains test-only Wasm marker: ${marker}`);
    }
  }
}
