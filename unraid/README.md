# Album Layout Studio on Unraid

Use this runbook for authorized publication, reinstallation and updates. [Service operations](../specs/operational.md#run-on-the-nas) owns the deployment diagram, network/storage policy and recovery procedure.

Set `NAS` to the NAS SSH destination and `APP` to the listener URL from the [template](album-layout-studio.xml) before running the commands below.

## Publish

Only trusted maintainers dispatch [publish](../.github/workflows/release.yml) from **main**: it runs repository code with `contents: write` and `packages: write`, using the ephemeral Actions token, never NAS credentials.

The workflow verifies the source, publishes a timestamped image and creates its matching annotated `v` Git tag. It owns the exact gates, registry checks and tagging.

The GHCR package must be **public** for anonymous NAS and WUD pulls. New GHCR packages start private, whatever the repository visibility. If public-visibility verification stops tagging after a successful publication, make the package public in its GitHub settings, verify an anonymous pull, then recover the tag below. Never republish or replace an existing image version.

If publication succeeds but tag creation or push fails:

1. Record the version, digest and revision from the workflow.
2. Confirm the published image's `org.opencontainers.image.revision` label equals the built main revision, and that the tag is absent.
3. Set `VERSION` to the published version and `VERIFIED_REVISION` to that full commit SHA, then tag **that exact commit** with the personal signing identity:

```sh
git fetch origin main --tags
git tag -a "v$VERSION" "$VERIFIED_REVISION" -m "Album Layout Studio $VERSION"
git push origin "refs/tags/v$VERSION"
```

## Install

Read the [template](album-layout-studio.xml) and [runtime Dockerfile](../containers/photography/Dockerfile) first. Get explicit authorization, and preserve the existing `layout-tool` container, other appdata, originals and other applications' credentials.

1. Create only the approved data and thumbnail directories, writable by the runtime identity. Verify that identity can read and traverse the originals and every chapter subdirectory; share ACL inheritance alone does not prove container access. Fix gaps with narrowly scoped permissions.
2. Confirm the version is anonymously pullable from GHCR; public images need no Docker login or WUD registry credentials.
3. Copy `unraid/album-layout-studio.xml` to `/boot/config/plugins/dockerMan/templates-user/my-album-layout-studio.xml`. In the Docker page, replace `REPLACE_WITH_PUBLISHED_VERSION` with a published version and confirm read-only originals and both writable mounts. After saving, confirm the template still has its restart policy, log limits and WUD labels.
4. Arrange [stopped-state checkpoints](../specs/operational.md#recovery-and-maintenance) before allowing unattended replacement; WUD labels do not create backups.
5. Apply once, then run the checks below.

```sh
ssh "$NAS" 'docker exec album-layout-studio id'
ssh "$NAS" 'docker inspect album-layout-studio --format "{{json .Mounts}}"'
curl -fsS "$APP/health"
```

Expect the template's identity and mount modes, and health `{"status":"ok"}`. Then open the UI from LAN and Tailscale and check saved albums, photo processing and thumbnail delivery.

Keep the browser origin stable: remembered identity and local drafts belong to it. Apply the [network/proxy requirements](../specs/operational.md#run-on-the-nas) before exposing the listener.

## Update

WUD's Docker trigger owns replacement timing; the template's labels select eligible versions. Confirm WUD also keeps the chosen version in the saved Unraid template, so a later Apply does not revert it.

1. Complete the [backup procedure](../specs/operational.md#recovery-and-maintenance). Without unattended backup coordination, keep replacement paused until the checkpoint exists.
2. After replacement, rerun the install checks.
3. Follow [editing recovery](../specs/operational.md#editing-access-and-recovery) for open browsers.

## Diagnose or recover

```sh
ssh "$NAS" 'docker logs --tail 200 album-layout-studio'
```

Keep this output with the installed image version and runtime inspection. Use [service recovery](../specs/operational.md#recovery-and-maintenance) to restore state.
