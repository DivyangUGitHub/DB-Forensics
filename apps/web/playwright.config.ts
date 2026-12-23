import { defineConfig, devices } from '@playwright/test';

// End-to-end tests run against a running stack (docker compose up -d), never against mocks: E2E_BASE_URL points at the web app.
// One worker, because sign-ins share the API's per-IP limit on /auth (30 a minute by default).
export default defineConfig({
  testDir: './e2e',
  fullyParallel: false,
  workers: 1,
  forbidOnly: !!process.env.CI,
  retries: 0,
  timeout: 60_000,
  expect: { timeout: 10_000 },
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : 'list',
  use: {
    baseURL: process.env.E2E_BASE_URL ?? 'http://127.0.0.1:3000',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
  },
  projects: [
    { name: 'desktop', use: { ...devices['Desktop Chrome'] }, testIgnore: /mobile\.spec/ },
    // The narrowest width the dashboard supports (WCAG 2.2 reflow: 320 CSS px).
    { name: 'mobile-320', use: { ...devices['Desktop Chrome'], viewport: { width: 320, height: 640 }, hasTouch: true }, testMatch: /mobile\.spec/ },
  ],
});
