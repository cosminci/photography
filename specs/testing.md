# Photography testing

## Evidence boundaries

```mermaid
flowchart LR
  subgraph Component["Component tests"]
    Domain["Pure book, layout and gear rules"]
    Usecase["Owning usecase's public operations"] --> Peers["Substituted ports / collaborators"]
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

- Component tests prove coordination: admission, fencing, lease races, scheduling and publication order.
- Seams prove what substitutes cannot: credential translation, stream finalization, SQLite commit and rollback, durable file writes.
- The architecture suite guards dependency direction and keeps adapter families independent. It leaves library choices and package internals to their owners.
- Arrange failed, missing, rejected and uncertain outcomes separately. An acknowledged write followed by a failed read is a different scenario from a write whose commit outcome is unknown.
- Use a read reply that distinguishes the requested identity when forwarding is part of the contract. The outward result then proves which identity reached the dependency without a read-call log.

## Nomenclature

The [shared engineering workflow](../.agents/skills/agentic-engineering/SKILL.md) owns suite scope and case names. Photography uses `*ComponentTest` and `*SeamIntegrationTest` in Scala, and `.componentTest` and `.seamIntegrationTest` in TypeScript.

## Consumer checks and validation

Browser component tests use rendered accessible controls and real events, with collaborators substituted. Real-browser checks establish native selection/focus, profile/tab isolation, socket cancellation and draft/history recovery; [InDesign handoff](operational.md#print-handoff) checks actual originals, page geometry and final composition.

The [backend build](../backend/build.sbt) and [frontend test configuration](../frontend/vitest.config.ts) own coverage thresholds and exclusions.
