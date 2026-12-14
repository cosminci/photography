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

## Risks that need different test boundaries

- Component tests prove coordination: admission, fencing, lease races, scheduling and publication order.
- Seams prove what substitutes cannot: credential translation, stream finalization, SQLite commit and rollback, durable file writes.
- Test failed readback and uncertain commit separately. [Presentation recovery](design.md#presentation-at-the-backend-boundary) depends on the distinction.

## Consumer checks and validation

Real-browser checks establish native selection and focus, profile and tab isolation, socket cancellation, and draft and history recovery. The [InDesign handoff](operational.md#print-handoff) checks actual originals, page geometry, and final composition.
