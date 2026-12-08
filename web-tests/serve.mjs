// A dependency-free static server that serves a built distribution only under the GitHub Pages project subpath, as
// https://cloudydino.github.io/RunningCoach/ will. Anything outside the subpath is a 404, so a resource requested by
// an absolute path fails here as it would on Pages.
//
//   node serve.mjs <dir> <port> [--csp-from <html> [--hash-inline]]
//
// --csp-from also sends the Content-Security-Policy of that HTML file's meta tag as a header, so a page without the
// meta tag (the development preview) runs under the production policy. --hash-inline adds the hashes of the served
// page's own inline <script> and <style> blocks, which only the preview has.
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { readFileSync, realpathSync, statSync } from "node:fs";
import { extname, join, normalize, resolve, sep } from "node:path";
import { fileURLToPath } from "node:url";

export const BASE_PATH = "/RunningCoach/";

const TYPES = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".mjs": "text/javascript; charset=utf-8",
    ".wasm": "application/wasm",
    ".json": "application/json",
    ".webmanifest": "application/manifest+json",
    ".css": "text/css; charset=utf-8",
    ".png": "image/png",
    ".svg": "image/svg+xml",
    ".ttf": "font/ttf",
    ".txt": "text/plain; charset=utf-8",
    ".map": "application/json",
};

/** The policy in [html]'s Content-Security-Policy meta tag. */
export function metaPolicy(html) {
    const match = html.match(/<meta\s+http-equiv="Content-Security-Policy"\s+content="([^"]+)"/i);
    if (!match) throw new Error("No Content-Security-Policy meta tag");
    return match[1];
}

/** Adds the hashes of [html]'s inline script and style blocks to the matching directives of [policy]. */
export function withInlineHashes(policy, html) {
    const hashes = (tag) =>
        [...html.matchAll(new RegExp(`<${tag}(?![^>]*\\ssrc=)[^>]*>([\\s\\S]*?)</${tag}>`, "gi"))].map(
            (m) => `'sha256-${createHash("sha256").update(m[1]).digest("base64")}'`,
        );
    const extra = { "script-src": hashes("script"), "style-src": hashes("style") };
    return policy
        .split(";")
        .map((d) => d.trim())
        .map((d) => {
            const name = d.split(/\s+/)[0];
            return extra[name]?.length ? `${d} ${extra[name].join(" ")}` : d;
        })
        .join("; ");
}

/** Ends [res] with a fixed plain-text body; the request path is never echoed back. */
function plain(res, status, text) {
    res.writeHead(status, { "Content-Type": "text/plain; charset=utf-8", "X-Content-Type-Options": "nosniff" }).end(text);
}

export function serve({ root, port, policy, hashInline = false }) {
    const base = resolve(root);
    const server = createServer((req, res) => {
        let path;
        try {
            path = decodeURIComponent(new URL(req.url, "http://localhost").pathname);
        } catch {
            plain(res, 400, "Bad request");
            return;
        }
        if (!path.startsWith(BASE_PATH)) {
            plain(res, 404, "Not found");
            return;
        }
        let file = normalize(join(base, path.slice(BASE_PATH.length)));
        if (file !== base && !file.startsWith(base + sep)) {
            plain(res, 403, "Forbidden");
            return;
        }
        try {
            if (statSync(file).isDirectory()) file = join(file, "index.html");
            const body = readFileSync(file);
            const headers = { "Content-Type": TYPES[extname(file)] ?? "application/octet-stream", "Cache-Control": "no-store" };
            if (policy && extname(file) === ".html") {
                headers["Content-Security-Policy"] = hashInline ? withInlineHashes(policy, body.toString("utf8")) : policy;
            }
            res.writeHead(200, headers).end(body);
        } catch {
            plain(res, 404, "Not found");
        }
    });
    return new Promise((done) => server.listen(port, "127.0.0.1", () => done(server)));
}

if (process.argv[1] && fileURLToPath(import.meta.url) === realpathSync(process.argv[1])) {
    const [root, port, ...rest] = process.argv.slice(2);
    if (!root || !port) {
        console.error("usage: node serve.mjs <dir> <port> [--csp-from <html> [--hash-inline]]");
        process.exit(2);
    }
    const from = rest.indexOf("--csp-from");
    const policy = from >= 0 ? metaPolicy(readFileSync(rest[from + 1], "utf8")) : undefined;
    await serve({ root, port: Number(port), policy, hashInline: rest.includes("--hash-inline") });
    console.log(`Serving ${root} at http://127.0.0.1:${port}${BASE_PATH}${policy ? ` with CSP: ${policy}` : ""}`);
}
