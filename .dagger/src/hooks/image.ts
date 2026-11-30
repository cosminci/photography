import * as Dagger from "@dagger.io/dagger";
import { SOURCE_URL, TARGET_PLATFORM } from "../buildEnv";
import { stageBackend } from "./backend";

export interface ImageLabels {
  readonly version: string;
  readonly revision: string;
  readonly created: string;
}

export function buildRuntimeImage(source: Dagger.Directory, labels: ImageLabels): Dagger.Container {
  return Dagger.dag
    .directory()
    .withDirectory("app", stageBackend(source))
    .withFile("Dockerfile", source.file("containers/photography/Dockerfile"))
    .dockerBuild({ platform: TARGET_PLATFORM as Dagger.Platform })
    .withLabel("org.opencontainers.image.title", "album-layout-studio")
    .withLabel("org.opencontainers.image.description", "Photography Album Layout Studio")
    .withLabel("org.opencontainers.image.version", labels.version)
    .withLabel("org.opencontainers.image.revision", labels.revision)
    .withLabel("org.opencontainers.image.created", labels.created)
    .withLabel("org.opencontainers.image.source", SOURCE_URL);
}
