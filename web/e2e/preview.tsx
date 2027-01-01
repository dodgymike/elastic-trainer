// e2e-only page: renders Progress (default), History (?view=history), Stats (?view=stats) or ExerciseDetail
// (?view=exercise&id=<exerciseId>) with a fixture chosen by ?fixture=<name>. Built only by `vite build --mode e2e`.
import { render } from "preact";
import "../src/theme/tokens.css";
import "../src/styles.css";
import { Tabs } from "../src/components/Tabs";
import { Progress } from "../src/views/Progress";
import { History } from "../src/views/History";
import { Stats } from "../src/views/Stats";
import { ExerciseDetail } from "../src/views/ExerciseDetail";
import { FIXTURES, FIXTURE_NOW, FIXTURE_TIME_ZONE } from "./progress-fixtures";
import { HISTORY_FIXTURES } from "./history-fixtures";
import { STATS_FIXTURES } from "./stats-fixtures";

const q = new URLSearchParams(window.location.search);
const name = q.get("fixture") ?? "";
const view = q.get("view") ?? "progress";
const has = (o: object) => Object.prototype.hasOwnProperty.call(o, name);
const fixture = has(FIXTURES) ? FIXTURES[name] : undefined;
const historyFixture = has(HISTORY_FIXTURES) ? HISTORY_FIXTURES[name] : undefined;
const stats = has(STATS_FIXTURES) ? STATS_FIXTURES[name] : undefined;

function Body() {
  if (view === "history" && historyFixture)
    return <History {...historyFixture} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} onLoadMore={() => undefined} />;
  if (view === "stats" && stats) return <Stats {...stats} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} />;
  if (view === "exercise" && stats) return <ExerciseDetail {...stats} exerciseId={q.get("id") ?? ""} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} />;
  if (view === "progress" && fixture) return <Progress {...fixture} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} />;
  const names = view === "progress" ? FIXTURES : view === "history" ? HISTORY_FIXTURES : STATS_FIXTURES;
  return <p>Unknown fixture. Use ?fixture= one of: {Object.keys(names).join(", ")}</p>;
}

render(
  <div class="shell">
    <header class="top">
      <h1 class="brand">Elastic Trainer</h1>
      <Tabs current={view === "progress" ? "progress" : view === "history" ? "history" : "stats"} />
    </header>
    <main class="content">
      <Body />
    </main>
  </div>,
  document.getElementById("app")!,
);
