// Runs the real src/api/client.ts in the page, under the production CSP, against the mock API. The client is
// bundled here and served same-origin by page.route only, so the site's build gains no test hook.
import { build } from "esbuild";
import { fileURLToPath } from "node:url";
import { expect, test } from "./fixtures";
import { RESULTS } from "./mock-api";

type Page = Parameters<Parameters<typeof test>[2]>[0]["page"];
const SCRIPT = "/__e2e__/api-client.js";
let bundle = "";

test.beforeAll(async () => {
  const out = await build({
    entryPoints: [fileURLToPath(new URL("../src/api/client.ts", import.meta.url))],
    bundle: true,
    format: "iife",
    globalName: "__e2eApi",
    target: "es2020",
    write: false,
    logLevel: "silent",
  });
  bundle = out.outputFiles[0].text;
});

/** Loads the bundled client into the page and signs in through the fake GIS, using the client for every call. */
async function loadAndSignIn(page: Page): Promise<unknown> {
  await page.route(`**${SCRIPT}`, (route) => route.fulfill({ status: 200, contentType: "text/javascript; charset=utf-8", body: bundle }));
  await page.goto("/");
  // The site's own sign-in view sets up GIS first; reloading the fake below gives the client a clean one.
  await expect(page.locator(".gis-slot").getByRole("button", { name: "Sign in with Google (test)" })).toBeVisible();
  await page.addScriptTag({ url: SCRIPT });
  await page.addScriptTag({ url: "/__e2e__/gsi/client" });
  const signedIn = page.evaluate(async () => {
    type Api = typeof import("../src/api/client");
    const api = (window as unknown as { __e2eApi: Api }).__e2eApi.createApiClient((u, i) => fetch(u, i));
    (window as unknown as { api: unknown }).api = api;
    const nonce = await api.nonce();
    if (!nonce.ok) return nonce;
    type Gis = { initialize(c: object): void; renderButton(el: Element, o: object): void };
    const gis = (window as unknown as { google: { accounts: { id: Gis } } }).google.accounts.id;
    const slot = document.createElement("div");
    slot.id = "e2e-client-slot";
    document.body.append(slot);
    return new Promise((done) => {
      gis.initialize({ client_id: "e2e-dummy-client-id.invalid", nonce: nonce.value, callback: ({ credential }: { credential: string }) => api.signIn(credential).then(done) });
      gis.renderButton(slot, { type: "standard" });
    });
  });
  await page.locator("#e2e-client-slot").getByRole("button", { name: "Sign in with Google (test)" }).click();
  return signedIn;
}

type Client = import("../src/api/client").ApiClient;
const withApi = <T>(page: Page, fn: (api: Client) => Promise<T>) =>
  page.evaluate(`(${fn.toString()})(window.api)`) as Promise<T>;

test("pages all results through the real client, filters by activity, then signs out", async ({ page, guard }) => {
  guard.allowConsoleError(/status of 401/);
  expect(await loadAndSignIn(page)).toEqual({ ok: true });
  expect(await withApi(page, (api) => api.checkSession())).toEqual({ ok: true });

  const all = await withApi(page, (api) => api.listResults({ pageSize: 5 }));
  expect(all).toEqual({ ok: true, value: { results: RESULTS, dropped: 0, truncated: false } });
  const one = await withApi(page, async (api) => {
    const r = await api.listResults({ pageSize: 1 });
    return r.ok ? r.value.results.length : -1;
  });
  expect(one).toBe(12);

  const counts = await withApi(page, async (api) => {
    const [t, p] = await Promise.all([api.listResults({ activity: "training", pageSize: 3 }), api.listResults({ activity: "post_run", pageSize: 3 })]);
    return [t, p].map((r) => (r.ok ? r.value.results.map((x) => x.activity) : r.error));
  });
  expect(counts).toEqual([Array(8).fill("training"), Array(4).fill("post_run")]);

  const progress = await withApi(page, (api) => api.progress());
  expect(progress).toEqual({ ok: true, value: expect.objectContaining({ dropped: 0 }) });

  expect(await withApi(page, (api) => api.signOut())).toEqual({ ok: true });
  expect(await withApi(page, (api) => api.checkSession())).toEqual({ ok: false, error: { kind: "signed_out" } });
  expect(await withApi(page, (api) => api.listResults())).toEqual({ ok: false, error: { kind: "signed_out" } });
});

test("a Google account with no backend account is told to start in the app", async ({ page, guard }) => {
  guard.allowConsoleError(/status of (401|403)/);
  await page.goto("/");
  await page.evaluate(() => sessionStorage.setItem("fakeGis.account", "no-account"));
  expect(await loadAndSignIn(page)).toEqual({ ok: false, error: { kind: "no_account" } });
  expect(await withApi(page, (api) => api.checkSession())).toEqual({ ok: false, error: { kind: "signed_out" } });
});

test("hostile and failing replies reach the page as typed results under the real CSP", async ({ page, guard }) => {
  guard.allowConsoleError(/status of (401|403|503)/);
  expect(await loadAndSignIn(page)).toEqual({ ok: true });
  let mode = "hostile";
  await page.route("**/v1/web/results*", (route) => {
    if (mode === "waking") return route.fulfill({ status: 503, headers: { "Retry-After": "9" }, contentType: "application/json", body: '{"error":"unavailable"}' });
    if (mode === "throttle") return route.fulfill({ status: 403, contentType: "text/html", body: "<html>Forbidden</html>" });
    return route.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ results: [null, { resultId: "x" }, 5], nextCursor: null }) });
  });
  expect(await withApi(page, (api) => api.listResults())).toEqual({ ok: true, value: { results: [], dropped: 3, truncated: false } });
  mode = "waking";
  expect(await withApi(page, (api) => api.listResults())).toEqual({ ok: false, error: { kind: "waking_up", retryAfterSeconds: 9 } });
  mode = "throttle";
  expect(await withApi(page, (api) => api.listResults())).toEqual({ ok: false, error: { kind: "too_many_attempts" } });
});
