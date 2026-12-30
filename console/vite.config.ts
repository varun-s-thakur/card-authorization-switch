import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react()],
  // The API is the program `admin` (docs/design.md section 46); in production it also serves these files.
  server: { port: 5173, strictPort: true, proxy: { "/api": "http://127.0.0.1:8080" } },
  test: {
    // Not e2e/: those are Playwright's, against the running system.
    include: ["src/**/*.test.{ts,tsx}"],
    environment: "jsdom",
    environmentOptions: { jsdom: { url: "http://localhost/" } },
    setupFiles: ["src/test/setup.ts"],
    // Times are shown in UTC. A zone that is not UTC makes a test fail if one is shown in the browser's zone.
    env: { TZ: "America/New_York" },
  },
});
