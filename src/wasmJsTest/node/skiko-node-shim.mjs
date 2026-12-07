// Preloaded into the wasmJs Node test run (NODE_OPTIONS --import). commonMain uses Compose, so the test binary links
// Skiko, whose loader is built for browsers only: it needs a `window` and reads its .wasm, a file: URL under Node,
// with XMLHttpRequest. This supplies just those; no test draws anything.
import { readFile } from "node:fs/promises";

globalThis.window ??= globalThis;

/** An XMLHttpRequest that can only GET a local file: URL as an ArrayBuffer, which is all Skiko's loader asks. */
class FileUrlRequest {
    open(method, url) {
        this.url = url;
    }

    send() {
        readFile(new URL(this.url)).then(
            (bytes) => {
                this.status = 200;
                this.response = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
                this.onload?.();
            },
            (error) => this.onerror?.(error),
        );
    }
}

globalThis.XMLHttpRequest ??= FileUrlRequest;
