// Checks the harness itself: the mock API follows contract v0.3 section 5b, the fake GIS loads under the
// production CSP, and the static server stays inside its folder.
import { expect, test } from "./fixtures";

type Page = Parameters<Parameters<typeof test>[2]>[0]["page"];

/** Signs in through the fake GIS button, as the site will; returns the POST /v1/web/session status. */
async function signIn(page: Page, account: "known" | "no-account"): Promise<number> {
  await page.goto("/");
  await page.evaluate((a) => sessionStorage.setItem("fakeGis.account", a), account);
  await page.addScriptTag({ url: "/__e2e__/gsi/client" });
  const status = page.evaluate(async () => {
    const { nonce } = await (await fetch("/v1/auth/nonce", { method: "POST" })).json();
    type Gis = { initialize(c: object): void; renderButton(el: Element, o: object): void };
    const gis = (window as unknown as { google: { accounts: { id: Gis } } }).google.accounts.id;
    const slot = document.createElement("div");
    slot.id = "gis-slot";
    document.body.append(slot);
    return new Promise<number>((done) => {
      gis.initialize({
        client_id: "e2e-dummy-client-id.invalid",
        nonce,
        callback: async ({ credential }: { credential: string }) => {
          const r = await fetch("/v1/web/session", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ idToken: credential }),
          });
          done(r.status);
        },
      });
      gis.renderButton(slot, { type: "standard" });
    });
  });
  // Scoped to this test's slot: the site's own sign-in view shows the same fake button.
  await page.locator("#gis-slot").getByRole("button", { name: "Sign in with Google (test)" }).click();
  return status;
}

const get = (page: Page, path: string) =>
  page.evaluate(async (p) => {
    const r = await fetch(p);
    return { status: r.status, cache: r.headers.get("cache-control"), body: r.status === 204 ? null : await r.json() };
  }, path);

test("session: sign in, read, sign out", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 401/, "/v1/web/session");
  guard.allowConsoleError(/status of 401/, "/v1/web/results");
  expect(await signIn(page, "known")).toBe(204);
  expect(await get(page, "/v1/web/session")).toEqual({ status: 200, cache: "no-store", body: { signedIn: true } });

  const first = await get(page, "/v1/web/results?limit=5");
  expect(first.status).toBe(200);
  expect(first.body.results).toHaveLength(5);
  const all = [...first.body.results];
  let cursor: string | null = first.body.nextCursor;
  while (cursor) {
    const next = await get(page, `/v1/web/results?limit=5&cursor=${encodeURIComponent(cursor)}`);
    all.push(...next.body.results);
    cursor = next.body.nextCursor;
  }
  expect(all).toHaveLength(12);
  const starts = all.map((r) => r.startedAtEpochMs);
  expect(starts).toEqual([...starts].sort((a, b) => b - a));
  expect(Object.keys(all[0]).sort()).toEqual(
    ["activeSeconds", "activity", "completed", "exercises", "finishedAtEpochMs", "programmeId", "resultId", "sessionId", "startedAtEpochMs"],
  );

  const postRun = await get(page, "/v1/web/results?activity=post_run");
  expect(postRun.body.results.length).toBeGreaterThan(0);
  expect(postRun.body.results.every((r: { activity: string }) => r.activity === "post_run")).toBe(true);
  expect(postRun.body.nextCursor).toBeNull();

  const progress = await get(page, "/v1/web/progress");
  expect(progress.status).toBe(200);
  expect(progress.body.programmes[0]).toEqual(expect.objectContaining({ programmeId: "p-demo", daysDone: [0, 1, 2, 4, 5] }));

  const out = await page.evaluate(async () => {
    const r = await fetch("/v1/web/session", { method: "DELETE", headers: { "Content-Type": "application/json" } });
    return r.status;
  });
  expect(out).toBe(204);
  expect((await get(page, "/v1/web/session")).status).toBe(401);
  expect((await get(page, "/v1/web/results")).body).toEqual(expect.objectContaining({ error: "unauthorized" }));
});

test("session: a Google account with no backend account gets 403 no_account", async ({ page, guard }) => {
  guard.allowConsoleError(/status of (401|403)/, "/v1/web/session");
  expect(await signIn(page, "no-account")).toBe(403);
  expect((await get(page, "/v1/web/session")).status).toBe(401);
});

test("contract errors: CSRF, methods, bad queries, single-use nonce", async ({ request, baseURL }) => {
  const json = { "Content-Type": "application/json" };
  const nonce = (await (await request.post("/v1/auth/nonce")).json()).nonce as string;
  const idToken = `fake-known.${nonce}`;

  const wrongOrigin = await request.post("/v1/web/session", { headers: { ...json, Origin: "https://evil.invalid" }, data: { idToken } });
  expect(wrongOrigin.status()).toBe(403);
  const wrongType = await request.post("/v1/web/session", { headers: { Origin: baseURL!, "Content-Type": "text/plain" }, data: JSON.stringify({ idToken }) });
  expect(wrongType.status()).toBe(400);
  // The nonce was spent by neither failed call (they stop before the token check), so it works once, then never.
  const ok = await request.post("/v1/web/session", { headers: { ...json, Origin: baseURL! }, data: { idToken } });
  expect(ok.status()).toBe(204);
  const setCookie = ok.headers()["set-cookie"];
  expect(setCookie).toMatch(/^__Host-et_web=[^;]+; HttpOnly; Secure; SameSite=Strict; Path=\/$/);
  const auth = { Cookie: setCookie.split(";")[0] };
  const reused = await request.post("/v1/web/session", { headers: { ...json, Origin: baseURL! }, data: { idToken } });
  expect(reused.status()).toBe(401);
  expect(await reused.json()).toEqual(expect.objectContaining({ error: "invalid_token" }));

  const put = await request.put("/v1/web/results");
  expect(put.status()).toBe(405);
  expect(put.headers()["allow"]).toBe("GET");
  expect((await request.get("/v1/web/nope")).status()).toBe(404);
  for (const q of ["limit=0", "limit=501", "activity=other", "since=yesterday", "cursor=forged"]) {
    const r = await request.get(`/v1/web/results?${q}`, { headers: auth });
    expect(r.status(), q).toBe(400);
    expect(r.headers()["cache-control"]).toBe("no-store");
  }
  expect((await request.get("/v1/web/results?limit=500", { headers: auth })).status()).toBe(200);
});

test("static server: no path traversal, no directory listing", async ({ request }) => {
  for (const path of ["/%2e%2e/package.json", "/assets/..%2f..%2fpackage.json", "/..%5cpackage.json", "/assets", "/%00"]) {
    const r = await request.get(path);
    expect(r.status(), path).toBe(404);
  }
  const index = await request.get("/");
  expect(index.headers()["cache-control"]).toBe("no-cache");
});

// test.fail() passes only when the guard fixture reports a problem, so these prove the guard bites. The site's
// signed-out 401 on load is allowed, so only the planted problem can fail them.
test.describe("guard fixture fails the test on", () => {
  test.beforeEach(({ guard }) => guard.allowConsoleError(/status of 401/, "/v1/web/session"));

  test.fail("a CSP violation (inline script)", async ({ page }) => {
    await page.goto("/");
    await page.evaluate(() => {
      const s = document.createElement("script");
      s.textContent = "window.__x = 1";
      document.head.append(s);
    });
    await page.waitForTimeout(50);
  });

  test.fail("an off-origin request", async ({ page }) => {
    await page.goto("/");
    await page.evaluate(() => fetch("https://example.invalid/x").catch(() => undefined));
  });

  test.fail("a console error", async ({ page }) => {
    await page.goto("/");
    await page.evaluate(() => console.error("boom"));
  });
});
