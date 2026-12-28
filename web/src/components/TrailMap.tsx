import { PAGE_H, PAGE_W, TREES, allDays, dayState, firstOpen, markerRadius, positions } from "./trailLayout";
import type { DayPos, TrailProgramme } from "./trailLayout";

/** Weeks 1-4 have their own colour and shape (WeekStyle.kt); later weeks get a neutral hexagon. */
const SHAPES = ["circle", "square", "diamond", "triangle"] as const;
type Shape = (typeof SHAPES)[number] | "hexagon";
const shapeOf = (week: number): Shape => SHAPES[week] ?? "hexagon";
const weekClass = (week: number) => (week < 4 ? `wk-${week + 1}` : "wk-n");

const STATE_TEXT = { Done: "Done", Rest: "Rest day", NotDone: "Not done yet" } as const;
/** The rider's day on the web is the next one to do, not "today"; no prefix once every day is done. */
const NEXT_TEXT = { Rest: "Next up, rest day", NotDone: "Next up" } as const;

const f = (n: number) => Math.round(n * 100) / 100;
const pts = (v: number[]) => {
  const out: string[] = [];
  for (let i = 0; i < v.length; i += 2) out.push(`${f(v[i])},${f(v[i + 1])}`);
  return out.join(" ");
};

// Scenery polygons in page units, as TrailMap.kt.
const ICE = pts([0, 400, 60, 270, 120, 300, 330, 60, 455, 205, 540, 180, 620, 330, 620, 430, 0, 430]);
const SNOW = pts([0, 430, 45, 330, 120, 215, 178, 98, 250, 72, 330, 12, 385, 62, 448, 100, 520, 205, 600, 330, 620, 430]);
const SHADE = pts([330, 12, 385, 62, 448, 100, 520, 205, 600, 330, 620, 430, 470, 430, 410, 250, 372, 150]);

function shape(kind: Shape, cx: number, cy: number, r: number, cls: string) {
  switch (kind) {
    case "circle":
      return <circle class={cls} cx={f(cx)} cy={f(cy)} r={f(r)} />;
    case "square":
      return <rect class={cls} x={f(cx - r * 0.9)} y={f(cy - r * 0.9)} width={f(r * 1.8)} height={f(r * 1.8)} />;
    case "diamond":
      return <polygon class={cls} points={pts([cx, cy - r * 1.2, cx + r * 1.2, cy, cx, cy + r * 1.2, cx - r * 1.2, cy])} />;
    case "triangle":
      return <polygon class={cls} points={pts([cx, cy - r * 1.15, cx + r * 1.15, cy + r * 0.95, cx - r * 1.15, cy + r * 0.95])} />;
    case "hexagon":
      return (
        <polygon
          class={cls}
          points={pts([cx, cy - r * 1.1, cx + r, cy - r * 0.55, cx + r, cy + r * 0.55, cx, cy + r * 1.1, cx - r, cy + r * 0.55, cx - r, cy - r * 0.55])}
        />
      );
  }
}

/** The snowboarder standing above the rider's day, facing the way that week's traverse runs. */
function Rider({ p, radius }: { p: DayPos; radius: number }) {
  const cx = p.x * PAGE_W;
  const cy = p.y * PAGE_H;
  const dir = p.week % 2 === 1 ? -1 : 1;
  const r = (x: number, y: number) => `${f(cx + dir * x)},${f(cy + y - radius - 4)}`;
  const board = `M${r(-15, -3)} Q${r(-12, 0)} ${r(-8, 0)} L${r(8, 0)} Q${r(12, 0)} ${r(15, -3)}`;
  const body = `M${r(-6, -3)} L${r(-3, -11)} L${r(5, -10)} L${r(6, -3)} M${r(-1, -11)} L${r(1, -23)} M${r(-11, -19)} L${r(1, -22)} L${r(12, -17)}`;
  const [hx, hy] = r(2, -30).split(",");
  return (
    <g class="trail-rider">
      <path class="trail-rider-halo" d={board} />
      <path class="trail-rider-halo" d={body} />
      <circle class="trail-rider-halo-head" cx={hx} cy={hy} r="7.5" />
      <path class="trail-rider-line" d={board} />
      <path class="trail-rider-line" d={body} />
      <circle class="trail-rider-head" cx={hx} cy={hy} r="5" />
    </g>
  );
}

/**
 * The app's trail map in SVG: one traverse per week, one marker per day. Done days are filled with the week colour
 * and a tick; the rider stands on the first day not done. Read-only. Scales to its width through the viewBox.
 */
export function TrailMap({ programme, done }: { programme: TrailProgramme; done: ReadonlySet<number> }) {
  const pos = positions(programme);
  const radius = markerRadius(programme);
  const days = allDays(programme);
  const rest = new Set(days.filter((d) => d.restDay).map((d) => d.index));
  const rider = firstOpen(programme, done);
  const riderPos = rider === null ? undefined : pos.find((p) => p.index === rider);
  const doneCount = days.filter((d) => done.has(d.index)).length;
  const label = `Trail map, ${doneCount} of ${days.length} days done`;

  const byWeek = new Map<number, DayPos[]>();
  for (const p of pos) byWeek.set(p.week, [...(byWeek.get(p.week) ?? []), p]);
  const weeks = [...byWeek.keys()].sort((a, b) => a - b);
  const at = (p: DayPos) => [p.x * PAGE_W, p.y * PAGE_H] as const;

  return (
    <div class="trail">
      <svg class="trail-map" viewBox={`0 0 ${PAGE_W} ${PAGE_H}`} role="img" aria-label={label} focusable="false">
        <polygon class="trail-ice" points={ICE} />
        <polygon class="trail-snow" points={SNOW} />
        <polygon class="trail-shade" points={SHADE} />
        {TREES.map(([x, y]) => (
          <polygon key={`${x},${y}`} class="trail-pine" points={pts([x, y - 26, x + 9, y, x - 9, y])} />
        ))}
        {weeks.map((w) => {
          const row = byWeek.get(w)!;
          const next = byWeek.get(w + 1);
          const line = row.map((p, i) => `${i === 0 ? "M" : "L"}${f(at(p)[0])},${f(at(p)[1])}`).join(" ");
          let link: string | null = null;
          if (next && row.length > 0 && next.length > 0) {
            const [ax, ay] = at(row[row.length - 1]);
            const [bx, by] = at(next[0]);
            const d = w % 2 === 1 ? -1 : 1;
            link = `M${f(ax)},${f(ay)} C${f(ax + d * 62)},${f(ay + 14)} ${f(bx + d * 62)},${f(by - 14)} ${f(bx)},${f(by)}`;
          }
          return (
            <g key={w} class={weekClass(w)}>
              <path class="trail-line" d={line} />
              {link && <path class="trail-link" d={link} />}
            </g>
          );
        })}
        {pos.map((p) => {
          const [cx, cy] = at(p);
          const isDone = done.has(p.index);
          const k = radius;
          return (
            <g key={p.index} class={weekClass(p.week) + (isDone ? " is-done" : "")}>
              {shape(shapeOf(p.week), cx, cy, k, "trail-marker")}
              {isDone && (
                <path
                  class="trail-tick"
                  d={`M${f(cx - 0.45 * k)},${f(cy)} L${f(cx - 0.1 * k)},${f(cy + 0.35 * k)} L${f(cx + 0.55 * k)},${f(cy - 0.4 * k)}`}
                />
              )}
            </g>
          );
        })}
        {riderPos && <Rider p={riderPos} radius={radius} />}
      </svg>
      <ul class="visually-hidden" aria-label="Days, week by week">
        {weeks.map((w) => {
          const row = byWeek.get(w)!;
          const n = row.filter((p) => done.has(p.index)).length;
          return (
            <li key={w}>
              Week {w + 1}: {n} of {row.length} days done
              <ul>
                {row.map((p) => {
                  const state = dayState(done.has(p.index), rest.has(p.index));
                  const text = p.index === rider && state !== "Done" ? NEXT_TEXT[state] : STATE_TEXT[state];
                  return (
                    <li key={p.index}>
                      Week {w + 1}, day {p.dayInWeek + 1}: {text}
                    </li>
                  );
                })}
              </ul>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
