import { defineConfig, devices } from "@playwright/test";

const PORT = Number(process.env.E2E_PORT ?? "4792");

// Run with `npm run e2e` (builds dist-e2e/ first). Output: test-results/ and playwright-report/ (gitignored).
export default defineConfig({
  testDir: "e2e",
  testMatch: "**/*.spec.ts",
  outputDir: "test-results",
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  reporter: [["list"], ["html", { outputFolder: "playwright-report", open: "never" }]],
  use: { baseURL: `http://localhost:${PORT}`, trace: "retain-on-failure" },
  projects: [
    { name: "phone-360", testMatch: ["shell.spec.ts", "progress.spec.ts", "signin.spec.ts", "history.spec.ts", "stats.spec.ts", "app-reads.spec.ts"], use: { ...devices["Desktop Chrome"], viewport: { width: 360, height: 800 } } },
    { name: "desktop-1280", testMatch: ["shell.spec.ts", "progress.spec.ts", "signin.spec.ts", "history.spec.ts", "stats.spec.ts", "app-reads.spec.ts"], use: { ...devices["Desktop Chrome"], viewport: { width: 1280, height: 800 } } },
    { name: "harness", testMatch: "harness.spec.ts", use: { ...devices["Desktop Chrome"], viewport: { width: 1280, height: 800 } } },
    { name: "api-client", testMatch: "api-client.spec.ts", use: { ...devices["Desktop Chrome"], viewport: { width: 1280, height: 800 } } },
  ],
  webServer: {
    command: "node --import ./e2e/ts-hooks.mjs e2e/serve-dist.ts",
    url: `http://localhost:${PORT}/`,
    env: { E2E_PORT: String(PORT) },
    reuseExistingServer: false,
    stdout: "pipe",
  },
});
