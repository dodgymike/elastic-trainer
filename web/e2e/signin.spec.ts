// Sign-in view against the mock API and the fake GIS, under the real CSP, at 360 and 1280 px.
import AxeBuilder from "@axe-core/playwright";
import { expect, test } from "./fixtures";

type Page = Parameters<Parameters<typeof test>[2]>[0]["page"];
type Info = Parameters<Parameters<typeof test>[2]>[1];

// The signed-out session check (401) and the failed sign-in (403) log a console error in Chrome.
test.beforeEach(({ guard }) => guard.allowConsoleError(/status of (401|403)/, "/v1/web/session"));

/** Tracked screenshots are rewritten only with UPDATE_SCREENSHOTS=1; otherwise they go to the test's output folder. */
const shotPath = (info: Info, name: string) =>
  process.env.UPDATE_SCREENSHOTS === "1" ? `../docs/screenshots/${name}` : info.outputPath(name);

const FAKE = "Sign in with Google (test)";
const NO_ACCOUNT = /This Google account isn't set up yet/;
const axeScan = (page: Page) => new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
const signInButton = (page: Page) => page.getByRole("button", { name: FAKE });

test("signed-out view passes axe and is screenshotted", async ({ page }, info) => {
  await page.goto("/");
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toBeVisible();
  await expect(signInButton(page)).toBeVisible();
  await expect(page.getByText(/^Your data is stored in Ireland\. Amazon's network passes your requests on and may handle them briefly in other countries\. It also uses your internet address briefly to limit how many requests one address can make\. We don't store it\.$/)).toBeVisible();
  expect((await axeScan(page)).violations).toEqual([]);
  const name = info.project.name === "phone-360" ? "web-01-signin-360.png" : "web-01-signin-1280.png";
  await page.screenshot({ path: shotPath(info, name), fullPage: true });
});

test("fake button signs in, shows the shell, leaves no token in storage", async ({ page }) => {
  await page.goto("/");
  await signInButton(page).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  await expect(page.getByRole("navigation", { name: "Sections" })).toBeVisible();
  await expect(page.getByRole("heading", { level: 2, name: "Progress" })).toBeFocused();
  const stored = await page.evaluate(() => {
    const all: [string, string][] = [];
    for (const s of [localStorage, sessionStorage])
      for (let i = 0; i < s.length; i++) all.push([s.key(i)!, s.getItem(s.key(i)!)!]);
    return all.filter(([k]) => k !== "fakeGis.account");
  });
  expect(stored).toEqual([]);
  expect(await page.evaluate(() => document.cookie)).not.toContain("fake-");
});

test("no_account shows the message, stays on sign-in, passes axe", async ({ page }) => {
  await page.addInitScript(() => sessionStorage.setItem("fakeGis.account", "no-account"));
  await page.goto("/");
  await signInButton(page).click();
  await expect(page.getByRole("status").filter({ hasText: NO_ACCOUNT })).toBeVisible();
  await expect(page.getByRole("status").filter({ hasText: NO_ACCOUNT })).toBeFocused();
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Sign out" })).toHaveCount(0);
  await expect(signInButton(page)).toBeVisible(); // a fresh button for the next attempt
  expect((await axeScan(page)).violations).toEqual([]);
});

test("sign out returns to sign-in with Signed out.", async ({ page }) => {
  await page.goto("/");
  await signInButton(page).click();
  await page.getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toBeVisible();
  await expect(page.getByRole("status").filter({ hasText: "Signed out." })).toBeVisible();
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toBeFocused();
  await page.reload();
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toBeVisible();
  await expect(signInButton(page)).toBeVisible(); // settle: nonce and GIS loaded
});

test("the session survives a reload", async ({ page }) => {
  await page.goto("/");
  await signInButton(page).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  await page.reload();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  await expect(page.getByRole("heading", { level: 2, name: "Sign in" })).toHaveCount(0);
});

// 360 px at 200% zoom lays out like a 180 px wide screen; scale 2 gives a 360 px image, as web-00-shell-360-200.png.
test.describe("signed in at 360 px and 200% zoom", () => {
  test.use({ viewport: { width: 180, height: 400 }, deviceScaleFactor: 2 });

  test("Sign out does not cover the brand", async ({ page }, info) => {
    test.skip(info.project.name !== "phone-360", "one zoomed phone run is enough");
    await page.goto("/");
    await signInButton(page).click();
    const out = page.getByRole("button", { name: "Sign out" });
    await expect(out).toBeVisible();
    const a = (await page.getByRole("heading", { level: 1, name: "Elastic Trainer" }).boundingBox())!;
    const b = (await out.boundingBox())!;
    const overlaps = a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height;
    expect(overlaps, `h1 ${JSON.stringify(a)} vs Sign out ${JSON.stringify(b)}`).toBe(false);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(180);
    await page.screenshot({ path: shotPath(info, "web-01-signedin-360-200.png"), fullPage: true });
  });
});

// Outcome messages and recovery paths. Failing statuses are injected with page.route; later calls reach the mock.
const SESSION = "/v1/web/session";
const NONCE = "/v1/auth/nonce";
const GSI = "/__e2e__/gsi/client";
const TEXT = {
  waking: "The server is waking up. Try again in a moment.",
  many: "Too many tries. Wait a few minutes, then try again.",
  limited: "Too many requests from this network. Wait a few minutes, then try again.",
  offline: "Couldn't reach the server. Check your connection and try again.",
  failed: "That didn't work. Try again later.",
};
const status = (page: Page, text: string) => page.getByRole("status").filter({ hasText: text });
const tryAgain = (page: Page) => page.getByRole("button", { name: "Try again" });
const signInHeading = (page: Page) => page.getByRole("heading", { level: 2, name: "Sign in" });
const statusLine = (page: Page) => page.locator(".signin-status");

/** Answers the first `times` calls to `method path` with `answer`; later calls go to the mock. Returns the call count. */
async function failFirst(page: Page, method: string, path: string, answer: "abort" | { status: number; headers?: Record<string, string>; body?: string }, times = 1) {
  const calls = { n: 0 };
  await page.route(`**${path}`, (route) => {
    if (route.request().method() !== method) return route.fallback();
    if (++calls.n > times) return route.fallback();
    if (answer === "abort") return route.abort("failed");
    return route.fulfill({ status: answer.status, headers: answer.headers, contentType: "application/json", body: answer.body ?? "" });
  });
  return calls;
}

test("sign-in 503 with Retry-After shows waking, waits, then offers a fresh button that signs in", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 503/, SESSION);
  await failFirst(page, "POST", SESSION, { status: 503, headers: { "Retry-After": "1" } });
  await page.goto("/");
  await signInButton(page).click();
  await expect(status(page, TEXT.waking)).toBeFocused();
  await expect(tryAgain(page)).toBeVisible();
  await expect(signInButton(page)).toBeVisible({ timeout: 5000 }); // after the 1 s wait
  await expect(tryAgain(page)).toHaveCount(0);
  await expect(statusLine(page)).toHaveText("");
  await expect(signInHeading(page)).toBeFocused();
  await signInButton(page).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
});

test("sign-in 429 shows too many tries", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 429/, SESSION);
  await failFirst(page, "POST", SESSION, { status: 429, headers: { "Retry-After": "1" } });
  await page.goto("/");
  await signInButton(page).click();
  await expect(status(page, TEXT.many)).toBeVisible();
  await expect(tryAgain(page)).toBeVisible();
  await expect(signInButton(page)).toBeVisible({ timeout: 5000 }); // settle: the wait ends with a fresh button
});

test("sign-in 403 with no error code shows the network limit and waits for Try again", async ({ page }) => {
  const calls = await failFirst(page, "POST", SESSION, { status: 403, body: "" });
  await page.goto("/");
  await signInButton(page).click();
  await expect(status(page, TEXT.limited)).toBeFocused();
  await expect(signInButton(page)).toHaveCount(0);
  await tryAgain(page).click();
  await expect(signInButton(page)).toBeVisible();
  await expect(statusLine(page)).toHaveText("");
  await signInButton(page).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
  expect(calls.n).toBe(2);
});

test("nonce 403 with no error code shows the network limit with Try again", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 403/, NONCE);
  await failFirst(page, "POST", NONCE, { status: 403, body: "<html>Forbidden</html>" });
  await page.goto("/");
  await expect(status(page, TEXT.limited)).toBeVisible();
  await tryAgain(page).click();
  await expect(signInButton(page)).toBeVisible();
});

test("sign-in request that cannot reach the server shows the offline message", async ({ page, guard }) => {
  guard.allowConsoleError(/net::ERR_FAILED/, SESSION);
  await failFirst(page, "POST", SESSION, "abort");
  await page.goto("/");
  await signInButton(page).click();
  await expect(status(page, TEXT.offline)).toBeVisible();
  await expect(signInButton(page)).toBeVisible(); // a fresh button for the next attempt
});

test("sign-in 401 invalid_token shows the generic failure and a fresh button", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 401/, SESSION);
  await failFirst(page, "POST", SESSION, { status: 401, body: '{"error":"invalid_token"}' });
  await page.goto("/");
  await signInButton(page).click();
  await expect(status(page, TEXT.failed)).toBeVisible();
  await expect(signInButton(page)).toBeVisible();
  await signInButton(page).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
});

test("GIS script that fails to load shows offline, and Try again recovers with focus on the heading", async ({ page, guard }) => {
  guard.allowConsoleError(/net::ERR_FAILED/, GSI);
  await failFirst(page, "GET", GSI, "abort");
  await page.goto("/");
  await expect(status(page, TEXT.offline)).toBeVisible();
  await expect(tryAgain(page)).toBeVisible();
  await expect(signInButton(page)).toHaveCount(0);
  await tryAgain(page).click();
  await expect(signInButton(page)).toBeVisible();
  await expect(signInHeading(page)).toBeFocused();
  await expect(statusLine(page)).toHaveText("");
});

test("initial session check 503 shows waking with Try again, which recovers to sign-in", async ({ page, guard }) => {
  guard.allowConsoleError(/status of (503|401)/, SESSION);
  await failFirst(page, "GET", SESSION, { status: 503 });
  await page.goto("/");
  await expect(status(page, TEXT.waking)).toBeVisible();
  await expect(tryAgain(page)).toBeVisible();
  await tryAgain(page).click();
  await expect(signInHeading(page)).toBeVisible();
  await expect(signInHeading(page)).toBeFocused();
  await expect(signInButton(page)).toBeVisible();
});

test("nonce 429 shows too many tries with Try again, then retries once on its own", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 429/, NONCE);
  const calls = await failFirst(page, "POST", NONCE, { status: 429, headers: { "Retry-After": "1" } });
  await page.goto("/");
  await expect(status(page, TEXT.many)).toBeVisible();
  await expect(tryAgain(page)).toBeVisible();
  await expect(signInButton(page)).toBeVisible({ timeout: 5000 });
  await expect(tryAgain(page)).toHaveCount(0);
  await expect(statusLine(page)).toHaveText("");
  expect(calls.n).toBe(2);
});

test("sign out answered 500 shows one error line, stays signed in, keeps focus on Sign out", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 500/, SESSION);
  await page.goto("/");
  await signInButton(page).click();
  const out = page.getByRole("button", { name: "Sign out" });
  await expect(out).toBeVisible();
  await failFirst(page, "DELETE", SESSION, { status: 500 });
  await out.click();
  await expect(page.locator(".read-status")).toHaveText("Couldn't sign out. Press Sign out to try again. Your results stay hidden until you do.");
  await expect(page.locator(".account-status")).toHaveText("");
  await expect(out).toBeVisible();
  await expect(out).toBeFocused();
  await expect(signInHeading(page)).toHaveCount(0);
});

test("initial session check 403 with no error code shows the network limit with Try again and never signs out", async ({ page, guard }) => {
  guard.allowConsoleError(/status of (403|401)/, SESSION);
  await failFirst(page, "GET", SESSION, { status: 403, body: "<html>Forbidden</html>" });
  await page.goto("/");
  await expect(status(page, TEXT.limited)).toBeVisible();
  await expect(tryAgain(page)).toBeVisible();
  await expect(page.getByText("You've been signed out")).toHaveCount(0);
  await tryAgain(page).click();
  await expect(signInHeading(page)).toBeVisible();
});

test("sign out answered 403 with no error code says the network limit, stays signed in, and a retry works", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 403/, SESSION);
  await page.goto("/");
  await signInButton(page).click();
  const out = page.getByRole("button", { name: "Sign out" });
  await expect(out).toBeVisible();
  await failFirst(page, "DELETE", SESSION, { status: 403, body: "" });
  await out.click();
  await expect(page.locator(".read-status")).toHaveText(`Couldn't sign out. ${TEXT.limited} Your results stay hidden until you're signed out.`);
  await expect(out).toBeVisible();
  await expect(signInHeading(page)).toHaveCount(0);
  await out.click();
  await expect(signInHeading(page)).toBeVisible();
});
