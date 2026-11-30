import type * as Dagger from "@dagger.io/dagger";
import { beforeEach, describe, expect, it } from "vitest";
import { Photography } from "../src";
import { mountBackendCaches, snapshotCache, restoreCache } from "../src/hooks/cache";
import { SHELL_ENTRYPOINTS, checkLocalSetup } from "../src/hooks/pipeline";
import { buildFrontend } from "../src/hooks/frontend";
import { dag, recorder } from "./fakeDagger";

const source = dag as Dagger.Directory;
const container = dag as Dagger.Container;
const secret = dag as Dagger.Secret;
const JDK = "sbtscala/scala-sbt";
const NODE = "node";
const LOCAL_SETUP = ["python", "koalaman/shellcheck", "rhysd/actionlint"];

function listStepArgs(method: string): unknown[][] {
  return recorder.steps.filter((step) => step.method === method).map((step) => [...step.args]);
}

function listPulledImages(): Set<string> {
  return new Set(
    listStepArgs("from")
      .map(([image]) => (image as string).split(":")[0] ?? "")
      .filter((image) => image !== "alpine/git"),
  );
}

function listCacheVolumes(): unknown[] {
  return listStepArgs("cacheVolume").map(([name]) => name);
}

beforeEach(() => {
  recorder.steps = [];
  recorder.stdout = "";
});

describe("pipeline module", () => {
  it.each([
    ["backend/build.sbt", "verify: backend ok", [JDK, NODE]],
    ["frontend/index.html", "verify: frontend ok", [NODE]],
    ["scripts/local.py", "verify: pipeline ok", [NODE, ...LOCAL_SETUP]],
    ["dagger.json", "verify: backend, frontend, pipeline ok", [JDK, NODE, ...LOCAL_SETUP]],
    ["README.md", "verify: nothing affected", []],
  ])("should verify only the components affected by %s", async (path, summary, used) => {
    recorder.stdout = `${path}\n`;

    await expect(new Photography().verify(source, "origin/main")).resolves.toBe(summary);

    expect(listPulledImages()).toEqual(new Set(used));
  });

  it("should verify every component without reading changes when all is requested", async () => {
    await expect(new Photography().verify(source, "", true)).resolves.toBe(
      "verify: backend, frontend, pipeline ok",
    );
  });

  it("should report changed components or none", async () => {
    recorder.stdout = "frontend/a.ts\nscripts/local.py\n";
    await expect(new Photography().changed(source)).resolves.toBe("frontend,pipeline");

    recorder.stdout = "";
    await expect(new Photography().changed(source)).resolves.toBe("none");
  });

  it("should build only from images pinned by digest", async () => {
    recorder.stdout = "abc123\n";
    const module = new Photography();

    await module.verify(source, "", true);
    await module.publish(source, "2026.11.8-T010203", secret);
    await module.verifyCached(source, source);

    expect(listStepArgs("from").length).toBeGreaterThan(0);
    for (const [image] of listStepArgs("from")) {
      expect(image).toMatch(/@sha256:[0-9a-f]{64}$/);
    }
    expect(listStepArgs("withLabel")).toContainEqual([
      "org.opencontainers.image.revision",
      "abc123",
    ]);
    expect(module.releaseVersion()).toMatch(/^\d{4}\.\d{1,2}\.\d{1,2}-T\d{6}$/);
  });

  it("should refuse to publish a mutable tag", async () => {
    await expect(new Photography().publish(source, "latest", secret)).rejects.toThrow(
      "invalid release version: latest",
    );
  });

  it("should run every local setup gate in order", () => {
    checkLocalSetup(source);

    expect(listStepArgs("withExec").slice(2)).toEqual([
      [
        [
          "pip",
          "install",
          "--no-cache-dir",
          "--root-user-action=ignore",
          "-r",
          "/ci/requirements.txt",
        ],
      ],
      [["ruff", "check", "--config", "ci/pyproject.toml", "scripts"]],
      [["mypy", "--config-file", "ci/pyproject.toml", "scripts"]],
      [
        [
          "coverage",
          "run",
          "--rcfile",
          "ci/pyproject.toml",
          "-m",
          "unittest",
          "discover",
          "-s",
          "scripts",
          "-p",
          "test_*.py",
        ],
      ],
      [["coverage", "report", "--rcfile", "ci/pyproject.toml"]],
      [["shellcheck", ...SHELL_ENTRYPOINTS]],
      [["sh", "-c", "actionlint .github/workflows/*.yml"]],
    ]);
  });

  it("should transfer every cache volume the checks mount", async () => {
    mountBackendCaches(container, true);
    buildFrontend(source);
    const mounted = new Set(listCacheVolumes());
    recorder.steps = [];

    await restoreCache(source);
    const restored = new Set(listCacheVolumes());
    recorder.steps = [];
    snapshotCache();

    expect(restored).toEqual(mounted);
    expect(new Set(listCacheVolumes())).toEqual(mounted);
  });

  it("should mount compiler caches only for coverage builds", () => {
    mountBackendCaches(container);
    const dependencies = listCacheVolumes();
    recorder.steps = [];
    mountBackendCaches(container, true);

    expect(listCacheVolumes()).toEqual(expect.arrayContaining(dependencies));
    expect(listCacheVolumes().length).toBeGreaterThan(dependencies.length);
  });
});
