// History view on the e2e preview page (fixed now: Wed 23 Dec 2026 12:00 London), at 360 and 1280 px.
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
  await page.goto(`/e2e/preview.html?view=history&fixture=${fixture}`);
  await expect(page.getByRole("heading", { level: 2, name: "History" })).toBeVisible();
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

const axeViolations = async (page: Page) =>
  (await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze()).violations;
const overflow = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
const rows = (page: Page) => page.locator("button.history-row");

async function expandAll(page: Page) {
  const n = await rows(page).count();
  for (let i = 0; i < n; i++) await rows(page).nth(i).click();
  await expect(page.locator('button.history-row[aria-expanded="true"]')).toHaveCount(n);
}

test("training tab: axe clean collapsed and expanded, no overflow, text as designed", async ({ page }, info) => {
  await open(page, "mixed");
  await expect(page.getByRole("heading", { level: 3 })).toHaveText(["Today", "Yesterday", "Monday 14 December", "Tuesday 30 December 2025"]);
  await expect(rows(page)).toHaveCount(5);
  await expect(page.getByRole("button", { name: "Training" })).toHaveAttribute("aria-pressed", "true");
  await expect(page.getByText("Ended early", { exact: true })).toHaveCount(1);
  await expect(page.getByRole("button", { name: "Day 4, 8:10, 24 min, Completed", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: /^Day 3, 17:45, 18 min, Ended early$/ })).toBeVisible();
  await expect(page.locator(".status-early")).toHaveCSS("font-weight", "600");
  expect(await axeViolations(page)).toEqual([]);
  expect(await overflow(page)).toBeLessThanOrEqual(0);
  await shot(page, info, width(info) === 360 ? "web-03-history-360.png" : "web-03-history-1280.png", "collapsed");

  await page.setViewportSize({ width: width(info), height: 800 });
  await expandAll(page);
  await expect(page.getByText("Sample squat").first()).toBeVisible();
  await expect(page.getByText("Skipped", { exact: true }).first()).toBeVisible();
  await expect(page.getByText("3 sets, 30 reps, 2 min 5 s of work").first()).toBeVisible();
  expect(await axeViolations(page)).toEqual([]);
  expect(await overflow(page)).toBeLessThanOrEqual(0);
});

test("row accessible name reads exactly: Day 4, 8:10, 24 min, Completed", async ({ page }) => {
  await open(page, "mixed");
  await expect(page.getByRole("button", { name: "Day 4, 8:10, 24 min, Completed" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Day 3, 17:45, 18 min, Ended early" })).toBeVisible();
});

test("expanded at 360: one row open, for the screenshot", async ({ page }, info) => {
  test.skip(width(info) !== 360, "360 only");
  await open(page, "mixed");
  await rows(page).first().click();
  await expect(rows(page).first()).toHaveAttribute("aria-expanded", "true");
  await shot(page, info, "web-03-history-expanded-360.png", "expanded");
});

test("after-run tab: axe clean collapsed and expanded, no overflow", async ({ page }) => {
  await open(page, "mixed");
  await page.getByRole("button", { name: "After-run" }).click();
  await expect(page.getByRole("button", { name: "After-run" })).toHaveAttribute("aria-pressed", "true");
  await expect(rows(page)).toHaveCount(2);
  await expect(page.getByText("Sample cool-down").first()).toBeVisible();
  expect(await axeViolations(page)).toEqual([]);
  await expandAll(page);
  await expect(page.getByText("Sample stretch").first()).toBeVisible();
  expect(await axeViolations(page)).toEqual([]);
  expect(await overflow(page)).toBeLessThanOrEqual(0);
});

for (const [tab, text] of [["Training", "No training sessions yet."], ["After-run", "No after-run sessions yet."]] as const) {
  test(`empty state, ${tab} tab: message, axe clean`, async ({ page }) => {
    await open(page, "empty");
    await page.getByRole("button", { name: tab }).click();
    await expect(page.getByText(text)).toBeVisible();
    await expect(page.getByText('In the app, go to Settings and turn on "Upload my results". Your sessions will then show here.')).toBeVisible();
    await expect(rows(page)).toHaveCount(0);
    expect(await axeViolations(page)).toEqual([]);
    expect(await overflow(page)).toBeLessThanOrEqual(0);
  });
}

test("Load more shows when more can be loaded, without a note", async ({ page }) => {
  await open(page, "more");
  await expect(page.getByRole("button", { name: "Load more" })).toBeVisible();
  await expect(page.locator(".history-note")).toHaveCount(0);
  expect(await axeViolations(page)).toEqual([]);
  await open(page, "mixed");
  await expect(page.getByRole("button", { name: "Load more" })).toHaveCount(0);
});

test("truncated: the note shows and Load more is gone", async ({ page }) => {
  await open(page, "truncated");
  await expect(page.getByText("Some older sessions couldn't be loaded.")).toBeVisible();
  await expect(page.getByRole("button", { name: "Load more" })).toHaveCount(0);
  expect(await axeViolations(page)).toEqual([]);
});

test("empty tab with more to load says so", async ({ page }) => {
  await open(page, "more-empty");
  await expect(page.getByText("None in your latest sessions. Load more to see older ones.")).toBeVisible();
  await expect(page.getByRole("button", { name: "Load more" })).toBeVisible();
  expect(await axeViolations(page)).toEqual([]);
});

test("a tab empty while the other has sessions shows the tab line alone", async ({ page }) => {
  await open(page, "no-training");
  await expect(page.getByText("No training sessions yet.")).toBeVisible();
  await expect(page.getByText("Upload my results")).toHaveCount(0);
  expect(await axeViolations(page)).toEqual([]);
});

test("keyboard: Tab to the switch and flip it with Enter and Space", async ({ page }) => {
  await open(page, "mixed");
  const training = page.getByRole("button", { name: "Training" });
  const afterRun = page.getByRole("button", { name: "After-run" });
  for (let i = 0; i < 12 && !(await training.evaluate((el) => el === document.activeElement)); i++) await page.keyboard.press("Tab");
  await expect(training).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(afterRun).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(afterRun).toHaveAttribute("aria-pressed", "true");
  await expect(training).toHaveAttribute("aria-pressed", "false");
  await page.keyboard.press("Shift+Tab");
  await expect(training).toBeFocused();
  await page.keyboard.press("Space");
  await expect(training).toHaveAttribute("aria-pressed", "true");
  await expect(afterRun).toHaveAttribute("aria-pressed", "false");
});

test("keyboard: Tab to a row, Enter opens its panel and Space closes it", async ({ page }) => {
  await open(page, "mixed");
  const row = rows(page).first();
  for (let i = 0; i < 12 && !(await row.evaluate((el) => el === document.activeElement)); i++) await page.keyboard.press("Tab");
  await expect(row).toBeFocused();
  const panel = page.locator(`#${await row.getAttribute("aria-controls")}`);
  await expect(row).toHaveAttribute("aria-expanded", "false");
  await expect(panel).toBeHidden();
  await page.keyboard.press("Enter");
  await expect(row).toHaveAttribute("aria-expanded", "true");
  await expect(panel).toBeVisible();
  await expect(panel).toContainText("Sample squat");
  await page.keyboard.press("Space");
  await expect(row).toHaveAttribute("aria-expanded", "false");
  await expect(panel).toBeHidden();
});

test("no horizontal overflow at 320 px, any fixture, either tab, expanded", async ({ page }, info) => {
  test.skip(width(info) !== 360, "once");
  await page.setViewportSize({ width: 320, height: 800 });
  for (const fixture of ["empty", "mixed", "no-names", "more", "truncated", "more-empty"]) {
    await open(page, fixture);
    expect(await overflow(page), fixture).toBeLessThanOrEqual(0);
    if (fixture !== "empty" && fixture !== "more-empty") await expandAll(page);
    expect(await overflow(page), `${fixture} expanded`).toBeLessThanOrEqual(0);
  }
});

test("a prototype name is an unknown history fixture; Progress URLs still work", async ({ page }) => {
  await page.goto("/e2e/preview.html?view=history&fixture=__proto__");
  await expect(page.getByText(/^Unknown fixture/)).toBeVisible();
  await page.goto("/e2e/preview.html?fixture=two-weeks");
  await expect(page.getByRole("heading", { level: 2, name: "Progress" })).toBeVisible();
});
