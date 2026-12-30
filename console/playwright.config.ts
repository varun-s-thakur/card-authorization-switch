import { defineConfig, devices } from "@playwright/test";

// The browser test of the whole system (docs/design.md section 45). It does not start the stack: run
// `docker compose up -d --wait` first. The console is served by `admin`, as a user gets it.
export default defineConfig({
  testDir: "e2e",
  // The steps change one stack, so nothing runs beside them.
  workers: 1,
  // A test that passes only on a second try has not passed.
  retries: 0,
  // An idle issuer is down after 15 to 25 s, and its advice goes out some time after it is up again.
  timeout: 6 * 60_000,
  expect: { timeout: 30_000 },
  reporter: "list",
  use: { baseURL: "http://127.0.0.1:8080", trace: "retain-on-failure" },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
