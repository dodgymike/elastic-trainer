// The signed-in app reading from the mock API: loading, data, empty, errors, Load more and sign-out, at 360 and 1280 px.
// Committed screenshots are written to docs/screenshots only when SCREENSHOTS=1 (e.g. `SCREENSHOTS=1 HANDOVER_PAGE= npm run e2e`).
import AxeBuilder from "@axe-core/playwright";
import { mkdirSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import type { Page, TestInfo } from "@playwright/test";
import { expect, test } from "./fixtures";
import { MANY_RESULTS } from "./mock-api";

test.use({ locale: "en-GB", timezoneId: "Europe/London" });

const SHOTS = resolve(process.cwd(), "../docs/screenshots");
const FAKE = "Sign in with Google (test)";
const SESSION = "/v1/web/session";
// Chrome logs a console line for each non-2xx answer; the scenarios below expect some.
const EXPECT_STATUS = /status of (401|500|503)/;
// Just after the mock's newest result, so "this week" figures and dates are stable.
const NOW = 1_767_000_000_000 + 23 * 86_400_000 + 3 * 3_600_000;

type Scenario = "known" | "empty" | "read-error" | "waking" | "load-more-fails" | "slow" | "session-ends";

async function signIn(page: Page, scenario: Scenario, hash = "") {
  await page.clock.setFixedTime(NOW);
  await page.addInitScript((s) => sessionStorage.setItem("fakeGis.account", s), scenario);
  await page.goto(`/${hash}`);
  await page.getByRole("button", { name: FAKE }).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
}

const SIGNING_OUT = "Signing you out…";
const SIGN_OUT_FAILED = "Couldn't sign out. Press Sign out to try again. Your results stay hidden until you do.";
const LOAD_MORE = " Go to History and press Load more.";
const PARTIAL = "Some older sessions couldn't be loaded, so these totals may be too low." + LOAD_MORE;
const EXERCISE_PARTIAL = "Some older sessions couldn't be loaded, so this history may be missing some." + LOAD_MORE;
const readStatus = (page: Page) => page.locator(".read-status");

/** Holds every first-read request (results and progress) until the returned function is called. */
async function holdReads(page: Page): Promise<() => void> {
  let release!: () => void;
  const gate = new Promise<void>((r) => (release = r));
  const hold = async (route: import("@playwright/test").Route) => {
    await gate;
    await route.fallback();
  };
  await page.route("**/v1/web/results*", hold);
  await page.route("**/v1/web/progress*", hold);
  return release;
}

const axeOf = (page: Page) => new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
const width = (info: TestInfo) => info.project.use.viewport!.width;
const h2 = (page: Page, name: string) => page.getByRole("heading", { level: 2, name });
const tabLink = (page: Page, name: string) => page.getByRole("navigation", { name: "Sections" }).getByRole("link", { name });
const overflowOf = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);

async function check(page: Page) {
  expect((await axeOf(page)).violations).toEqual([]);
  expect(await overflowOf(page)).toBeLessThanOrEqual(0);
}

// `viewport` takes the visible part only (for the 500-row History, whose full page is tens of thousands of px).
async function shot(page: Page, info: TestInfo, name: string, viewport = false) {
  const body = await page.screenshot({ fullPage: !viewport });
  await info.attach(name, { body, contentType: "image/png" });
  if (process.env.SCREENSHOTS === "1") {
    mkdirSync(SHOTS, { recursive: true });
    writeFileSync(resolve(SHOTS, `${name}-${width(info)}.png`), body);
  }
}

test.beforeEach(({ guard }) => guard.allowConsoleError(EXPECT_STATUS));

test("loading: Loading… shows while the reads are held, then the data", async ({ page }, info) => {
  const release = await holdReads(page);
  await signIn(page, "known");
  await expect(readStatus(page)).toHaveText("Loading…");
  await expect(h2(page, "Progress")).toBeVisible();
  await check(page);
  await shot(page, info, "web-02-progress-loading");
  release();
  await expect(page.getByText("Weeks in a row")).toBeVisible();
  await expect(page.getByText("Loading…")).toHaveCount(0);
});

for (const target of ["Sign out button", "History tab link"]) {
  test(`a read that lands later does not steal focus from the ${target}`, async ({ page }) => {
    const release = await holdReads(page);
    await signIn(page, "known");
    await expect(readStatus(page)).toHaveText("Loading…");
    await expect(h2(page, "Progress")).toBeFocused();
    const el = target === "Sign out button" ? page.getByRole("button", { name: "Sign out" }) : tabLink(page, "History");
    await el.focus();
    await expect(el).toBeFocused();
    release();
    await expect(page.getByText("Weeks in a row")).toBeVisible();
    await expect(el).toBeFocused();
  });
}

test("loading on History and Stats routes shows Loading… then data", async ({ page }) => {
  await signIn(page, "slow", "#/history");
  await expect(page.getByText("Loading…")).toBeVisible();
  await expect(page.getByRole("button", { name: "Training", exact: true })).toBeVisible({ timeout: 10_000 });
  await page.evaluate(() => (location.hash = "#/stats"));
  await expect(h2(page, "Stats")).toBeAttached();
  await expect(page.getByRole("heading", { level: 3, name: "Training" })).toBeVisible();
});

test("progress with data: tiles, Weeks in a row, last session", async ({ page }, info) => {
  await signIn(page, "known");
  await expect(h2(page, "Progress")).toBeFocused();
  await expect(tabLink(page, "Progress")).toHaveAttribute("aria-current", "page");
  await expect(page.getByText("Weeks in a row")).toBeVisible();
  await expect(page.getByText("Sessions this week")).toBeVisible();
  await expect(page.getByRole("heading", { level: 3, name: "Last session" })).toBeVisible();
  await expect(page.getByText("Nothing here yet")).toHaveCount(0);
  await expect(page).toHaveTitle("Progress · Elastic Trainer");
  await check(page);
  await shot(page, info, "web-00-shell");
  await shot(page, info, "web-02-progress-wired");
});

test("history with data: rows from the mock, expanding a row shows its exercises", async ({ page }, info) => {
  await signIn(page, "known", "#/history");
  await expect(h2(page, "History")).toBeVisible();
  await expect(tabLink(page, "History")).toHaveAttribute("aria-current", "page");
  // 12 mock results, every third after-run: 8 training rows.
  await expect(page.locator(".history-row")).toHaveCount(8);
  await page.locator(".history-row").first().click();
  await expect(page.locator(".history-panel:not([hidden]) .history-exercise").first()).toBeVisible();
  await expect(page.getByRole("button", { name: "Load more" })).toHaveCount(0);
  await check(page);
  await shot(page, info, "web-03-history-wired");
  await page.getByRole("button", { name: "After-run" }).click();
  await expect(page.locator(".history-row")).toHaveCount(4);
});

test("stats with data, exercise detail, focus and title", async ({ page }, info) => {
  await signIn(page, "known");
  await tabLink(page, "Stats").click();
  await expect(page).toHaveURL(/#\/stats$/);
  await expect(h2(page, "Stats")).toBeFocused();
  await expect(page.getByRole("heading", { level: 3, name: "Training" })).toBeVisible();
  await expect(page.getByRole("heading", { level: 3, name: "After-run" })).toBeVisible();
  await expect(page).toHaveTitle("Stats · Elastic Trainer");
  await check(page);
  await shot(page, info, "web-04-stats-wired");

  await page.locator("a.exercise-link").first().click();
  await expect(page).toHaveURL(/#\/exercise\//);
  await expect(page).toHaveTitle(/^Exercise \d+ · Elastic Trainer$/); // no names in a blank-handover build
  const title = (await page.title()).replace(/ · Elastic Trainer$/, "");
  await expect(h2(page, title)).toBeFocused();
  await expect(tabLink(page, "Stats")).toHaveAttribute("aria-current", "page");
  await expect(tabLink(page, "Progress")).not.toHaveAttribute("aria-current", "page");
  await check(page);
  await shot(page, info, "web-04-exercise-wired");

  await page.getByRole("link", { name: /Back to stats/ }).click();
  await expect(h2(page, "Stats")).toBeFocused();
  await tabLink(page, "History").click();
  await expect(h2(page, "History")).toBeFocused();
  await tabLink(page, "Progress").click();
  await expect(h2(page, "Progress")).toBeFocused();
});

test("exercise route on load: title and Stats tab current; unknown id is a plain not-found", async ({ page }, info) => {
  await signIn(page, "known", "#/exercise/e-demo-1");
  await expect(page.locator(".exercise-detail")).toBeVisible();
  await expect(page).toHaveTitle(/^Exercise \d+ · Elastic Trainer$/);
  const title = (await page.title()).replace(/ · Elastic Trainer$/, "");
  await expect(h2(page, title)).toBeVisible();
  await expect(tabLink(page, "Stats")).toHaveAttribute("aria-current", "page");

  await page.evaluate(() => (location.hash = "#/exercise/nope"));
  await expect(page.getByText("Nothing uploaded for this exercise yet.")).toBeVisible();
  await expect(h2(page, "Exercise")).toBeFocused();
  await expect(page).toHaveTitle("Exercise · Elastic Trainer");
  await expect(tabLink(page, "Stats")).toHaveAttribute("aria-current", "page");
  await check(page);
  await shot(page, info, "web-04-exercise-notfound");
});

test("empty account: each tab shows its empty state", async ({ page }, info) => {
  await signIn(page, "empty");
  await expect(page.getByText(/Nothing here yet\. Turn on Upload my results/)).toBeVisible();
  await check(page);
  await shot(page, info, "web-02-progress-app-empty");

  await tabLink(page, "History").click();
  await expect(page.getByText("No training sessions yet.")).toBeVisible();
  await expect(page.getByText(/turn on "Upload my results"/)).toBeVisible();
  await check(page);
  await shot(page, info, "web-03-history-empty");
  await page.getByRole("button", { name: "After-run" }).click();
  await expect(page.getByText("No after-run sessions yet.")).toBeVisible();

  await tabLink(page, "Stats").click();
  await expect(page.getByText(/Nothing here yet\. Turn on Upload my results in the app's Settings, and your stats will show here\./)).toBeVisible();
  await check(page);
  await shot(page, info, "web-04-stats-empty");

  await page.evaluate(() => (location.hash = "#/exercise/e-demo-1"));
  await expect(page.getByText("Nothing uploaded for this exercise yet.")).toBeVisible();
});

test("read-error (500): error copy, Try again re-reads and keeps failing sensibly", async ({ page }, info) => {
  await signIn(page, "read-error");
  const copy = page.getByRole("status").filter({ hasText: "Couldn't load your results." });
  await expect(copy).toBeVisible();
  await expect(page.getByText("Loading…")).toHaveCount(0);
  await check(page);
  await shot(page, info, "web-02-progress-error");
  for (const hash of ["#/history", "#/stats"]) {
    await page.evaluate((h) => (location.hash = h), hash);
    await expect(copy).toBeVisible();
  }
  const again = page.getByRole("button", { name: "Try again" });
  const reread = page.waitForResponse((r) => new URL(r.url()).pathname === "/v1/web/results");
  await again.click();
  await reread;
  await expect(copy).toBeVisible();
  await expect(again).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
});

test("waking (503): waking copy; Try again works once the server is back", async ({ page }, info) => {
  await signIn(page, "waking");
  const copy = page.getByRole("status").filter({ hasText: "The server is waking up. Try again in a moment." });
  await expect(copy).toBeVisible();
  await check(page);
  await shot(page, info, "web-02-progress-waking");
  // The server recovers: answer the re-read from the known data by swapping the reads for a 200.
  await page.route("**/v1/web/results*", (r) => r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ results: [], nextCursor: null }) }));
  await page.route("**/v1/web/progress*", (r) => r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ programmes: [] }) }));
  await page.getByRole("button", { name: "Try again" }).click();
  await expect(page.getByText(/Nothing here yet/)).toBeVisible();
  await expect(h2(page, "Progress")).toBeFocused();
  await expect(copy).toHaveCount(0);
});

test("load-more-fails: failure copy, Loading… while loading, then success on retry", async ({ page }, info) => {
  await signIn(page, "load-more-fails", "#/history");
  const failure = page.locator(".load-more-status").filter({ hasText: "Older sessions couldn't be loaded. Press Load more to try again." });
  const more = page.getByRole("button", { name: "Load more" });
  const status = page.locator(".load-more-status");
  await expect(failure).toBeVisible();
  await expect(more).toBeVisible();
  await check(page);
  // The first read got 500 of the 600 results; the rest is behind the failing later page.
  const training = (rows: readonly { activity: string }[]) => rows.filter((r) => r.activity === "training").length;
  const before = training(MANY_RESULTS.slice(0, 500));
  const total = training(MANY_RESULTS);
  expect([before, total]).toEqual([334, 400]);
  await expect(page.locator(".history-row")).toHaveCount(before);
  await more.scrollIntoViewIfNeeded();
  await shot(page, info, "web-03-history-load-more-fails", true);

  // Hold the next later-page request so the loading state can be seen.
  let release!: () => void;
  const gate = new Promise<void>((r) => (release = r));
  await page.route("**/v1/web/results?*cursor=*", async (route) => {
    await gate;
    await route.fallback();
  });
  await more.click();
  const loading = page.getByRole("button", { name: "Loading…" });
  await expect(loading).toBeVisible();
  await expect(loading).toHaveAttribute("aria-disabled", "true");
  await expect(status).toHaveText("Loading older sessions…");
  await check(page);
  await page.getByRole("button", { name: "Loading…" }).scrollIntoViewIfNeeded();
  await shot(page, info, "web-03-history-loading-more", true);
  release();
  // The mock fails the first two later-page requests: this is the second, so it fails again.
  await expect(failure).toBeVisible();
  await expect(more).toBeVisible();
  await more.click(); // third request works
  await expect(more).toHaveCount(0);
  await expect(failure).toHaveCount(0);
  await expect(status).toHaveText("That's all your sessions.");
  await expect(status).toBeFocused();
  await expect(h2(page, "History")).not.toBeFocused();
  await expect(page.locator(".history-row")).toHaveCount(total);
});

test("session-ends (401 on read): back to sign-in with the notice", async ({ page }, info) => {
  await page.clock.setFixedTime(NOW);
  await page.addInitScript(() => sessionStorage.setItem("fakeGis.account", "session-ends"));
  await page.goto("/");
  await page.getByRole("button", { name: FAKE }).click();
  await expect(h2(page, "Sign in")).toBeVisible();
  await expect(page.getByRole("status").filter({ hasText: "You've been signed out. Sign in again to see your results." })).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign out" })).toHaveCount(0);
  await expect(page.getByRole("button", { name: FAKE })).toBeVisible();
  await check(page);
  await shot(page, info, "web-01-signedout-session-ended");
});

test.describe("Sign out drops the data at once", () => {
  const rows = (page: Page) => page.locator(".history-row, .history-day, .tiles, a.exercise-link, .session-name");

  test("with the server reply held, the rows are gone and stay gone after it lands", async ({ page }, info) => {
    await signIn(page, "known", "#/history");
    await expect(page.locator(".history-row").first()).toBeVisible();
    let release!: () => void;
    const gate = new Promise<void>((r) => (release = r));
    await page.route(`**${SESSION}`, async (route) => {
      if (route.request().method() !== "DELETE") return route.fallback();
      await gate;
      await route.fallback();
    });
    await page.getByRole("button", { name: "Sign out" }).click();
    await expect(readStatus(page)).toHaveText(SIGNING_OUT);
    await expect(rows(page)).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Signing out…" })).toBeVisible();
    await check(page);
    await shot(page, info, "web-03-history-signing-out");
    release();
    await expect(h2(page, "Sign in")).toBeVisible();
    await expect(page.getByRole("status").filter({ hasText: "Signed out." })).toBeVisible();
    await expect(rows(page)).toHaveCount(0);
  });

  test("with the server reply failing, the data stays hidden and one error line shows", async ({ page }, info) => {
    await signIn(page, "known", "#/history");
    await expect(page.locator(".history-row").first()).toBeVisible();
    await page.route(`**${SESSION}`, (route) => (route.request().method() === "DELETE" ? route.fulfill({ status: 500, contentType: "application/json", body: "{}" }) : route.fallback()));
    const out = page.getByRole("button", { name: "Sign out" });
    await out.click();
    await expect(readStatus(page)).toHaveText(SIGN_OUT_FAILED);
    await expect(page.locator(".account-status")).toHaveText("");
    await expect(out).toBeFocused();
    await expect(rows(page)).toHaveCount(0);
    await check(page);
    await shot(page, info, "web-03-history-signout-failed");
    // Moving between tabs does not bring the rows back.
    await tabLink(page, "Stats").click();
    await expect(rows(page)).toHaveCount(0);
    await tabLink(page, "Progress").click();
    await expect(page.getByText("Weeks in a row")).toHaveCount(0);
  });

  test("an in-flight read that answers after Sign out cannot repopulate the view", async ({ page }) => {
    await signIn(page, "slow");
    await expect(page.getByText("Loading…")).toBeVisible();
    let release!: () => void;
    const gate = new Promise<void>((r) => (release = r));
    await page.route(`**${SESSION}`, async (route) => {
      if (route.request().method() !== "DELETE") return route.fallback();
      await gate;
      await route.fallback();
    });
    const results = page.waitForResponse((r) => new URL(r.url()).pathname === "/v1/web/results", { timeout: 15_000 });
    const progress = page.waitForResponse((r) => new URL(r.url()).pathname === "/v1/web/progress", { timeout: 15_000 });
    await page.getByRole("button", { name: "Sign out" }).click();
    await expect(readStatus(page)).toHaveText(SIGNING_OUT);
    await Promise.all([results, progress]); // the slow reads have now answered while the sign-out is held
    await expect(readStatus(page)).toHaveText(SIGNING_OUT);
    await expect(page.getByText("Weeks in a row")).toHaveCount(0);
    await expect(rows(page)).toHaveCount(0);
    release();
    await expect(h2(page, "Sign in")).toBeVisible();
    await expect(page.getByText("Weeks in a row")).toHaveCount(0);
  });
});

test.describe("Partial data (the first read's later page failed)", () => {
  const routes: { name: string; hash: string; heading: string | RegExp; text: string; shot?: string }[] = [
    { name: "Progress", hash: "", heading: "Progress", text: PARTIAL, shot: "web-02-progress-partial" },
    { name: "Stats", hash: "#/stats", heading: "Stats", text: PARTIAL },
    { name: "an exercise", hash: "#/exercise/e-demo-1", heading: /^Exercise \d+$/, text: EXERCISE_PARTIAL },
  ];
  for (const r of routes) {
    test(`${r.name}: the note follows the heading, and its History link works`, async ({ page }, info) => {
      await signIn(page, "load-more-fails", r.hash);
      const heading = page.getByRole("heading", { level: 2, name: r.heading });
      await expect(heading).toBeFocused();
      const note = page.locator(".partial-note");
      await expect(note).toHaveCount(1);
      await expect(note).toHaveText(r.text);
      // The note is the element right after the heading.
      expect(await heading.evaluate((h) => h.nextElementSibling?.classList.contains("partial-note") ?? false)).toBe(true);
      await check(page);
      if (r.shot) await shot(page, info, r.shot);
      await note.getByRole("link", { name: "History" }).click();
      await expect(page).toHaveURL(/#\/history$/);
      await expect(h2(page, "History")).toBeFocused();
      await expect(page.getByRole("button", { name: "Load more" })).toBeVisible();
      await expect(page.locator(".partial-note")).toHaveCount(0);
    });
  }
});

const LIMITED = "Too many requests from this network. Wait a few minutes, then try again.";

test("a bare 403 on the first read shows the network limit and never signs out", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 403/);
  await page.route("**/v1/web/results*", (r) => r.fulfill({ status: 403, contentType: "text/html", body: "<html>Forbidden</html>" }));
  await page.route("**/v1/web/progress*", (r) => r.fulfill({ status: 403, contentType: "text/html", body: "<html>Forbidden</html>" }));
  await signIn(page, "known");
  await expect(page.getByRole("status").filter({ hasText: LIMITED })).toBeVisible();
  await expect(page.getByRole("button", { name: "Try again" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  await expect(page.getByText("You've been signed out")).toHaveCount(0);
});

test("a bare 403 on Load more shows the network limit with the older-sessions lead and stays signed in", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 403/);
  await page.route("**/v1/web/results?*cursor=*", (r) => r.fulfill({ status: 403, contentType: "application/json", body: "{}" }));
  await signIn(page, "load-more-fails", "#/history"); // Its first read has a later page behind it.
  const more = page.getByRole("button", { name: "Load more" });
  const failure = page.locator(".load-more-status").filter({ hasText: `Older sessions couldn't be loaded. ${LIMITED}` });
  await expect(failure).toBeVisible();
  await more.click();
  await expect(failure).toBeVisible();
  await expect(more).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  await expect(page.getByText("You've been signed out")).toHaveCount(0);
});
