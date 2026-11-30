# Photography operations

## Run locally

Install the [contributor toolchain](../CONTRIBUTING.md#setup) and configure noninteractive SSH access to the NAS. Run from the repository root:

```sh
python3 scripts/local.py
```

Each launch copies the most recent verified Album Layout Studio checkpoint into a new local database and thumbnail directory. When the launcher stops, it discards the local edits.

If the launcher cannot restore a checkpoint, it does not start the app. The launcher does not write to the NAS and does not use the live database.

| Variable | Changes | Default |
| --- | --- | --- |
| `PHOTOGRAPHY_NAS_HOST` | SSH destination | `root@192.168.1.3` |
| `PHOTOGRAPHY_NAS_BACKUPS` | NAS backup directory | `/mnt/user/cache-backup` |
| `PHOTOGRAPHY_PHOTO_ROOT` | Original-photo mount | `/Volumes/media/photos/Travel` |

The launcher sets the SQLite and thumbnail paths to the restored copy.

If a different service uses the backend or frontend port, set `PHOTOGRAPHY_PORT` or `PHOTOGRAPHY_FRONTEND_PORT` before startup. Before you open the workspace, wait until the launcher reports the two URLs as available.

Press Ctrl+C to stop; the launcher stops its own process groups. For a startup failure, examine the reported prerequisite, port or backend error; do not stop other processes or delete kept state.

## Frontend configuration

The default limit of browser-local history is 10 entries. To change it, set `VITE_BOOK_HISTORY_LIMIT` to a positive safe integer before you start the development server or build the assets.

To change the limit in a deployment, build the assets again.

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

Keep the listener on a trusted network or behind an authenticated reverse proxy; the application does not have user authentication.

[Application configuration](../backend/src/main/resources/application.conf) owns environment variables and their default values. Set `PHOTOGRAPHY_HOST`/`PHOTOGRAPHY_PORT` for the listener and `PHOTOGRAPHY_THUMBNAIL_QUALITY` for preview quality; invalid configuration stops startup.

Keep [OpenAPI headers and cache policies](http-api.openapi.json) through proxies and disable SSE buffering. Keep event connections open; transport keepalives do not extend editing leases.

## Editing access and recovery

If a tab is blocked because a different tab has the binding, close the active tab and let the automatic binding retry occur. After a browser crash, wait for access expiry.

Clearing the remembered browser identity does not release the binding; do not use it for that purpose.

After a backend restart or access loss, do these steps:

1. Reconnect.
2. Read the saved state again.
3. Examine the kept drafts before you send them again.

[Mutation authority](design.md#protected-mutation-admission) gives access lifetimes; [presentation recovery](design.md#presentation-at-the-backend-boundary) gives the rules for drafts.

## Readiness, logs and metrics

```mermaid
flowchart LR
  Migrate["Migrate SQLite"] -->|Success| Recover["Resolve unfinished photo writes"]
  Migrate -->|Failure| Stop["Abort startup without an HTTP listener"]
  Recover -->|Failure| Stop
  Recover -->|Success| Serve["Serve HTTP"]
```

[Write recovery](design.md#thumbnail-publication-and-recovery).

Send `GET /health` to check HTTP readiness. The response shows that startup is complete and that the service is reachable; it does not show continuous database or storage health.

Record backend startup and failure logs with the local terminal or NAS supervisor. When you examine failures, keep application errors with migration and database-pool logs.

The photo refresh icon shows when chapter processing is queued or active. The backend logs import failures.

No metrics exporter, dashboard or alert rules are configured. Set up host checks for process availability, health responses and free space on the data/thumbnail volumes.

## Recovery and maintenance

To make a checkpoint, do these steps:

1. Pause automatic replacement and stop the only backend. Make sure that no process continues to use its database.
2. Back up the data directory, its SQLite sidecars and the thumbnails that the data refers to in one checkpoint. Include the image version or digest and deployment configuration.
3. Before you start the backend again or update it, make sure that the two directories are in the checkpoint.

Keep the original photos in a different backup.

For a startup failure, keep the logs and the database/thumbnail pair from that failure before you change them. Migration, configuration and permission failures do not authorize you to delete state or seed again.

A previous image version does not undo migrations. Restoring a previous checkpoint can cause the loss of the edits after it; get authorization for that loss.

Do not use a restored checkpoint with journals that show more recent saved work.

To restore, keep the backend stopped and automatic replacement paused, then do these steps:

1. Select a compatible image and a checkpoint that is compatible with it.
2. Restore the two directories from the checkpoint and make sure that the backend can access them.
3. Start the selected image.
4. Before you enable automatic replacement again, check readiness, saved albums and thumbnail delivery.

After a restart, use Refresh to continue the source enumeration that stopped. For a scheduling failure after a chapter save, start processing again; do not make the saved chapter again.

If a disposable development database is checksum-incompatible, select a new database path or make again only the disposable database that someone identified clearly.

Before you replace kept spike data, NAS state or original photographs, get the authorization of their owner.

Before the first deployment, schema/data changes can update the initial migrations with migrated repository-seam evidence.

After deployment, keep the applied migrations and add versioned changes with upgrade evidence. Kept spike data is not disposable only because production has not started.

## Print handoff

1. After editing stops, export the saved book.
2. Open the empty Saal InDesign template.
3. Run [place-spreads.jsx](../scripts/indesign/place-spreads.jsx) or [place-cover.jsx](../scripts/indesign/place-cover.jsx) with the same exported JSON. InDesign finds the local print resources.
