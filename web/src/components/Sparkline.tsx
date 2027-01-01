// Hand-written SVG trend lines: a small sparkline for lists and a larger trend chart with axes.
import { Grid, PlotFrame, clean, maxClean, niceScale, valueY, xLabelClass } from "./BarChart";
import type { ChartBox } from "./BarChart";

export interface Point {
  x: number;
  y: number;
}

/** Sparkline points across w x h with `pad` inside, scaled min..max; a flat series sits mid-height. */
export function sparkPoints(values: readonly number[], w: number, h: number, pad = 2): Point[] {
  const n = values.length;
  if (n === 0) return [];
  const vs = values.map(clean);
  let lo = vs[0];
  for (const v of vs) if (v < lo) lo = v;
  const span = maxClean(vs) - lo;
  return vs.map((v, i) => ({
    x: n === 1 ? w / 2 : pad + (i * (w - 2 * pad)) / (n - 1),
    y: span > 0 && Number.isFinite(span) ? pad + (1 - (v - lo) / span) * (h - 2 * pad) : h / 2,
  }));
}

/** Trend chart points on a 0..max value axis, evenly spaced in time order; one point sits in the middle. */
export function trendPoints(values: readonly number[], max: number, box: ChartBox): Point[] {
  const n = values.length;
  const plotW = box.width - box.left - box.right;
  return values.map((v, i) => ({
    x: n === 1 ? box.left + plotW / 2 : box.left + (i * plotW) / (n - 1),
    y: valueY(v, max, box),
  }));
}

/** Which dates label a trend's x axis: first and last, plus the middle one when it sits exactly halfway (odd n). */
export function axisIndexes(n: number): number[] {
  if (n <= 0) return [];
  if (n === 1) return [0];
  if (n % 2 === 1 && n >= 3) return [0, (n - 1) / 2, n - 1];
  return [0, n - 1];
}

const r2 = (v: number) => Math.round(v * 100) / 100;
/** An SVG `points` attribute. */
export const pointsAttr = (pts: readonly Point[]): string => pts.map((p) => `${r2(p.x)},${r2(p.y)}`).join(" ");

const SPARK_W = 96;
const SPARK_H = 28;

/** A small trend line. With `label` it is an image of that name; without, it is decoration (say the trend elsewhere). */
export function Sparkline({ values, label, tone = "training" }: { values: readonly number[]; label?: string; tone?: "training" | "after-run" }) {
  const pts = sparkPoints(values, SPARK_W, SPARK_H, 3);
  const last = pts[pts.length - 1];
  const deco = label === undefined;
  return (
    <svg class={`sparkline chart-${tone}`} viewBox={`0 0 ${SPARK_W} ${SPARK_H}`}
      role={deco ? undefined : "img"} aria-label={label} aria-hidden={deco ? "true" : undefined} focusable="false">
      {pts.length > 1 && <polyline class="chart-line" points={pointsAttr(pts)} />}
      {last && <circle class="chart-dot" cx={r2(last.x)} cy={r2(last.y)} r={3} />}
    </svg>
  );
}

export interface TrendDatum {
  key: string;
  /** Short axis label, e.g. "21 Dec". */
  label: string;
  value: number;
}

/** The plot only: the axis text sits around it in HTML (PlotFrame). */
export const TREND_BOX: ChartBox = { width: 480, height: 220, top: 0, right: 0, bottom: 0, left: 0 };

/** A larger line chart from 0 with value and date axes; points are spaced by order, not time. Hidden from screen readers: pair it with a table. */
export function TrendChart({ caption, unit, data, tone = "training" }: { caption: string; unit: string; data: readonly TrendDatum[]; tone?: "training" | "after-run" }) {
  const box = TREND_BOX;
  const scale = niceScale(maxClean(data.map((d) => d.value)));
  const pts = trendPoints(data.map((d) => d.value), scale.max, box);
  const n = pts.length;
  const xAxis = (
    <div class={n === 1 ? "chart-x chart-x-trend chart-x-single" : "chart-x chart-x-trend"}>
      {axisIndexes(n).map((i, rank, all) => <span key={data[i].key} class={xLabelClass(rank, all.length)}>{data[i].label}</span>)}
    </div>
  );
  return (
    <figure class="chart chart-wide">
      <figcaption class="chart-caption">{caption}</figcaption>
      <PlotFrame unit={unit} ticks={scale.ticks} box={box} tone={tone} xAxis={xAxis}>
        <Grid ticks={scale.ticks} max={scale.max} box={box} />
        {n > 1 && <polyline class="chart-line" points={pointsAttr(pts)} />}
        {/* Zero-length round-capped lines, so the dots stay round when the plot stretches. */}
        {n <= 40 && pts.map((p, i) => <line key={data[i].key} class="chart-point" x1={r2(p.x)} y1={r2(p.y)} x2={r2(p.x)} y2={r2(p.y)} />)}
      </PlotFrame>
      <p class="chart-note">One dot per session, oldest on the left. Dots are evenly spaced, not by date.</p>
    </figure>
  );
}
