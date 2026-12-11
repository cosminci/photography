# Photography contracts

## Provided boundaries

| Boundary | Protocol | Definition |
| --- | --- | --- |
| API, editing and photo-event streams, thumbnails | HTTP REST / JSON, SSE, JPEG | [OpenAPI](http-api.openapi.json) |
| Browser app | HTTP | Navigation routes return app HTML. Missing API routes, media and assets return HTTP errors. |
| Readiness | HTTP / JSON: `GET /health` | `200 {"status":"ok"}`; [probe limits](operational.md#readiness-logs-and-metrics) |
| InDesign handoff | JSON | [JSON Schema](../backend/src/main/resources/indesign-book.schema.json) |

## Consumed boundaries

| Dependency | Protocol / format | Constraint |
| --- | --- | --- |
| SQLite | Embedded SQL | [Migrations](../backend/src/main/resources/db/) |
| Originals | Read-only filesystem; JPEG / EXIF | Only files directly in a chapter directory; subdirectories are ignored |
| Thumbnails | Writable filesystem; JPEG | Atomic rename and durable file/directory writes required |
| Browser profile | IndexedDB (identity); localStorage (session), scoped to the origin | Identity-storage failure blocks entry |
