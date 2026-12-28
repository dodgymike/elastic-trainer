// Shared test fixture: any CSP violation, page error, console error or off-origin request fails the test.
import { test as base, expect } from "@playwright/test";

export interface Guard {
  /**
   * Let a console error matching this through (e.g. Chrome's log line for an expected 401). With `path`, only when
   * the message comes from a URL with exactly that pathname.
   */
  allowConsoleError(pattern: RegExp, path?: string): void;
}

export const test = base.extend<{ guard: Guard }>({
  guard: [
    async ({ page, baseURL }, use) => {
      const problems: string[] = [];
      const allowed: { re: RegExp; path?: string }[] = [];
      const origin = new URL(baseURL!).origin;

      await page.exposeBinding("__e2eCspViolation", (_src, v: string) => problems.push(`CSP violation: ${v}`));
      await page.addInitScript(() => {
        document.addEventListener("securitypolicyviolation", (e) => {
          const report = (window as unknown as { __e2eCspViolation(v: string): void }).__e2eCspViolation;
          report(`${e.violatedDirective} blocked ${e.blockedURI || "inline"}`);
        });
      });
      const pathOf = (url: string) => {
        try {
          return new URL(url).pathname;
        } catch {
          return undefined;
        }
      };
      page.on("console", (m) => {
        if (m.type() !== "error") return;
        const from = pathOf(m.location().url);
        const ok = allowed.some((a) => a.re.test(m.text()) && (a.path === undefined || a.path === from));
        if (!ok) problems.push(`console error: ${m.text()} (${m.location().url})`);
      });
      page.on("pageerror", (e) => problems.push(`page error: ${e.message}`));
      // Nothing may leave localhost (no real Google, no fonts, no analytics).
      await page.route("**/*", (route) => {
        const url = route.request().url();
        if (url.startsWith(origin + "/") || url.startsWith("data:")) return route.continue();
        problems.push(`off-origin request: ${url}`);
        return route.abort("blockedbyclient");
      });

      await use({ allowConsoleError: (re, path) => void allowed.push({ re, path }) });
      expect(problems, "page problems").toEqual([]);
    },
    { auto: true },
  ],
});

export { expect };
