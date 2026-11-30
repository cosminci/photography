import { type Container, dag, type Directory } from "@dagger.io/dagger";
import { ALPINE_IMAGE } from "../buildEnv";

const dependencies = [
  ["photography-coursier", "/root/.cache/coursier"],
  ["photography-sbt-boot", "/root/.sbt/boot"],
] as const;

const compiler = [
  ["photography-sbt-actions", "/root/.cache/sbt/v2"],
  ["photography-backend-coverage", "/work/target"],
  ["photography-backend-project", "/work/project/target"],
  ["photography-backend-meta-project", "/work/project/project/target"],
] as const;

const volumes = [...dependencies, ["photography-frontend-npm", "/root/.npm"], ...compiler] as const;

export function mountBackendCaches(
  container: Container,
  shouldMountCompilerCaches = false,
): Container {
  return [...dependencies, ...(shouldMountCompilerCaches ? compiler : [])].reduce(
    (current, [name, path]) => current.withMountedCache(path, dag.cacheVolume(name)),
    container,
  );
}

function createTransferContainer(): Container {
  return volumes.reduce(
    (container, [name]) => container.withMountedCache(`/volumes/${name}`, dag.cacheVolume(name)),
    dag.container().from(ALPINE_IMAGE).withEnvVariable("CACHE_TRANSFER", crypto.randomUUID()),
  );
}

export function restoreCache(source: Directory): Promise<string> {
  return createTransferContainer()
    .withMountedDirectory("/snapshot", source)
    .withExec(["sh", "-ec", "cp -a /snapshot/. /volumes/"])
    .stdout();
}

export function snapshotCache(): Directory {
  return createTransferContainer()
    .withExec(["sh", "-ec", "mkdir /snapshot; cp -a /volumes/. /snapshot/; du -sk /snapshot/*"])
    .directory("/snapshot");
}
