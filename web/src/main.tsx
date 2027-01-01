import { render } from "preact";
import "./theme/tokens.css";
import "./styles.css";
import { App } from "./App";

render(<App />, document.getElementById("app")!);
