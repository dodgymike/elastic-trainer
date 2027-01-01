// Stats and exercise views on the e2e preview page (fixed now: Wed 23 Dec 2026 12:00 London), at 360 and 1280 px.
// Committed screenshots are written to docs/screenshots only when SCREENSHOTS=1 (e.g. `SCREENSHOTS=1 HANDOVER_PAGE= npm run e2e`).
import AxeBuilder from "@axe-core/playwright";
import { mkdirSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import type { Page, TestInfo } from "@playwright/test";
import { expect, test } from "./fixtures";

test.use({ locale: "en-GB", timezoneId: "Europe/London" });

const SHOTS = resolve(process.cwd(), "../docs/screenshots");
const width = (info: TestInfo) => info.project.use.viewport!.width;

async function open(page: Page, query: string, heading: string, level: 2 | 3 = 2) {
  await page.goto(`/e2e/preview.html?${query}`);
  await expect(page.getByRole("heading", { level, name: heading, exact: true }).first()).toBeVisible();
}

async function shot(page: Page, info: TestInfo, fileName: string, attachmentName: string) {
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

const overflowOf = (page: Page) => page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
const axeOf = (page: Page) => new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();

// Filled Stats views: a visually hidden h2 "Stats", then level-3 Training and After-run cards.
const VIEWS = [
  ["stats full", "view=stats&fixture=full", "Training", 3],
  ["stats empty", "view=stats&fixture=empty", "Stats", 2],
  ["stats no-names", "view=stats&fixture=no-names", "Training", 3],
  ["stats training-only", "view=stats&fixture=training-only", "Training", 3],
  ["stats after-run-only", "view=stats&fixture=after-run-only", "Training", 3],
  ["exercise squat", "view=exercise&fixture=full&id=ex-squat", "Squat", 2],
  ["exercise hold", "view=exercise&fixture=full&id=ex-plank", "Plank hold", 2],
  ["exercise after-run", "view=exercise&fixture=full&id=ex-calf", "Calf stretch", 2],
  ["exercise unnamed", "view=exercise&fixture=no-names&id=ex-squat", "Exercise 4", 2], // all four unnamed: ex-0, ex-bridge, ex-plank, ex-squat
  ["exercise unnamed among named", "view=exercise&fixture=full&id=ex-0", "Exercise 1", 2], // the only unnamed one
  ["exercise unknown", "view=exercise&fixture=full&id=nope", "Exercise", 2],
] as const;

for (const [name, query, heading, level] of VIEWS) {
  test(`${name}: passes axe and does not overflow`, async ({ page }) => {
    await open(page, query, heading, level);
    expect((await axeOf(page)).violations).toEqual([]);
    expect(await overflowOf(page)).toBeLessThanOrEqual(0);
  });
}

test("stats full: charts, tiles and tables", async ({ page }, info) => {
  await open(page, "view=stats&fixture=full", "Training", 3);
  const tile = (label: string) => page.locator(".tile", { has: page.getByText(label, { exact: true }) }).locator("dd");
  await expect(tile("Weeks in a row")).toHaveText("4");
  await expect(tile("Most weeks in a row")).toHaveText("4");
  await expect(tile("Sessions so far")).toHaveText("9");
  await expect(page.locator("figure.chart")).toHaveCount(4);
  await expect(page.locator("figure.chart rect.chart-bar").first()).toBeVisible();
  await expect(page.locator("svg.chart-after-run").first()).toBeVisible();
  await expect(page.getByRole("heading", { level: 2, name: "Stats", exact: true })).toHaveCount(1);
  await expect(page.getByRole("heading", { level: 3, name: "After-run" })).toBeVisible();
  await expect(page.getByText("Week starting Monday", { exact: true }).first()).toBeVisible();
  await expect(page.getByRole("table", { name: "Each exercise" })).toHaveCount(2);
  await expect(page.getByRole("table", { name: "Skipped exercises" })).toHaveCount(2);
  // Each chart has its table equivalent: 12 weeks.
  await expect(page.locator("figure.chart").first().locator("tbody tr")).toHaveCount(12);
  await expect(page.getByRole("link", { name: "Squat" }).first()).toHaveAttribute("href", "#/exercise/ex-squat");
  await expect(page.locator(".tile")).toHaveCount(3);
  await shot(page, info, width(info) === 360 ? "web-04-stats-360.png" : "web-04-stats-1280.png", "stats");
});

test("stats empty: just the message", async ({ page }) => {
  await open(page, "view=stats&fixture=empty", "Stats");
  await expect(page.getByText("Nothing here yet. Turn on Upload my results in the app's Settings, and your stats will show here.")).toBeVisible();
  await expect(page.locator("svg")).toHaveCount(0);
});

test("exercise: trend chart, history table, back link", async ({ page }, info) => {
  await open(page, "view=exercise&fixture=full&id=ex-squat", "Squat");
  await expect(page.locator("figure.chart svg")).toHaveCount(1);
  await expect(page.getByText("Done 8 times, skipped once.")).toBeVisible();
  await expect(page.locator("table.data-table tbody tr")).toHaveCount(8);
  await expect(page.getByRole("link", { name: "Back to stats" })).toHaveAttribute("href", "#/stats");
  await shot(page, info, width(info) === 360 ? "web-04-exercise-360.png" : "web-04-exercise-1280.png", "exercise");
});

test("exercise unknown: the not-found state", async ({ page }) => {
  await open(page, "view=exercise&fixture=full&id=nope", "Exercise");
  await expect(page.getByText("Nothing uploaded for this exercise yet.")).toBeVisible();
});

test("no horizontal overflow at 320 px", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 });
  for (const [name, query, heading, level] of VIEWS) {
    await open(page, query, heading, level);
    expect(await overflowOf(page), name).toBeLessThanOrEqual(0);
  }
});

// Root text at 200%, as phone users with large text have it (CSSOM, allowed by the CSP).
const bigText = (page: Page, size = "200%") => page.evaluate((s) => { document.documentElement.style.fontSize = s; }, size);

for (const w of [320, 360]) {
  test(`no horizontal overflow at ${w} px with 200% text, and tile labels are not clipped`, async ({ page }) => {
    await page.setViewportSize({ width: w, height: 800 });
    for (const [name, query, heading, level] of VIEWS) {
      await open(page, query, heading, level);
      await bigText(page);
      expect(await overflowOf(page), name).toBeLessThanOrEqual(0);
      const clipped = await page.locator(".tile-label").evaluateAll((els) => els.filter((e) => e.scrollWidth > e.clientWidth + 1).map((e) => e.textContent));
      expect(clipped, name).toEqual([]);
    }
  });
}

test("table headers are not broken mid-word at 360 px with 150% text", async ({ page }) => {
  await page.setViewportSize({ width: 360, height: 800 });
  for (const [name, query, heading, level] of VIEWS.filter(([n]) => n === "stats full" || n === "exercise squat")) {
    await open(page, query, heading, level);
    await bigText(page, "150%");
    const broken = await page.evaluate(() => {
      const out: string[] = [];
      for (const th of document.querySelectorAll(".data-table th")) {
        if (th.closest(".visually-hidden")) continue;
        const walker = document.createTreeWalker(th, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          const text = (n.textContent ?? "").trim();
          if (!text || n.parentElement!.closest("svg")) continue;
          const range = document.createRange();
          range.selectNodeContents(n);
          const tops: number[] = [];
          for (const r of range.getClientRects()) {
            if (r.width > 0 && !tops.some((t) => Math.abs(t - r.top) <= 2)) tops.push(r.top);
          }
          if (tops.length > text.split(/\s+/).length) out.push(text);
        }
      }
      return out;
    });
    expect(broken, name).toEqual([]);
  }
});

/** Each y tick label's vertical centre minus its grid line's y, per chart (labels and lines are both in tick order). */
const tickOffsets = (page: Page) => page.locator(".chart-plot").evaluateAll((plots) => plots.map((p) => {
  const labels = [...p.querySelectorAll(".chart-y span")].map((e) => { const r = e.getBoundingClientRect(); return r.top + r.height / 2; });
  const lines = [...p.querySelectorAll("line.chart-grid")].map((e) => { const r = e.getBoundingClientRect(); return r.top + r.height / 2; });
  return labels.length === lines.length ? labels.map((y, i) => y - lines[i]) : [Infinity];
}));

/** Pairs of visible x labels (text extents, not their cells) that overlap or touch, per chart; and how many show. */
const xLabelClashes = (page: Page) => page.locator(".chart-x").evaluateAll((axes) => axes.map((a) => {
  const boxes = [...a.querySelectorAll("span")]
    .filter((e) => e.textContent && getComputedStyle(e).visibility !== "hidden" && getComputedStyle(e).display !== "none")
    .map((e) => { const r = document.createRange(); r.selectNodeContents(e); const b = r.getBoundingClientRect(); return { l: b.left, r: b.right, t: e.textContent }; })
    .sort((x, y) => x.l - y.l);
  const clashes = boxes.slice(1).filter((b, i) => b.l < boxes[i].r + 2).map((b, i) => `${boxes[i].t} / ${b.t}`);
  return { shown: boxes.length, clashes };
}));

const CHART_VIEWS = [
  ["view=stats&fixture=full", "Training", 3],
  ["view=stats&fixture=after-run-only", "Training", 3],
  ["view=exercise&fixture=full&id=ex-squat", "Squat", 2],
  ["view=exercise&fixture=full&id=ex-plank", "Plank hold", 2],
  ["view=exercise&fixture=full&id=ex-calf", "Calf stretch", 2],
] as const;

for (const w of [320, 0]) {
  test(`y tick labels sit on their grid lines and x labels do not overlap, at 100%, 150% and 200% text${w ? ` at ${w} px` : ""}`, async ({ page }) => {
    if (w) await page.setViewportSize({ width: w, height: 800 });
    for (const [query, heading, level] of CHART_VIEWS) {
      await open(page, query, heading, level);
      for (const size of ["100%", "150%", "200%"]) {
        await bigText(page, size);
        const offsets = (await tickOffsets(page)).flat();
        expect(offsets.length, `${query} ${size}`).toBeGreaterThan(0);
        for (const o of offsets) expect(Math.abs(o), `${query} ${size}: tick offset`).toBeLessThanOrEqual(3);
        for (const { shown, clashes } of await xLabelClashes(page)) {
          expect(shown, `${query} ${size}`).toBeGreaterThanOrEqual(1);
          expect(clashes, `${query} ${size}`).toEqual([]);
        }
      }
    }
  });
}

test("the visually hidden tables are not visible but are in the accessibility tree", async ({ page }) => {
  await open(page, "view=stats&fixture=full", "Training", 3);
  await expect(page.getByRole("table", { name: "Sessions per week, last 12 weeks" })).toHaveCount(2); // training and after-run
  const box = await page.locator("figure.chart .visually-hidden").first().boundingBox();
  expect(box!.width).toBeLessThanOrEqual(1);
  expect(box!.height).toBeLessThanOrEqual(1);
});

test("chart text is at least 13 px at 320 px and grows with the root font size", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 });
  for (const [query, heading] of [["view=stats&fixture=full", "Training"], ["view=exercise&fixture=full&id=ex-squat", "Squat"]] as const) {
    await open(page, query, heading, heading === "Training" ? 3 : 2);
    const sizes = () => page.locator(".chart-unit, .chart-y span, .chart-x span, .chart-x-title").evaluateAll((els) =>
      els.filter((e) => e.textContent).map((e) => parseFloat(getComputedStyle(e).fontSize)));
    const before = await sizes();
    expect(before.length).toBeGreaterThan(0);
    expect(Math.min(...before)).toBeGreaterThanOrEqual(13);
    await page.evaluate(() => { document.documentElement.style.fontSize = "200%"; }); // CSSOM, allowed by the CSP: like browser text zoom
    expect(Math.min(...(await sizes()))).toBeGreaterThanOrEqual(26);
  }
});

test("exercise links and the back link are full-size tap targets", async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 });
  await open(page, "view=stats&fixture=full", "Training", 3);
  for (const box of await page.locator("a.exercise-link").evaluateAll((els) => els.map((e) => e.getBoundingClientRect().height))) {
    expect(box).toBeGreaterThanOrEqual(48);
  }
  await open(page, "view=exercise&fixture=full&id=ex-squat", "Squat");
  const back = await page.getByRole("link", { name: "Back to stats" }).boundingBox();
  expect(back!.height).toBeGreaterThanOrEqual(48);
});

test("an unknown stats fixture is reported", async ({ page }) => {
  await page.goto("/e2e/preview.html?view=stats&fixture=__proto__");
  await expect(page.getByText(/^Unknown fixture/)).toBeVisible();
});
