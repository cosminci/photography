import * as Dagger from "@dagger.io/dagger";
import { TARGET_PLATFORM } from "../buildEnv";
import { buildFrontend } from "./frontend";
import { mountBackendCaches } from "./cache";

function buildSbtContainer(source: Dagger.Directory, platform?: Dagger.Platform): Dagger.Container {
  const backend = source.directory("backend");
  return Dagger.dag
    .directory()
    .withDirectory(".", backend, { include: ["Dockerfile", "project/build.properties"] })
    .withNewFile("Dockerfile.dockerignore", "")
    .withNewFile(".dockerignore", "")
    .dockerBuild({ platform })
    .withDirectory("/frontend/dist", buildFrontend(source))
    .withDirectory("/work", backend)
    .withWorkdir("/work");
}

export function stageBackend(source: Dagger.Directory): Dagger.Directory {
  return mountBackendCaches(buildSbtContainer(source, TARGET_PLATFORM as Dagger.Platform))
    .withExec([
      "sbt",
      "--server",
      "-batch",
      "-Dsbt.server.autostart=false",
      "-Dsbt.color=false",
      "coverageOff; Universal / stage",
    ])
    .directory("/work/target/universal/stage");
}

export function checkBackend(source: Dagger.Directory): Dagger.Container {
  return mountBackendCaches(buildSbtContainer(source), true)
    .withExec(["sh", "-ec", "find target -name 'scoverage.measurements.*' -delete"])
    .withExec([
      "sh",
      "-c",
      `sbt --server -batch -Dsbt.server.autostart=false -Dsbt.color=false 'coverage; testFull; coverageReport; scalafixAll --check; scalafmtCheckAll; scalafmtSbtCheck'
status=$?
if [ "$status" -ne 0 ]; then
  find target -name scoverage.xml -exec grep 'invocation-count="0"' {} +
fi
exit "$status"`,
    ]);
}
