# Contributing

## Setup

Install [mise](https://mise.jdx.dev/), then run `mise install` from the repository root for the [pinned toolchain](.mise.toml). You must also have sbt, Python 3, a Docker engine that operates and, for local startup, npm; Dagger runs component tools in containers.

Enable publication checks one time for each clone:

```sh
git config core.hooksPath .githooks
```

For local application startup and isolated local data, use [service operations](specs/operational.md#run-locally).

If you use Copilot CLI with repository hooks enabled, install Scout and make `scout` available on `PATH`. The repository hooks use it during agent sessions.

## Change workflow

Run `bash scripts/workflows context` to resolve the shared guidance. In the result, the foundations own engineering principles, the conventions and Typelevel profile own coding rules, and the writing skill owns language requirements.

Use the execution guidance from that result for proposals, approvals and reviews. Use the current [service specs](specs/) for service intent and [Dagger specs](ci/specs/) for build behavior.

## Validation

During development, run the smallest owning component gate; [Dagger operations](ci/specs/operational.md#select-and-check) gives the Dagger commands. Extend the [owning test suite](specs/testing.md#nomenclature) for changed guarantees.

Before publishing, commit the candidate, fetch the target branch and run the shared entrypoint:

```sh
git fetch origin main
bash scripts/verify origin/main
```

[The wrapper](scripts/verify) checks changed Markdown, validates the Dagger module on the host and runs selected component gates. Dagger verification without the wrapper does not do those host checks; if you are not sure of the shared effect, also use its all-component mode.

The [pre-push hook](.githooks/pre-push) accepts the outgoing revision only if it is the checked-out HEAD and has no tracked or non-ignored changes. Pushes of feature branches compare with the fetched remote main; an update to the remote main compares with its previous revision.

Keep signing and repository identity when you publish.
