// Shared test fixture: any CSP violation, page error, console error or off-origin request fails the test.
import { test as base, expect } from "@playwright/test";

export interface Guard {
  /** Let a console error matching this through (e.g. Chrome's log line for an expected 401). */
  allowConsoleError(pattern: RegExp): void;
}

export const test = base.extend<{ guard: Guard }>({
  guard: [
    async ({ page, baseURL }, use) => {
      const problems: string[] = [];
      const allowed: RegExp[] = [];
      const origin = new URL(baseURL!).origin;

      await page.exposeBinding("__e2eCspViolation", (_src, v: string) => problems.push(`CSP violation: ${v}`));
      await page.addInitScript(() => {
        document.addEventListener("securitypolicyviolation", (e) => {
          const report = (window as unknown as { __e2eCspViolation(v: string): void }).__e2eCspViolation;
          report(`${e.violatedDirective} blocked ${e.blockedURI || "inline"}`);
        });
      });
      page.on("console", (m) => {
        if (m.type() === "error" && !allowed.some((re) => re.test(m.text()))) problems.push(`console error: ${m.text()}`);
      });
      page.on("pageerror", (e) => problems.push(`page error: ${e.message}`));
      // Nothing may leave localhost (no real Google, no fonts, no analytics).
      await page.route("**/*", (route) => {
        const url = route.request().url();
        if (url.startsWith(origin + "/") || url.startsWith("data:")) return route.continue();
        problems.push(`off-origin request: ${url}`);
        return route.abort("blockedbyclient");
      });

      await use({ allowConsoleError: (re) => allowed.push(re) });
      expect(problems, "page problems").toEqual([]);
    },
    { auto: true },
  ],
});

export { expect };
