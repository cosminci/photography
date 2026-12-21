# Dagger operations

Run from the repository root with the [contributor toolchain](../../CONTRIBUTING.md#setup) installed and Docker available. Checks use isolated container state; the service and NAS need not be running.

## Select and check

Commit the candidate and fetch the comparison branch before selective verification. Selection compares committed HEAD with the merge-base, not local edits.

```sh
git fetch origin main
dagger call changed --base=origin/main
dagger call verify --base=origin/main
```

Use `dagger call verify --all` to check all components without Git selection. For a single gate, use `dagger call backend-check`, `dagger call frontend-check` or `dagger call pipeline-check`; [design](design.md#selection-and-execution) explains their different scope.

These commands do not replace the shared host checks required for publication; use [contribution validation](../../CONTRIBUTING.md#validation) for that entrypoint.

## Engine storage

```mermaid
flowchart LR
  Entry["Verification / release"] --> Engine["Volume-backed engine<br/>Require OverlayFS"]
  Engine --> Cleanup["Remove engine and volume on exit"]
```

For direct commands, use `bash scripts/with_dagger_engine dagger ...`. An explicit verification runner remains operator-managed.

The engine's GC target is not a hard quota for active builds. The volume and required OverlayFS prevent full-filesystem snapshot copies.

SIGKILL or Docker failure can leave resources behind. Inspect containers labelled `dagger.ephemeral=true` and their attached volumes before removing idle resources; never remove another active invocation.

## Dependency updates

Require `Verify changed components` from GitHub Actions on the default branch. Keep the pinned `dependabot/fetch-metadata` action on the Actions allowlist.

The auto-merge workflow needs `pull_request_target` for a write-capable token and a workflow-scoped Actions policy allowing that event, without actor restrictions. It must not check out or execute PR code.

After changing the workflow or its policy, replay a Dependabot PR event and confirm that an eligible update enables auto-merge. Local checks cannot prove that GitHub accepts the event or grants the required token permissions; major and unclassified updates remain manual.

## Actions cache

Set the manual `cache` input of `build.yml` to false for an uncached comparison.

```mermaid
flowchart LR
  Actions["Repository Actions cache"] -->|Restore| Snapshot["Runner temporary snapshot"]
  Snapshot -->|Import| Session["Single Dagger session:<br/>verify, then export"]
  Session -->|Successful snapshot| Snapshot
  Snapshot -->|Save when the workflow allows| Actions
```

- The cache speeds up builds without weakening proof: verification reruns every backend test and measures coverage from that run. Release compilation stays uninstrumented.
- GitHub's native branch scope isolates untrusted PR saves from main.
- Publication restores only, so a release never writes cache state.
- Keys change with dependency and toolchain generations, without fallback across them, so obsolete generations expire under GitHub's free eviction policy instead of needing paid storage.

## Build without publishing

```sh
dagger call build --version=dev export --path=.agent-work/photography-dev.tar
```

The result is a Docker-loadable image archive. The [runtime Dockerfile](../../containers/photography/Dockerfile) owns its packaging; [delivery ownership](design.md#image-delivery) explains the prerequisites.

## Diagnose failures

Keep the failing stage's output and candidate/baseline revisions. Dagger logs distinguish tool failures from engine/container setup failures; fix that boundary without bypassing the gate.

For unexpected selection, inspect `git merge-base origin/main HEAD` and `git diff --name-only origin/main...HEAD` before blaming the mapping. Missing ancestry can trigger the direct Git adapter's fallback; fetch the intended baseline and rerun.

If container Git commands cannot resolve a linked worktree's external metadata, use a full clone containing the same committed candidate and baseline. Keep the original worktree intact; changing the source container does not authorize skipping verification.
