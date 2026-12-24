import { defineConfig, devices } from "@playwright/test";

// Ports are configurable because the defaults are often taken by another preview.
const webPort = Number(process.env.RC_WEB_PORT ?? 4173);
const desktopPort = Number(process.env.RC_DESKTOP_PORT ?? 4174);
export const WEB_URL = `http://127.0.0.1:${webPort}/RunningCoach/`;
export const DESKTOP_URL = `http://127.0.0.1:${desktopPort}/`;

export default defineConfig({
  testDir: "./flows",
  globalSetup: "../web-tests/global-setup.ts",
  reporter: "line",
  workers: 4,
  use: {
    baseURL: WEB_URL,
    colorScheme: "dark",
    trace: "retain-on-failure",
  },
  projects: [
    { name: "chromium", use: { ...devices["Desktop Chrome"] } },
    { name: "firefox", use: { ...devices["Desktop Firefox"] } },
    { name: "webkit", use: { ...devices["Desktop Safari"] } },
    { name: "iphone", use: { ...devices["iPhone 13"] } },
    {
      name: "phone",
      grep: /phone agenda/,
      use: {
        ...devices["Desktop Chrome"],
        viewport: { width: 390, height: 844 },
        hasTouch: true,
      },
    },
  ],
  webServer: [
    { command: `npm run build:fixtures -w runningcoach-web && npm run preview:fixtures -w runningcoach-web -- --host 127.0.0.1 --port ${webPort} --strictPort`,
      url: WEB_URL, reuseExistingServer: !process.env.CI },
    { command: `npm run build:fixtures -w runningcoach-desktop && npm run preview:fixtures -w runningcoach-desktop -- --host 127.0.0.1 --port ${desktopPort} --strictPort`,
      url: DESKTOP_URL, reuseExistingServer: !process.env.CI },
  ],
});
