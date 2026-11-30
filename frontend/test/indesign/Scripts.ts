import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { runInContext, type Context } from "node:vm";

export function runScripts(context: Context, files: readonly string[]): void {
  for (const file of files) {
    const path = resolve(import.meta.dirname, "../../../scripts/indesign", file);
    runInContext(readFileSync(path, "utf8"), context, { filename: `${pathToFileURL(path).href}#extendscript` });
  }
}
