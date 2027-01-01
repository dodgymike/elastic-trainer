// e2e-only page: renders Progress (or History with ?view=history) with a fixture chosen by ?fixture=<name>. Built only by `vite build --mode e2e`.
import { render } from "preact";
import "../src/theme/tokens.css";
import "../src/styles.css";
import { Tabs } from "../src/components/Tabs";
import { Progress } from "../src/views/Progress";
import { History } from "../src/views/History";
import { FIXTURES, FIXTURE_NOW, FIXTURE_TIME_ZONE } from "./progress-fixtures";
import { HISTORY_FIXTURES } from "./history-fixtures";

const query = new URLSearchParams(window.location.search);
const name = query.get("fixture") ?? "";
const isHistory = query.get("view") === "history";
const has = (o: object, k: string) => Object.prototype.hasOwnProperty.call(o, k);
const fixture = !isHistory && has(FIXTURES, name) ? FIXTURES[name] : undefined;
const historyFixture = isHistory && has(HISTORY_FIXTURES, name) ? HISTORY_FIXTURES[name] : undefined;

render(
  <div class="shell">
    <header class="top">
      <h1 class="brand">Elastic Trainer</h1>
      <Tabs current={isHistory ? "history" : "progress"} />
    </header>
    <main class="content">
      {historyFixture ? (
        <History {...historyFixture} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} onLoadMore={() => undefined} />
      ) : fixture ? (
        <Progress {...fixture} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} />
      ) : (
        <p>Unknown fixture. Use ?fixture= one of: {Object.keys(isHistory ? HISTORY_FIXTURES : FIXTURES).join(", ")}</p>
      )}
    </main>
  </div>,
  document.getElementById("app")!,
);
