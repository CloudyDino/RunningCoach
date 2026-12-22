import { expect, test as base } from "@playwright/test";

/** Every test fails on a CSP violation or an uncaught page error, as Kotlin web-tests' expectClean does. */
export const test = base.extend<{ guard: void }>({
  guard: [async ({ page }, use) => {
    const problems: string[] = [];
    await page.exposeFunction("__reportViolation", (v: string) => problems.push(v));
    await page.addInitScript(() => document.addEventListener("securitypolicyviolation", e =>
      (window as unknown as { __reportViolation: (v: string) => void }).__reportViolation(
        `CSP ${e.effectiveDirective} blocked ${e.blockedURI || "inline"} (${e.sourceFile}:${e.lineNumber})`)));
    page.on("pageerror", e => problems.push(`page error: ${e.message}`));
    await use();
    expect(problems, "CSP violations and page errors").toEqual([]);
  }, { auto: true }],
});

export { expect };
