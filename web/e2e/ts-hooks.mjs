// Lets plain Node 18 run the e2e server's .ts files: `node --import ./e2e/ts-hooks.mjs e2e/serve-dist.ts`.
import { register } from "node:module";

register("./ts-loader.mjs", import.meta.url);
