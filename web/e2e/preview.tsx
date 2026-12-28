// e2e-only page: renders the Progress view with a fixture chosen by ?fixture=<name>. Built only by `vite build --mode e2e`.
import { render } from "preact";
import "../src/theme/tokens.css";
import "../src/styles.css";
import { Tabs } from "../src/components/Tabs";
import { Progress } from "../src/views/Progress";
import { FIXTURES, FIXTURE_NOW, FIXTURE_TIME_ZONE } from "./progress-fixtures";

const name = new URLSearchParams(window.location.search).get("fixture") ?? "";
const fixture = Object.prototype.hasOwnProperty.call(FIXTURES, name) ? FIXTURES[name] : undefined;

render(
  <div class="shell">
    <header class="top">
      <h1 class="brand">Elastic Trainer</h1>
      <Tabs current="progress" />
    </header>
    <main class="content">
      {fixture ? (
        <Progress {...fixture} now={FIXTURE_NOW} timeZone={FIXTURE_TIME_ZONE} />
      ) : (
        <p>Unknown fixture. Use ?fixture= one of: {Object.keys(FIXTURES).join(", ")}</p>
      )}
    </main>
  </div>,
  document.getElementById("app")!,
);
