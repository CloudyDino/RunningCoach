import { createHash } from "node:crypto";
import { readFile, rename, rm, unlink, writeFile } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const DIST = fileURLToPath(new URL("../dist/", import.meta.url));
const WASM_DIR = join(DIST, "wasm");

function digest(contents) {
  return createHash("sha256").update(contents).digest("hex").slice(0, 12);
}

function replaceOnce(contents, before, after, label) {
  const first = contents.indexOf(before);
  if (first < 0 || contents.indexOf(before, first + before.length) >= 0) {
    throw new Error(`Expected exactly one ${label} reference`);
  }
  return contents.slice(0, first) + after + contents.slice(first + before.length);
}

const wasmName = "runningcoach_wasm_core_bg.wasm";
const wasm = await readFile(join(WASM_DIR, wasmName));
const hashedWasmName = `runningcoach_wasm_core_bg-${digest(wasm)}.wasm`;
await rename(join(WASM_DIR, wasmName), join(WASM_DIR, hashedWasmName));

const glueName = "runningcoach_wasm_core.js";
const gluePath = join(WASM_DIR, glueName);
let glue = await readFile(gluePath, "utf8");
glue = replaceOnce(glue, wasmName, hashedWasmName, "Wasm binary");
const hashedGlueName = `runningcoach_wasm_core-${digest(glue)}.js`;
await writeFile(join(WASM_DIR, hashedGlueName), glue);
await unlink(gluePath);
await Promise.all([
  ".gitignore",
  "package.json",
  "runningcoach_wasm_core.d.ts",
  "runningcoach_wasm_core_bg.wasm.d.ts",
].map(path => rm(join(WASM_DIR, path), { force: true })));

const indexPath = join(DIST, "index.html");
let index = await readFile(indexPath, "utf8");
const mainReference = index.match(/(?:src|href)="\/RunningCoach\/assets\/(index-[A-Za-z0-9_-]+\.js)"/)?.[1];
if (!mainReference) throw new Error("Production index has no hashed JavaScript entrypoint");
const assets = join(DIST, "assets");
const mainPath = join(assets, mainReference);
let main = await readFile(mainPath, "utf8");
main = replaceOnce(main, `wasm/${glueName}`, `wasm/${hashedGlueName}`, "Wasm glue");
const hashedMainName = `index-${digest(main)}.js`;
await writeFile(join(assets, hashedMainName), main);
await unlink(mainPath);
index = replaceOnce(index, mainReference, hashedMainName, "main JavaScript");
await writeFile(indexPath, index);

console.log(`Content-hashed ${basename(dirname(mainPath))}/${hashedMainName}, ${hashedGlueName}, and ${hashedWasmName}.`);
