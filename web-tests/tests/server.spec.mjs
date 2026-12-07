// The local server's own error handling: it must survive malformed URLs and never reflect the request path.
import { expect, test } from "@playwright/test";
import { PRODUCTION_URL } from "./support.mjs";

test.skip(({ browserName }) => browserName !== "chromium", "browser-independent");

test("answers malformed escapes with 400 and stays up", async ({ request }) => {
    expect((await request.get(`${PRODUCTION_URL}%E0`)).status()).toBe(400);
    expect((await request.get(PRODUCTION_URL)).status()).toBe(200);
});

test("answers unknown paths with a fixed plain-text 404", async ({ request }) => {
    for (const path of ["/%3Cscript%3Ealert(1)%3C/script%3E", `${new URL(PRODUCTION_URL).pathname}%3Cb%3Emissing`]) {
        const response = await request.get(new URL(path, PRODUCTION_URL).href);
        expect(response.status(), path).toBe(404);
        expect(response.headers()["content-type"]).toBe("text/plain; charset=utf-8");
        expect(response.headers()["x-content-type-options"]).toBe("nosniff");
        expect(await response.text()).toBe("Not found");
    }
});
