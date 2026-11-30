import { type Container, dag, type Directory } from "@dagger.io/dagger";
import { ACTIONLINT_IMAGE, NODE_IMAGE, PYTHON_IMAGE, SHELLCHECK_IMAGE } from "../buildEnv";

export const SHELL_ENTRYPOINTS = [
  "scripts/verify",
  "scripts/with_dagger_engine",
  "scripts/workflows",
  "scripts/check_release",
  ".githooks/pre-push",
] as const;

export function checkPipeline(source: Directory): Container {
  return dag
    .container()
    .from(NODE_IMAGE)
    .withMountedCache("/root/.npm", dag.cacheVolume("photography-npm"))
    .withDirectory("/ci", source.directory(".dagger"))
    .withWorkdir("/ci")
    .withExec(["npm", "ci", "--no-audit", "--no-fund"])
    .withExec(["npx", "vitest", "run", "--coverage"]);
}

export function checkLocalSetup(source: Directory): Container {
  return dag
    .container()
    .from(PYTHON_IMAGE)
    .withExec(["apt-get", "update", "-qq"])
    .withExec(["apt-get", "install", "-y", "--no-install-recommends", "git", "bash", "jq"])
    .withFile("/ci/requirements.txt", source.file("ci/requirements.txt"))
    .withExec([
      "pip",
      "install",
      "--no-cache-dir",
      "--root-user-action=ignore",
      "-r",
      "/ci/requirements.txt",
    ])
    .withFile(
      "/usr/local/bin/shellcheck",
      dag.container().from(SHELLCHECK_IMAGE).file("/bin/shellcheck"),
    )
    .withFile(
      "/usr/local/bin/actionlint",
      dag.container().from(ACTIONLINT_IMAGE).file("/usr/local/bin/actionlint"),
    )
    .withDirectory("/work/scripts", source.directory("scripts"))
    .withDirectory("/work/ci", source.directory("ci"))
    .withDirectory("/work/.githooks", source.directory(".githooks"))
    .withDirectory("/work/.github", source.directory(".github"))
    .withFile("/work/.mise.toml", source.file(".mise.toml"))
    .withFile("/work/dagger.json", source.file("dagger.json"))
    .withDirectory(
      "/work/.agents/skills/agentic-engineering/scripts",
      source.directory(".agents/skills/agentic-engineering/scripts"),
    )
    .withWorkdir("/work")
    .withExec(["ruff", "check", "--config", "ci/pyproject.toml", "scripts"])
    .withExec(["mypy", "--config-file", "ci/pyproject.toml", "scripts"])
    .withExec([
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
    ])
    .withExec(["coverage", "report", "--rcfile", "ci/pyproject.toml"])
    .withExec(["shellcheck", ...SHELL_ENTRYPOINTS])
    .withExec(["sh", "-c", "actionlint .github/workflows/*.yml"]);
}
