// Placeholder: the scaffold shell at 360 and 1280 px (one project each), with axe and the three tab routes.
import AxeBuilder from "@axe-core/playwright";
import { CSP } from "./csp";
import { expect, test } from "./fixtures";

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
});

for (const tab of TABS) {
  test(`${tab.label} tab: routes, passes axe, screenshot`, async ({ page }, info) => {
    await page.goto(`/${tab.hash}`);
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
  await page.goto("/");
  const nav = page.getByRole("navigation", { name: "Sections" });
  for (const tab of [...TABS].reverse()) {
    await nav.getByRole("link", { name: tab.label }).click();
    await expect(page).toHaveURL(new RegExp(`${tab.hash.replace("/", "\\/")}$`));
    await expect(page.getByRole("heading", { level: 2, name: tab.label })).toBeVisible();
  }
});

test("an unknown route shows Progress", async ({ page }) => {
  await page.goto("/#/nope");
  await expect(page.getByRole("heading", { level: 2, name: "Progress" })).toBeVisible();
});
