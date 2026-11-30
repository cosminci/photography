# Album Layout Studio on Unraid

Use this runbook for approved publication, Unraid installation and update tasks. [Service operations](../specs/operational.md#run-on-the-nas) owns the deployment diagram, network/storage policy and recovery procedure.

## Publish

Manually dispatch [publish](../.github/workflows/release.yml) from **main**, and let only trusted maintainers dispatch it. Publication runs repository code with `contents: write` and `packages: write`; its credentials are the temporary Actions token, not NAS configuration.

The workflow checks the source, publishes a timestamped image and makes the annotated `v` Git tag for that image. [Release workflow](../.github/workflows/release.yml) owns the gates, registry checks and tagging; [image contracts](../ci/specs/contracts.md#consumed-boundaries) give the target platform.

The GHCR package must be **public** for anonymous NAS and WUD pulls. GitHub repository visibility does not set package visibility; new GHCR packages are private by default.

On the first dispatch, publication can complete while the public-visibility check stops release tagging. If this occurs, do these steps:

1. In GitHub, open the album-layout-studio package settings and change its visibility to public.
2. Make sure that anonymous pulls operate correctly.
3. Do the Git tag recovery below. Do not publish again and do not replace the image version that you published.

A previously published package that is not public, or a duplicate image or Git tag, stops publication. Registry lookup errors also stop the workflow; a release completes only with public-package visibility and an anonymous manifest read.

Record the version, digest and revision from the workflow. If publication completes but the workflow does not make or push the tag, do these steps:

1. Examine the `org.opencontainers.image.revision` label of the published image. Make sure that it is equal to the built main revision.
2. Set `VERSION` to the published version and `VERIFIED_REVISION` to the verified full commit SHA.
3. Check the remote tag:

   ```sh
   git ls-remote --exit-code --refs origin "refs/tags/v$VERSION"
   ```

4. Continue only if the lookup exits with status 2 (no tag with that name).
5. With the configured personal signing identity, annotate **that same commit** and push the tag:

   ```sh
   git fetch origin main --tags
   git tag -a "v$VERSION" "$VERIFIED_REVISION" -m "Album Layout Studio $VERSION"
   git push origin "refs/tags/v$VERSION"
   ```

## First installation

Before installation, read the [template](album-layout-studio.xml), which owns network, listener, runtime-mount and WUD settings. Do not change the installed `layout-tool` container, its albums or its originals.

Before production installation, do a smoke deployment on the NAS in isolation:

1. Get authorization for the isolated NAS smoke deployment.
2. Use a temporary container name and disposable data/thumbnail directories, and keep the original-photo mount read-only. Disable WUD monitoring for that temporary container.
3. Check frontend/API delivery, editing SSE, photo processing with the original photos and thumbnail delivery.
4. Restart the container and make sure that the saved state stays available.
5. On the NAS, check runtime UID/GID, mounts and access permissions.
6. Remove only the temporary container and its disposable state.

Then do the production installation:

1. Get a clear installation authorization. Make only the approved photography data/thumbnail directories, and give the Dockerfile's runtime identity write/traverse access to them.
2. Do not change permissions on originals and on other appdata.
3. Make sure that this identity can read/traverse the selected originals and all chapter subdirectories. NAS user-share ACL inheritance alone does not prove container access; repair each access issue with permissions of narrow scope.
4. Make sure that anonymous pulls of the published version from GHCR are possible. For public images, a Docker login and WUD registry credentials are not necessary.
5. Do not remove the NAS credentials or the private GHCR configuration of other applications.
6. Copy `unraid/album-layout-studio.xml` to `/boot/config/plugins/dockerMan/templates-user/my-album-layout-studio.xml` on the approved NAS.
7. On the Docker page, replace `REPLACE_WITH_PUBLISHED_VERSION` with a published timestamped version.
8. Before you click Apply, make sure that the network, port, read-only originals and the two writable mounts are correct.
9. Make sure that the saved template keeps its restart policy, bounded logs and WUD labels.
10. Before you let unattended replacement occur, set up [stopped-state checkpoints](../specs/operational.md#recovery-and-maintenance). Labels do not make backups.
11. Click Apply one time, examine the startup logs, and check the application from LAN and from Tailscale.
12. Before seeding, examine the runtime UID/GID and mounts of the container.

Set `NAS_HOST` to the approved NAS hostname or IP address, without the SSH user. Use the same host for the commands below.

```sh
ssh "root@$NAS_HOST" 'docker exec album-layout-studio id'
ssh "root@$NAS_HOST" 'docker inspect album-layout-studio --format "{{json .Mounts}}"'
curl -fsS "http://$NAS_HOST:10002/health"
```

Compare the runtime identity and mount modes with the template and Dockerfile, and check the [readiness response](../specs/http-api.openapi.json#/paths/~1health/get). Open the UI from LAN and from Tailscale, and make sure that saved album navigation, photo processing and thumbnail delivery operate.

Do not change the browser origin; remembered identity and local drafts use it. Before other hosts can access the listener, apply the service [network/proxy requirements](../specs/operational.md#run-on-the-nas).

## One-time album population

Populate albums only **after** the new app starts and you check its mounts and health. Seeding is a one-time operator task that needs approval; it is not part of startup, a release gate or an update hook.

The saved seed client and its **2020–2026** extension are private local delivery artifacts. They are not in the reviewed repository or the release gates; back them up, but not in Git.

Use new NAS destination plans and journals; do not copy the rehearsal SQLite database or use its IDs/receipts again.

Before you give approval for the client's writes, validate its compatibility with the installed API and schema again. Previous local approvals do not authorize the NAS destination.

The client runtime must find originals at the template's container path; before it runs, give approval for each of its mounts and input plans.

Keep the private inputs and journals out of Git and out of the production image.

An offline seed step must have its own approved runtime, the same read-only originals, access to a local SQLite mount and a stopped backend. Do not operate live SQLite through a network filesystem.

## Updates and authentication

The template's labels enable monitoring by the installed WUD watcher and limit the versions that it can select. WUD's Docker trigger owns replacement timing.

Make sure that the trigger also keeps the selected version in the saved Unraid template. This prevents a subsequent Apply from going back to the previous version.

WUD tag discovery and Docker image pulls have different credential settings. For the verified public album-layout-studio package, the two can be anonymous; other private applications must have their own credentials.

Before each update, complete the service [backup procedure](../specs/operational.md#recovery-and-maintenance). If unattended backup coordination is unavailable, keep album-layout-studio replacement paused until the operator completes that checkpoint.

After replacement, do the installation runtime/health checks again and check saved albums/chapters and thumbnail delivery on LAN and Tailscale. Follow [editing recovery](../specs/operational.md#editing-access-and-recovery) for open browsers.

## Logs and recovery

```sh
ssh "root@$NAS_HOST" 'docker logs --tail 200 album-layout-studio'
```

Keep this output with the installed image version and the runtime inspection results. Use [service recovery](../specs/operational.md#recovery-and-maintenance) to restore state; keep the private seed journals with the related checkpoint.
