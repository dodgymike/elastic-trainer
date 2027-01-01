// Hand-written SVG bar chart. The SVG draws only the plot; axis text is HTML in rem so it follows text zoom.
// The plot stretches (preserveAspectRatio none) to a CSS min-height per tick count, so tick labels stay on their lines.
// The drawing is hidden from screen readers; a visually hidden table carries the data.
import type { ComponentChildren } from "preact";

export interface ChartBox {
  width: number;
  height: number;
  top: number;
  right: number;
  bottom: number;
  left: number;
}

export interface Scale {
  max: number;
  step: number;
  ticks: number[];
}

/** A finite, non-negative number; anything else is 0. */
export function clean(v: number): number {
  return Number.isFinite(v) && v > 0 ? v : 0;
}

/** A value axis from 0 with round steps (1, 2, 2.5 or 5 times a power of ten; 2.5 only when whole). All-zero or empty data gives 0..1. */
export function niceScale(maxValue: number, targetTicks = 4, integer = true): Scale {
  const m = clean(maxValue);
  const n = Number.isFinite(targetTicks) && targetTicks >= 1 ? Math.floor(targetTicks) : 4; // bad tick counts use the default
  if (m === 0) return { max: 1, step: 1, ticks: [0, 1] };
  const raw = m / n;
  const mag = Math.pow(10, Math.floor(Math.log10(raw)));
  const norm = raw / mag;
  const quarter = !integer || mag >= 10;
  let step = (norm <= 1 ? 1 : norm <= 2 ? 2 : norm <= 2.5 && quarter ? 2.5 : norm <= 5 ? 5 : 10) * mag;
  if (integer) step = Math.max(1, Math.round(step));
  let max = Math.ceil(m / step) * step;
  if (!Number.isFinite(max) || !Number.isFinite(step) || step <= 0) {
    max = m; // past the float range: fall back to the data's own maximum
    step = m / n;
  }
  const ticks: number[] = [];
  for (let i = 0; i <= n * 10 && i * step - max <= step * 1e-6; i++) ticks.push(i * step);
  return { max, step, ticks };
}

/** The y coordinate of a value on a 0..max axis inside the box; values are clamped to the axis. */
export function valueY(value: number, max: number, box: ChartBox): number {
  const plotH = box.height - box.top - box.bottom;
  const v = Math.min(clean(value), max);
  return box.top + plotH - (max > 0 ? (v / max) * plotH : 0);
}

export interface BarRect {
  x: number;
  y: number;
  width: number;
  height: number;
}

/** One rectangle per value, evenly spaced across the plot; zero values get zero height. */
export function barRects(values: readonly number[], max: number, box: ChartBox): BarRect[] {
  const n = values.length;
  if (n === 0) return [];
  const plotW = box.width - box.left - box.right;
  const base = box.height - box.bottom;
  const slot = plotW / n;
  const w = slot * 0.6;
  return values.map((v, i) => {
    const y = valueY(v, max, box);
    return { x: box.left + i * slot + (slot - w) / 2, y, width: w, height: base - y };
  });
}

/** The plot's tick-count class, which sets its minimum height in CSS (niceScale gives 2 to 5 ticks). */
export const ticksClass = (n: number): string => `chart-ticks-${Math.min(6, Math.max(2, n))}`;

/** The class of a shown x label: narrow plots (container queries in CSS) hide "mid" labels, then "first" ones. */
export function xLabelClass(rank: number, count: number): string {
  if (rank === count - 1) return "chart-x-last";
  return rank === 0 ? "chart-x-first" : "chart-x-mid";
}

/** Which of n labels to show, at most `most`, always including the last (newest) one. */
export function labelShown(i: number, n: number, most: number): boolean {
  const every = Math.max(1, Math.ceil(n / Math.max(1, most)));
  return (n - 1 - i) % every === 0;
}

const compact = new Intl.NumberFormat(undefined, { notation: "compact", maximumFractionDigits: 1 });
export const axisNumber = (v: number): string => compact.format(v);
/** The largest clean value, 0 for none; a loop, not a spread, so a long series cannot overflow the call stack. */
export function maxClean(values: Iterable<number>): number {
  let m = 0;
  for (const v of values) {
    const c = clean(v);
    if (c > m) m = c;
  }
  return m;
}

const full = new Intl.NumberFormat(undefined, { maximumFractionDigits: 0 });
export const tableNumber = (v: number): string => full.format(clean(v));

export interface Bar {
  key: string;
  /** Short axis label, e.g. "21 Dec". */
  label: string;
  /** Row label in the table, e.g. "21 Dec 2026". */
  fullLabel: string;
  value: number;
}

/** The plot only: the axis text sits around it in HTML (PlotFrame). */
export const BAR_BOX: ChartBox = { width: 320, height: 180, top: 0, right: 0, bottom: 0, left: 0 };

/**
 * The plot with its HTML axes: the unit above, tick numbers on the left (evenly spaced, as niceScale's ticks are),
 * then `xAxis` and an optional axis title below. Hidden from screen readers.
 */
export function PlotFrame({ unit, ticks, box, tone, xAxis, xTitle, children }: {
  unit: string; ticks: readonly number[]; box: ChartBox; tone: "training" | "after-run"; xAxis: ComponentChildren; xTitle?: string; children?: ComponentChildren;
}) {
  return (
    <div class={`chart-plot ${ticksClass(ticks.length)}`} aria-hidden="true">
      <p class="chart-unit">{unit}</p>
      <div class="chart-y">
        {ticks.map((t) => <span key={t}>{axisNumber(t)}</span>)}
      </div>
      <svg class={`chart-svg chart-${tone}`} viewBox={`0 0 ${box.width} ${box.height}`} preserveAspectRatio="none" aria-hidden="true" focusable="false">
        {children}
      </svg>
      {xAxis}
      {xTitle && <p class="chart-x-title">{xTitle}</p>}
    </div>
  );
}

/** Horizontal grid lines at each tick and the two axes. */
export function Grid({ ticks, max, box }: { ticks: readonly number[]; max: number; box: ChartBox }) {
  const base = box.height - box.bottom;
  return (
    <>
      {ticks.map((t) => {
        const y = valueY(t, max, box);
        return <line key={t} class="chart-grid" x1={box.left} x2={box.width - box.right} y1={y} y2={y} />;
      })}
      <line class="chart-axis" x1={box.left} x2={box.width - box.right} y1={base} y2={base} />
      <line class="chart-axis" x1={box.left} x2={box.left} y1={box.top} y2={base} />
    </>
  );
}

/** A captioned bar chart: `unit` titles the value axis and the table's value column; `id` must be unique on the page. */
export function BarChart({
  id, caption, unit, rowHeading, xTitle, bars, tone = "training",
}: { id: string; caption: string; unit: string; rowHeading: string; xTitle?: string; bars: readonly Bar[]; tone?: "training" | "after-run" }) {
  const box = BAR_BOX;
  const scale = niceScale(maxClean(bars.map((b) => b.value)));
  const rects = barRects(bars.map((b) => b.value), scale.max, box);
  const captionId = `${id}-caption`;
  const shown = bars.map((_, i) => labelShown(i, bars.length, 4));
  const count = shown.filter(Boolean).length;
  let rank = 0;
  const xAxis = (
    <div class="chart-x chart-x-bars">
      {bars.map((b, i) => (shown[i] ? <span key={b.key} class={xLabelClass(rank++, count)}>{b.label}</span> : <span key={b.key} />))}
    </div>
  );
  return (
    <figure class="chart">
      <figcaption class="chart-caption" id={captionId}>{caption}</figcaption>
      <PlotFrame unit={unit} ticks={scale.ticks} box={box} tone={tone} xAxis={xAxis} xTitle={xTitle}>
        <Grid ticks={scale.ticks} max={scale.max} box={box} />
        {rects.map((r, i) => (r.height > 0 ? <rect key={bars[i].key} class="chart-bar" x={r.x} y={r.y} width={r.width} height={r.height} /> : null))}
      </PlotFrame>
      <div class="visually-hidden">
        <table aria-labelledby={captionId}>
          <thead><tr><th scope="col">{rowHeading}</th><th scope="col">{unit}</th></tr></thead>
          <tbody>
            {bars.map((b) => (
              <tr key={b.key}><th scope="row">{b.fullLabel}</th><td>{tableNumber(b.value)}</td></tr>
            ))}
          </tbody>
        </table>
      </div>
    </figure>
  );
}
