// Placeholder: the scaffold shell at 360 and 1280 px (one project each), with axe and the three tab routes.
import AxeBuilder from "@axe-core/playwright";
import { CSP } from "./csp";
import { expect, test } from "./fixtures";

type Page = Parameters<Parameters<typeof test>[2]>[0]["page"];

// The shell is behind sign-in: the signed-out check's 401 is expected, then the fake Google button signs in.
test.beforeEach(({ guard }) => guard.allowConsoleError(/status of 401/, "/v1/web/session"));
async function open(page: Page, path: string) {
  await page.goto(path);
  await page.getByRole("button", { name: "Sign in with Google (test)" }).click();
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();
}

const TABS = [
  { hash: "#/progress", label: "Progress" },
  { hash: "#/history", label: "History" },
  { hash: "#/stats", label: "Stats" },
];

test("serves the shell with production's security headers", async ({ page }) => {
  const res = await page.goto("/");
  expect(res?.status()).toBe(200);
  const h = res!.headers();
  expect(h["content-security-policy"]).toBe(CSP);
  expect(h["referrer-policy"]).toBe("no-referrer");
  expect(h["x-content-type-options"]).toBe("nosniff");
  await expect(page.getByRole("heading", { level: 1, name: "Elastic Trainer" })).toBeVisible();
  // Let the sign-in view settle: ending with its nonce and GIS requests in flight can log a failed request.
  await expect(page.getByRole("button", { name: "Sign in with Google (test)" })).toBeVisible();
});

for (const tab of TABS) {
  test(`${tab.label} tab: routes, passes axe, screenshot`, async ({ page }, info) => {
    await open(page, `/${tab.hash}`);
    const nav = page.getByRole("navigation", { name: "Sections" });
    await expect(nav.getByRole("link", { name: tab.label })).toHaveAttribute("aria-current", "page");
    await expect(page.getByRole("heading", { level: 2, name: tab.label })).toBeVisible();
    await expect(page).toHaveTitle(`${tab.label} · Elastic Trainer`);

    const axe = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
    expect(axe.violations).toEqual([]);

    const shot = await page.screenshot({ path: info.outputPath(`${tab.label.toLowerCase()}.png`), fullPage: true });
    await info.attach(`${tab.label} ${info.project.name}`, { body: shot, contentType: "image/png" });
  });
}

test("tab links move between routes", async ({ page }) => {
  await open(page, "/");
  const nav = page.getByRole("navigation", { name: "Sections" });
  for (const tab of [...TABS].reverse()) {
    await nav.getByRole("link", { name: tab.label }).click();
    await expect(page).toHaveURL(new RegExp(`${tab.hash.replace("/", "\\/")}$`));
    await expect(page.getByRole("heading", { level: 2, name: tab.label })).toBeVisible();
  }
});

test("an unknown route shows Progress", async ({ page }) => {
  await open(page, "/#/nope");
  await expect(page.getByRole("heading", { level: 2, name: "Progress" })).toBeVisible();
});
