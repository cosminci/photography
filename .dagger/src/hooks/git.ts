import { type Container, dag, type Directory } from "@dagger.io/dagger";
import { GIT_IMAGE } from "../buildEnv";

function buildGitContainer(source: Directory): Container {
  return dag.container().from(GIT_IMAGE).withMountedDirectory("/repo", source).withWorkdir("/repo");
}

/** `git diff --name-only` between HEAD and the base (default: merge-base with origin/main, with
 * fallbacks so it still works on a shallow or single-commit history).
 */
export async function readChangedPaths(source: Directory, base: string): Promise<string> {
  const ref = base === "" ? "origin/main" : base;
  const script =
    'git diff --name-only "$(git merge-base "$1" HEAD 2>/dev/null || git rev-list --max-parents=0 HEAD | tail -1)" HEAD';
  return buildGitContainer(source).withExec(["sh", "-c", script, "sh", ref]).stdout();
}

export async function readHeadSha(source: Directory): Promise<string> {
  return buildGitContainer(source).withExec(["git", "rev-parse", "HEAD"]).stdout();
}
