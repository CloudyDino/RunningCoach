import { defineConfig, devices } from "@playwright/test";

export default defineConfig({
  testDir: "./flows",
  reporter: "line",
  workers: 4,
  use: {
    baseURL: "http://127.0.0.1:4173/RunningCoach/",
    colorScheme: "dark",
    trace: "retain-on-failure",
  },
  projects: [
    { name: "chromium", use: { ...devices["Desktop Chrome"] } },
    { name: "firefox", use: { ...devices["Desktop Firefox"] } },
    { name: "webkit", use: { ...devices["Desktop Safari"] } },
    { name: "phone", use: { ...devices["iPhone 13"] } },
  ],
  webServer: [
    { command: "npm run preview -w runningcoach-web -- --host 127.0.0.1 --port 4173 --strictPort",
      url: "http://127.0.0.1:4173/RunningCoach/", reuseExistingServer: !process.env.CI },
    { command: "npm run preview -w runningcoach-desktop -- --host 127.0.0.1 --port 4174 --strictPort",
      url: "http://127.0.0.1:4174/", reuseExistingServer: !process.env.CI },
  ],
});
