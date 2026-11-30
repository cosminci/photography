# Photography testing

## Evidence boundaries

```mermaid
flowchart LR
  subgraph Component["Component tests"]
    Usecase["Owning usecase's public operations and domain rules"] --> Peers["Substituted ports / collaborators"]
  end
  subgraph HTTP["HTTP seam integration"]
    Request["Real HTTP request"] --> Adapter["HTTP adapter under test"] --> Stub["Substituted usecase"]
  end
  subgraph Persistence["SQLite seam integration"]
    Repository["Repository adapter under test"] --> Database[("Real migrated SQLite")]
  end
  subgraph Media["File / codec seam integration"]
    Storage["Original / thumbnail / image adapter under test"] --> Resources["Actual files and JPEG representations"]
  end
  Architecture["Architecture checks"] --> Direction["Enforced package and dependency direction"]
```

## Backend evidence requirements

- Session-authority and editing-admission component tests prove admission, fencing and lease races. HTTP seams prove credential translation and stream finalization; SQLite seams prove actual commit/rollback.
- The production route suite checks method registration and editor credentials for published paths. It sends each protected workspace write through live admission and migrated SQLite to find lock re-entry.
- Checked HTTP seams compare accepted inputs and emitted responses with [OpenAPI](http-api.openapi.json). Stream seams validate decoded event data against `x-event-schemas` without draining live streams.
- Route checks send probes for published operations to the production registration. They also compare OpenAPI with the literal route cases in HTTP adapters.
- When the source check rejects duplicates, it identifies wildcard segments as different from typed parameters. Malformed-path handlers can only return 404 and must not hide correct operation probes.
- Import-coordination, photo-reconciliation and write-recovery component tests prove source-generation scheduling, publication sequence and committed-reference cleanup, in that sequence. Seams with actual repository and file adapters prove durable evidence and filesystem guarantees.
- Set up failed, missing, rejected and uncertain outcomes in different scenarios; examine complete results and requested effects. An acknowledged write and then a failed read must have a different scenario from a write with an unknown commit outcome.
- Saved-book export component tests prove acquisition, blocking issues, warnings and schema validity. They use saved records; the consumer checks below must prove local original-file availability and print fidelity.

## Nomenclature

Use the shared test principles and conventions that `bash scripts/workflows context` gives. TypeScript uses `.componentTest` and `.seamIntegrationTest` suffixes for the related suites.

## Consumer checks and validation

Browser component tests use rendered accessible controls and actual events, with replaced collaborators. Checks in an actual browser prove native selection/focus, profile/tab isolation, socket cancellation and draft/history recovery.

[InDesign handoff](operational.md#print-handoff) checks actual originals, page geometry and the composition of the result.

Map changed guarantees to owning scenarios and record results with change evidence. The [backend build](../backend/build.sbt) and [frontend test configuration](../frontend/vitest.config.ts) own coverage thresholds/exclusions; [contribution validation](../CONTRIBUTING.md#validation) owns gate commands, and [Dagger testing](../ci/specs/testing.md) owns verification infrastructure.
