// Progress view on the e2e preview page (fixed now: Wed 23 Dec 2026 12:00 London), at 360 and 1280 px.
// Committed screenshots are written to docs/screenshots only when SCREENSHOTS=1 (e.g. `SCREENSHOTS=1 HANDOVER_PAGE= npm run e2e`).
import AxeBuilder from "@axe-core/playwright";
import { mkdirSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import type { Page, TestInfo } from "@playwright/test";
import { expect, test } from "./fixtures";

test.use({ locale: "en-GB", timezoneId: "Europe/London" });

const SHOTS = resolve(process.cwd(), "../docs/screenshots");
const width = (info: TestInfo) => info.project.use.viewport!.width;

async function open(page: Page, fixture: string) {
  await page.goto(`/e2e/preview.html?fixture=${fixture}`);
  await expect(page.getByRole("heading", { level: 2, name: "Progress" })).toBeVisible();
}

async function shot(page: Page, info: TestInfo, fileName: string, attachmentName: string) {
  // Make the viewport as tall as the page so the fixed tab bar sits at the bottom of the capture.
  const w = page.viewportSize()!.width;
  for (let i = 0; i < 2; i++) {
    const h = await page.evaluate(() => document.documentElement.scrollHeight);
    await page.setViewportSize({ width: w, height: h });
  }
  const body = await page.screenshot({ fullPage: true });
  await info.attach(attachmentName, { body, contentType: "image/png" });
  if (process.env.SCREENSHOTS === "1") {
    mkdirSync(SHOTS, { recursive: true });
    writeFileSync(resolve(SHOTS, fileName), body);
  }
}

const FIXTURES = ["empty", "two-weeks", "six-weeks", "no-names"] as const;

for (const fixture of FIXTURES) {
  test.describe(fixture, () => {
    test("passes axe, does not overflow, names the map once", async ({ page }, info) => {
      await open(page, fixture);
      const axe = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
      expect(axe.violations).toEqual([]);

      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
      expect(overflow).toBeLessThanOrEqual(0);

      if (fixture === "no-names") {
        await expect(page.locator("svg")).toHaveCount(0);
      } else {
        const svg = page.locator("svg.trail-map");
        await expect(svg).toHaveCount(1);
        await expect(svg).toHaveAttribute("aria-label", "Trail map");
        await expect(svg).toHaveAttribute("role", "img");
        // The map panel is capped (624px with padding) however wide the window is.
        const box = await page.locator(".trail").boundingBox();
        expect(box!.width).toBeLessThanOrEqual(624.5);
        if (width(info) >= 1280) expect(box!.width).toBeGreaterThan(500);
      }
    });
  });
}

test("empty: message and no sessions", async ({ page }, info) => {
  await open(page, "empty");
  await expect(page.getByText("Nothing here yet. Turn on Upload my results in the app's Settings, and your training will show here.")).toBeVisible();
  await expect(page.getByText("Last session")).toHaveCount(0);
  await expect(page.getByText("0 of 28 days done", { exact: true })).toHaveCount(1);
  await expect(page.locator(".trail")).toHaveCount(1);
  if (width(info) === 360) await shot(page, info, "web-02-progress-empty-360.png", "empty");
});

test("two weeks: days done, tiles, last session, after-run line", async ({ page }, info) => {
  await open(page, "two-weeks");
  await expect(page.getByText("6 of 28 days done", { exact: true })).toHaveCount(1);
  await expect(page.getByText(/days done/)).toHaveCount(1 + 4); // headline plus the four hidden week lines
  await expect(page.getByRole("heading", { level: 3, name: "Your training" })).toBeVisible();
  const tile = (label: string) => page.locator(".tile", { has: page.getByText(label, { exact: true }) }).locator("dd");
  await expect(tile("Sessions this week")).toHaveText("2");
  await expect(tile("Active minutes this week")).toHaveText("40");
  await expect(tile("Weeks in a row trained")).toHaveText("2");
  await expect(page.getByText("Also 1 after-run session this week")).toBeVisible();
  await expect(page.getByText("Day 5", { exact: true })).toBeVisible(); // last session's generic title
  await expect(page.getByText(/^Tue 22 Dec, 0?7:30, 18 min$/)).toBeVisible();
  await expect(page.getByText("Ended early", { exact: true })).toBeVisible();
  await expect(page.getByText("Completed", { exact: true })).toHaveCount(0);
  if (width(info) === 360) await shot(page, info, "web-02-progress-360.png", "two-weeks");
  else await shot(page, info, "web-02-progress-1280.png", "two-weeks");
});

test("six weeks: later weeks on the map, a completed last session", async ({ page }, info) => {
  await open(page, "six-weeks");
  await expect(page.getByText("23 of 56 days done", { exact: true })).toHaveCount(1);
  await expect(page.getByText("Week 6:")).toHaveCount(1);
  await expect(page.getByText("Week 8:")).toHaveCount(1);
  await expect(page.getByText("Completed", { exact: true })).toBeVisible();
  await expect(page.getByText("Day 40", { exact: true })).toBeVisible();
  await expect(page.getByText(/after-run/)).toHaveCount(0); // both after-runs were before this Monday, so no line
  const tile = (label: string) => page.locator(".tile", { has: page.getByText(label, { exact: true }) }).locator("dd");
  await expect(tile("Weeks in a row trained")).toHaveText("6");
  if (width(info) >= 1280) await shot(page, info, "web-02-progress-6weeks-1280.png", "six-weeks");
});

test("no names: a count and no map", async ({ page }) => {
  await open(page, "no-names");
  await expect(page.getByText("6 days done", { exact: true })).toHaveCount(1);
  await expect(page.locator(".trail")).toHaveCount(0);
  await expect(page.getByText("Ended early", { exact: true })).toBeVisible();
});

test("tiles sit in one row at 360 px", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  await open(page, "two-weeks");
  const tops = await page.locator(".tile").evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
  expect(tops).toHaveLength(3);
  expect(new Set(tops).size).toBe(1);
});

test("no horizontal overflow at 320 px", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 });
  for (const fixture of FIXTURES) {
    await open(page, fixture);
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow, fixture).toBeLessThanOrEqual(0);
  }
});

test("a prototype name is an unknown fixture", async ({ page }) => {
  await page.goto("/e2e/preview.html?fixture=__proto__");
  await expect(page.getByText(/^Unknown fixture/)).toBeVisible();
});
