import { fileURLToPath } from "node:url";
import { defineConfig } from "vitest/config";

export default defineConfig({
  resolve: {
    alias: {
      "@dagger.io/dagger": fileURLToPath(new URL("test/fakeDagger.ts", import.meta.url)),
    },
  },
  test: {
    include: ["test/**/*.componentTest.ts"],
    coverage: {
      provider: "v8",
      include: ["src/**/*.ts"],
      thresholds: {
        statements: 100,
        branches: 100,
        functions: 100,
        lines: 100,
      },
    },
  },
});
