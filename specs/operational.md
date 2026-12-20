# Photography operations

## Run locally

1. Install the [contributor toolchain](../CONTRIBUTING.md#setup) and configure noninteractive SSH access to the NAS.
2. From the repository root, run `python3 scripts/local.py`.
3. Wait for both ready URLs, then open the workspace.
4. Stop with Ctrl+C; the launcher stops only its own process groups.

Every launch copies the newest verified Album Layout Studio checkpoint into a new local database and thumbnail directory. Local edits are discarded when the launcher stops. If it cannot restore a checkpoint, it does not start the app. It never writes to the NAS or uses the live database.

[The launcher](../scripts/local.py) owns its defaults and the environment overrides for the NAS, original photos and ports. On startup failure, fix the reported prerequisite, port or backend error; never stop unrelated processes or delete retained state.

## Frontend configuration

The browser-local history limit is fixed when the frontend is built or served: set `VITE_BOOK_HISTORY_LIMIT` before starting the development server or rebuilding the deployment assets.

## Run on the NAS

```mermaid
flowchart TB
  Maintainer["Maintainer"] -->|Dispatch from main| GitHub["GitHub Actions<br/>Dagger verification + image build"]
  Repository["GitHub repository"] -->|Main source| GitHub
  GitHub -->|Publish verified image| GHCR["GHCR: versioned application image"]
  Repository -->|Copy album-layout-studio.xml| Template
  subgraph NAS["NAS / Unraid"]
    Template["Unraid user template"]
    Template -->|Network, listener and mounts| Backend["One non-root backend<br/>Packaged browser app + API"]
    WUD["Existing WUD watcher + Docker trigger"] -->|Select release and replace| Backend
    Backend -->|Read/write| Database[("SQLite data mount")]
    Backend -->|Read/write| Thumbnails[("Thumbnail mount")]
    Originals[("Original-photo mount")] -->|Read only| Backend
  end
  GHCR -->|Anonymous image pull| Backend
  GHCR -->|Release discovery| WUD
  Browser["Trusted LAN / Tailscale browser"] <-->|HTTP and editing SSE| Backend
```

The [Unraid template](../unraid/album-layout-studio.xml) owns concrete ports, host paths, mount modes and WUD labels; the [runtime Dockerfile](../containers/photography/Dockerfile) owns the process identity and image defaults. Follow the [operator runbook](../unraid/README.md) to publish, install or update.

Keep the SQLite data mount on NAS-local storage; never run live SQLite over a network filesystem.

Keep the listener on a trusted network or behind an authenticated reverse proxy; the application does not provide user authentication.

[Application configuration](../backend/src/main/resources/application.conf) owns environment settings and defaults; invalid configuration stops startup.

Preserve [OpenAPI headers and cache policies](http-api.openapi.json) through proxies and disable SSE buffering. Keep event connections alive; transport keepalives do not renew editing leases.

## Editing access and recovery

- Extra tab blocked: close the active tab; binding retries automatically. After a browser crash, wait for access to expire. Never clear remembered browser identity to release a binding.

- Backend restart or access loss: the browser reconnects and reloads saved state automatically; review retained drafts before resubmitting.

[Mutation authority](design.md#protected-mutation-admission) explains access lifetimes; [presentation recovery](design.md#presentation-at-the-backend-boundary) explains draft handling.

## Readiness, logs and metrics

```mermaid
flowchart LR
  Migrate["Migrate SQLite"] -->|Success| Recover["Resolve unfinished photo writes"]
  Migrate -->|Failure| Stop["Abort startup without an HTTP listener"]
  Recover -->|Failure| Stop
  Recover -->|Success| Serve["Serve HTTP"]
```

[Write recovery](design.md#thumbnail-publication-and-recovery).

Probe `GET /health` for HTTP readiness. This establishes startup completion and reachability, not continuous database or storage health.

The backend writes diagnostics, including import failures, to process output; capture stdout/stderr with the local terminal or NAS supervisor. No metrics or alerts exist; arrange host checks for process availability, health responses and free space on the data and thumbnail volumes.

## Recovery and maintenance

Back up:

1. Pause automatic replacement and stop the backend; confirm no process still uses its database.
2. Copy the data directory, including SQLite sidecars, and the thumbnail directory as one stopped-state checkpoint. Record the image version, digest and deployment configuration; originals have their own backup.
3. Verify both directories are in the checkpoint before restarting or updating.

Restore, with the backend stopped and replacement paused:

1. Select a compatible image and its matching checkpoint.
2. Restore both directories and verify runtime access to them.
3. Start that version and check health, saved albums and thumbnail delivery.
4. Reenable replacement.

- Failed startup: preserve logs and the failed database/thumbnail pair first. Migration, configuration and permission failures never justify deleting state.
- An older image does not reverse migrations. Restoring an earlier checkpoint loses later edits; get authorization first, and never combine it with journals that claim newer work.
- Never edit an applied migration; add a versioned migration with upgrade evidence.
- Interrupted processing after restart, or a scheduling failure after a chapter save: use Refresh. Do not recreate the chapter.

## Print handoff

1. Stop editing, then export the saved book.
2. Open the empty Saal spreads template and run [place-spreads.jsx](../scripts/indesign/place-spreads.jsx) with the exported JSON.
3. Open the empty Saal cover template and run [place-cover.jsx](../scripts/indesign/place-cover.jsx) with the same JSON.
