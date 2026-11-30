import type * as Dagger from "@dagger.io/dagger";
import { argument, func, object } from "@dagger.io/dagger";
import { GHCR_REPOSITORY, GHCR_USER, WORKSPACE_IGNORE } from "./buildEnv";
import { buildRuntimeImage } from "./hooks/image";
import { assertReleaseVersion, formatReleaseVersion } from "./version";
import { checkBackend } from "./hooks/backend";
import { checkFrontend } from "./hooks/frontend";
import { checkLocalSetup, checkPipeline } from "./hooks/pipeline";
import * as Git from "./hooks/git";
import * as Selection from "./selection";
import { snapshotCache, restoreCache } from "./hooks/cache";

/** Affected-component CI for the photography repository. */
@object()
export class Photography {
  @func({ cache: "never" })
  async verifyCached(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
    state: Dagger.Directory,
    base = "",
    all = false,
  ): Promise<Dagger.Directory> {
    await restoreCache(state);
    await this.verify(source, base, all);
    return snapshotCache();
  }

  /** Maps changed paths relative to `base` (default: the merge-base with origin/main). */
  @func()
  async changed(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
    base = "",
  ): Promise<string> {
    const components = Selection.listSelectedComponents(
      Selection.selectAffected(
        Selection.parseChangedPaths(await Git.readChangedPaths(source, base)),
      ),
    );
    return components.length === 0 ? "none" : components.join(",");
  }

  /** Runs checks for affected components, or every component when `all` is true. */
  @func()
  async verify(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
    base = "",
    all = false,
  ): Promise<string> {
    const selection = all
      ? ({ kind: "all" } as const)
      : Selection.selectAffected(
          Selection.parseChangedPaths(await Git.readChangedPaths(source, base)),
        );
    const components = Selection.listSelectedComponents(selection);
    const checkedComponents: string[] = [];
    if (components.includes("backend")) {
      await this.backendCheck(source);
      checkedComponents.push("backend");
    }
    if (components.includes("frontend")) {
      await this.frontendCheck(source);
      checkedComponents.push("frontend");
    }
    if (components.includes("pipeline")) {
      await this.pipelineCheck(source);
      await this.localSetupCheck(source);
      checkedComponents.push("pipeline");
    }
    return checkedComponents.length === 0
      ? "verify: nothing affected"
      : `verify: ${checkedComponents.join(", ")} ok`;
  }

  @func()
  backendCheck(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
  ): Promise<string> {
    return checkBackend(source).stdout();
  }

  @func()
  frontendCheck(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
  ): Promise<string> {
    return checkFrontend(source).stdout();
  }

  @func()
  pipelineCheck(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
  ): Promise<string> {
    return checkPipeline(source).stdout();
  }

  @func()
  localSetupCheck(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
  ): Promise<string> {
    return checkLocalSetup(source).stdout();
  }

  @func()
  async build(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
    version = "dev",
  ): Promise<Dagger.Container> {
    return buildRuntimeImage(source, {
      version,
      revision: (await Git.readHeadSha(source)).trim(),
      created: new Date().toISOString(),
    });
  }

  @func({ cache: "never" })
  releaseVersion(): string {
    return formatReleaseVersion(new Date());
  }

  @func({ cache: "never" })
  async publish(
    @argument({ defaultPath: "/", ignore: WORKSPACE_IGNORE }) source: Dagger.Directory,
    tag: string,
    token: Dagger.Secret,
    registryUser = GHCR_USER,
  ): Promise<string> {
    assertReleaseVersion(tag);
    return (await this.build(source, tag))
      .withRegistryAuth("ghcr.io", registryUser, token)
      .publish(`${GHCR_REPOSITORY}:${tag}`);
  }
}
