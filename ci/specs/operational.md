# Dagger operations

Run from the repository root with the [contributor toolchain](../../CONTRIBUTING.md#setup) installed and Docker available. Checks use isolated container state; it is not necessary for the service and NAS to operate.

## Select and check

Commit the candidate and fetch the comparison branch before selective verification. Selection compares committed HEAD with the merge-base, not local edits.

```sh
git fetch origin main
dagger call changed --base=origin/main
dagger call verify --base=origin/main
```

Use `dagger call verify --all` to check all components without Git selection. For a single gate, use `dagger call backend-check`, `dagger call frontend-check`, `dagger call pipeline-check` or `dagger call local-setup-check`; [design](design.md#selection-and-execution) gives their different scope.

These commands do not replace the shared host checks required for publication; use [contribution validation](../../CONTRIBUTING.md#validation) for that entrypoint.

## Local-setup check

`local-setup-check` lints and type-checks `scripts/*.py` with ruff and strict mypy. Then it runs the script tests with coverage.py with a 100% branch threshold.

It also runs shellcheck on the Bash entrypoints and actionlint on the workflows and their `run:` blocks. [Python configuration](../pyproject.toml) holds the rules and their exclusions; [requirements](../requirements.txt) pins the tools.

## Pinned versions

[Image pins](../../.dagger/images/Dockerfile) give all container images a tag and digest; module load rejects an unpinned image. Dependabot updates image pins, Python tools, npm and sbt dependencies, and the actions used by workflows and local actions.

Dependabot cannot update `.mise.toml` or the Dagger version. Update them by hand: change `engineVersion` in `dagger.json` and `dagger` in `.mise.toml` together.

A script test fails when they are different. Workflows read Node.js from `.mise.toml` and Dagger from `dagger.json`.

## Engine storage

```mermaid
flowchart LR
  Entry["Verification / release"] --> Engine["Volume-backed engine<br/>Require OverlayFS"]
  Engine --> Cleanup["Remove engine and volume on exit"]
```

For direct commands, use `bash scripts/with_dagger_engine dagger ...`. An explicit verification runner stays operator-managed.

Dagger uses a 20 GB GC target, not a hard quota for active builds. The volume and required OverlayFS prevent full-filesystem snapshot copies.

SIGKILL or Docker failure can stop the removal of resources. Examine containers labelled `dagger.ephemeral=true` and their attached volumes before removing idle resources; do not remove an active invocation of a different caller.

## Actions cache

`build.yml` verifies affected PR components and runs full verification on main pushes or manual dispatch. Set the manual `cache` input to false for an uncached comparison.

Dispatch `verify-main.yml` from `main` for full verification that restores the trusted cache without saving a new snapshot. Publication also restores without saving.

```mermaid
flowchart LR
  Actions["Repository Actions cache"] -->|Restore| Snapshot["Runner temporary snapshot"]
  Snapshot -->|Import| Session["Single Dagger session:<br/>verify, then export"]
  Session -->|Successful snapshot| Snapshot
  Snapshot -->|Save within budget| Actions
```

The snapshot keeps dependency downloads and compiler state for coverage builds. It does not contain generated SDKs or engine layers.

Verification runs all backend tests again and measures coverage from that run. Release compilation stays uninstrumented and isolated.

Each snapshot has a 1.5 GB limit; the workflow writes a warning for a larger snapshot and does not save it. All generations share GitHub's free default [10 GB repository allowance](https://docs.github.com/en/actions/concepts/workflows-and-actions/dependency-caching#usage-limits-and-eviction-policy), with native LRU eviction and seven-day idle expiry without paid storage.

Keys contain OS, architecture, month, toolchain/build definitions, dependency locks and commit SHA. No fallback goes across monthly or dependency generations, so earlier versions are not restored and expire.

Native PR scope isolates untrusted saves from main. Concurrent saves with the same key use the first upload that completes.

## Build without publishing

```sh
dagger call build --version=dev export --path=.agent-work/photography-dev.tar
```

The output is a Docker-loadable image archive. The [runtime Dockerfile](../../containers/photography/Dockerfile) owns its packaging; [delivery ownership](design.md#image-delivery) gives the prerequisites.

## Find the cause of failures

Keep the failing stage's output and candidate/baseline revisions. Dagger logs distinguish tool failures from engine/container setup failures; correct the problem at that boundary without bypassing the gate.

If the selection is not correct, examine `git merge-base origin/main HEAD` and `git diff --name-only origin/main...HEAD` before you change the mapping. Missing ancestry can start the fallback of the direct Git adapter; fetch the correct baseline and run the check again.

If container Git commands cannot resolve a linked worktree's external metadata, use a full clone containing the same committed candidate and baseline. Do not change the initial worktree; changing the source container does not authorize skipping verification.
