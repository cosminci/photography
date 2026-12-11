# Contributing

## Setup

1. Install [mise](https://mise.jdx.dev/), sbt, Python 3 and Docker.
2. From the repository root, run `mise install` for the [pinned toolchain](.mise.toml).
3. Enable the pre-push hook, which runs the publication check below on every push:

```sh
git config core.hooksPath .githooks
```

For local application startup and isolated state, use [service operations](specs/operational.md#run-locally).

## Change workflow

Run `bash scripts/workflows context` to resolve the [shared engineering workflow](.agents/skills/agentic-engineering/SKILL.md), including the design principles, coding conventions, and writing rules.

Use the [service specs](specs/) for product intent and the [Dagger specs](ci/specs/) for build behavior.

## Validation

Run the smallest owning component gate while developing; [Dagger operations](ci/specs/operational.md#select-and-check) lists direct commands. Extend the [owning test suite](specs/testing.md#nomenclature) for changed guarantees.

Before publishing, commit the candidate, fetch the target branch and run the shared entrypoint:

```sh
git fetch origin main
bash scripts/verify origin/main
```

Direct Dagger verification omits [the wrapper](scripts/verify)'s host checks. When shared impact is uncertain, also run `dagger call verify --all`.

Preserve signing and repository identity when you publish.
