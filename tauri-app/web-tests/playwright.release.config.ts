import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: '.',
  testMatch: ['release/release-gate.spec.ts'],
  outputDir: 'test-results-release',
  fullyParallel: true,
  forbidOnly: true,
  retries: 0,
  reporter: 'list',
  workers: 4,
  use: {
    baseURL: 'http://127.0.0.1:5901/RunningCoach/',
    headless: true,
    screenshot: 'only-on-failure',
    serviceWorkers: 'allow',
    trace: 'retain-on-failure',
  },
  projects: [
    { name: 'chromium', use: { browserName: 'chromium' } },
    { name: 'firefox', use: { browserName: 'firefox' } },
    { name: 'webkit', use: { browserName: 'webkit' } },
  ],
  webServer: [
    {
      command: 'node ./release-server.mjs web',
      url: 'http://127.0.0.1:5901/RunningCoach/',
      reuseExistingServer: false,
      timeout: 15_000,
    },
    {
      command: 'node ./release-server.mjs frame',
      url: 'http://127.0.0.1:5902/frame.html',
      reuseExistingServer: false,
      timeout: 15_000,
    },
  ],
});
