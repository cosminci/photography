import { readFileSync } from "node:fs";
import { requireImagePin, parseImagePins } from "./images";

/** Base images and shared constants for the pipeline. */
const IMAGES = parseImagePins(
  readFileSync(new URL("../images/Dockerfile", import.meta.url), "utf8"),
);
export const JDK_IMAGE = requireImagePin(IMAGES, "jdk");
export const NODE_IMAGE = requireImagePin(IMAGES, "node");
export const PYTHON_IMAGE = requireImagePin(IMAGES, "python");
export const ALPINE_IMAGE = requireImagePin(IMAGES, "alpine");
export const GIT_IMAGE = requireImagePin(IMAGES, "git");
export const SHELLCHECK_IMAGE = requireImagePin(IMAGES, "shellcheck");
export const ACTIONLINT_IMAGE = requireImagePin(IMAGES, "actionlint");
export const TARGET_PLATFORM = "linux/amd64";
export const GHCR_REPOSITORY = "ghcr.io/cosminci/album-layout-studio";
export const GHCR_USER = "cosminci";
export const SOURCE_URL = "https://github.com/cosminci/photography";

/** Trees the pipeline never needs; `.git` remains available for affected-path selection. */
export const WORKSPACE_IGNORE = [
  "**/node_modules",
  "**/target",
  "**/dist",
  "**/.bsp",
  "**/.scala-build",
  ".dagger/sdk",
  ".agent-work",
  ".local",
  "**/__pycache__",
];
