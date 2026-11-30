# Photography design

## Backend responsibilities

```mermaid
flowchart TB
  Client["Browser presentation / API clients"] --> HTTP["HTTP adapters"]
  subgraph Backend["Backend"]
    subgraph Core["Domain and application"]
      Book["Book usecases<br/>Lifecycle / content<br/>Interior / Cover<br/>Gear selection / catalogs<br/>Saved-book export"]
      Access["Editing admission"]
      Photos["Photo processing<br/>Import / reconciliation<br/>Write recovery"]
      Repositories["Repository ports"]
      OriginalsPort["Original-photo port"]
      GeneratorPort["Thumbnail-generation port"]
      ThumbnailsPort["Thumbnail-storage port"]
      Access -->|Protected commands| Book
      Book -->|Chapter sources| Photos
      Book & Photos --> Repositories
      Photos --> OriginalsPort & GeneratorPort & ThumbnailsPort
    end
    HTTP -->|Book operations| Book
    HTTP -->|Metadata, membership and catalogs| Repositories
    HTTP -->|Read derived thumbnails| ThumbnailsPort
    HTTP --> Access
    Repositories --> SQLite["SQLite adapters"]
    OriginalsPort --> Files["Original-file adapter"]
    GeneratorPort --> Codec["JPEG / EXIF / ImageIO adapter"]
    ThumbnailsPort --> Media["Managed-file adapter"]
  end
  SQLite --> State[("Saved book, catalogs and write intents")]
  Files --> Originals[("Independent original-photo archive")]
  Media --> Thumbnails[("Derived thumbnails")]
```

[External protocols and formats](contracts.md).

HTTP adapters use read-only ports for saved data and thumbnail delivery when no application policy applies. Usecases own book changes and decisions, and editing admission controls access to workspace writes.

## Book model

```mermaid
flowchart TB
  Album["Album<br/>Year, title, synopsis, authors"] --> Opening["Synopsis opening"]
  Album --> Cover["Cover<br/>Front, back and spine owner"]
  Album --> Chapters["Ordered chapters<br/>Destination, period, description, source and gear selection"]
  Chapters --> ChapterOpening["Chapter opening"]
  Chapters --> Spreads["Ordered photo spreads"]
  Chapters --> Collection["Chapter photo collection<br/>Photo identity, source metadata and caption"]
  Opening & ChapterOpening & Spreads --> Interior["Interior placements<br/>Photo reference, transform and caption position"]
  Cover --> Exterior["Cover placements<br/>Photo reference and transform"]
  Interior & Exterior -->|Reference; do not own| Collection
  Templates["Context-specific template catalog"] -->|Geometry| Opening & ChapterOpening & Spreads
  Cameras["Shared camera catalog"] -->|Selected by identity| Chapters
  Lenses["Shared lens catalog"] -->|Selected by identity| Chapters
```

**Invariants**

- Album years are unique and cannot change; author selections are not empty and supply Cover credits.
- The type of each chapter is Home or vacation. An album has a maximum of one Home.
- The Home period is the full year of its album; Home stays the last chapter and cannot change its type.
- A source folder belongs to a maximum of one chapter in an album.
- The interior starts with Synopsis, then chapter blocks. You cannot delete a chapter opening or move it behind photo spreads.
- The interior contains a maximum of 65 spreads; this number does not include Cover.
- Chapter placements use that chapter's collection; Synopsis and Cover can use the album collection. A photo can be in only one placement in the interior and Cover together.
- Removing a photo spread releases placements without deleting collection photos or photo-owned captions.
- The camera lifecycle and the lens lifecycle are isolated from each other. Catalog edits must keep each saved selection that they change, and you cannot delete entries that have references.

## Layout geometry

```mermaid
flowchart TD
  Count["Actual interior spread count"] --> Cover["Cover sizing"]
  Specifications["Saved print specifications"] --> Cover
  Spine["Saved spine owner"] --> Cover
  Cover --> Frames["Front/back frames; spine included in its owner's frame"]
  Bleed["Enable spread-wide bleed"] --> Full{"Full-height outer photo?"}
  Full -->|Yes| Three["Full-height photos bleed top, bottom and outward; opposite stack stays inset"]
  Full -->|No| Stacks["Outer stacks bleed outward together"]
  Three & Stacks --> Inner["Inner slots remain inset"]
```

**Invariants**

- Bleed changes edges, not template geometry or placement identities; mixed saved directions stay readable without automatic normalization.
- Cover sizing, editor and Reader use the same saved transforms and authoritative frames.

## Chapter planning and source changes

```mermaid
sequenceDiagram
  participant Caller
  participant Metadata as Chapter metadata usecase
  participant Planning as Chapter planning
  participant Saved as Repository ports<br/>SQLite
  participant Import as Import coordinator
  Caller->>Metadata: Create or update chapter
  Note over Metadata,Saved: Shared mutation coordination
  Metadata->>Saved: Read album year, chapters<br/>and interior count
  Metadata->>Planning: Validate metadata<br/>Plan chronological order<br/>and opening
  alt Invalid plan or unavailable state
    Metadata-->>Caller: Rejected / missing / failed<br/>No planned write
  else Valid plan
    Metadata->>Saved: Commit chapter and order
    opt Replacing source
      Note over Metadata,Saved: Same transaction:<br/>record retirements and remove old photo references
    end
    Saved-->>Metadata: Commit outcome
    opt Update acknowledgement fails
      Metadata->>Saved: Resolve against current<br/>metadata and order
    end
    break Unresolved source-change commit
      Metadata->>Import: Suspend chapter import
      Metadata-->>Caller: Failed
    end
    break Failed / missing commit
      Metadata-->>Caller: Failed / missing<br/>No new work launched
    end
    opt New or changed source
      Metadata->>Import: Prepare current<br/>source generation
    end
    Note over Metadata,Import: Launch after metadata coordination ends
    opt New or changed source
      Metadata->>Import: Clean retirements<br/>Attempt prepared work
    end
    Metadata-->>Caller: Created / updated<br/>+ scheduling outcome
  end
```

**Invariants**

- A scheduling failure does not undo a committed chapter. A source that did not change schedules no import; Refresh schedules processing and does not write chapter metadata again.
- Chapter metadata and gear selection have different commits; if only one save completes, the owner of that save keeps its change.
- Before reordering replaces a chapter sequence, it compares the sequence that the caller saw with current membership. A stale sequence cannot overwrite a more recent sequence.
- Template changes and deletion of photo spreads with placed photos must have confirmation before they release placements.

## Protected mutation admission

```mermaid
sequenceDiagram
  participant Caller
  participant Access as Editing admission
  participant Authority as Sessions and grants
  participant Owner as Owning usecase
  participant Saved as Repository / SQLite
  Caller->>Access: Target-bound command<br/>+ connection / grant
  Note over Access,Saved: Shared mutex spans admission / operation<br/>Every outcome releases it
  Access->>Authority: Validate live connection
  break Invalid connection
    Access-->>Caller: Reject<br/>Do not invoke mutation
  end
  opt Target follows current opening or placed photo
    Access->>Saved: Read current affected relationships
    break Missing relationship or read failure
      Access-->>Caller: Missing / failed<br/>Do not invoke mutation
    end
  end
  Access->>Authority: Check caller grant<br/>and conflicting ownership
  alt Stale grant or another owner
    Access-->>Caller: Reject<br/>Do not invoke mutation
  else Admitted
    Access->>Owner: Apply business operation
    Owner->>Saved: Commit validated<br/>owned change
    Saved-->>Owner: Result / commit uncertainty
    Owner-->>Access: Operation outcome
    Access-->>Caller: Outcome
  end
```

**Invariants**

- One browser profile binds one application tab; one session owns a maximum of one interior spread or the full Cover. Other sessions keep saved-state reads and cannot remove ownership from the owner.
- Session liveness, exact-generation tab binding and target grants have different lifetimes. Unbinding does not end a live session/grant; target release does not end the session.
- Accepted heartbeats extend the session lease, and accepted target renewals extend the grant lease. Rejected requests do not extend a lease.
- A backend restart clears the authority that is only in memory, not saved books or remembered browser identity.
- Editing admission owns the shared mutation lock through the write. An admitted operation must not get the lock again.
- Synopsis, chapter-opening description, placed-photo caption, placement edits, bleed, spine ownership and template changes must have the authority of the current target. Spread removal checks the related locks and rejects ownership by a different editor.
- A target lock is not necessary for album title, chapter name, countries, dates, source, gear, authors and nondestructive insertion or reordering.
- A relationship acquisition error is a failure, not an empty set of relationships. A write that admission accepted while authority was live can finish after expiry; a subsequent acquisition sees the completed write.
- Original-file reading and image generation are not in the shared mutation interval.

If the user is not in Reader and opens a spread or Cover, the editor automatically sends a request for its edit lock. Until the server grants ownership, the canvas stays read-only and the spread toolbar disables its edit controls.

When the editor gets a lock again, it does not send the kept drafts.

## Photo processing

```mermaid
flowchart TD
  Request["New source or Refresh"] --> Active{"Same chapter/source already active?"}
  Active -->|Yes| Reuse["Reuse current request; no duplicate worker"]
  Active -->|No| Queue["Queue a new source generation"]
  Queue --> Permit["Acquire the single processing permit"]
  Permit --> Discover{"Original discovery complete?"}
  Discover -->|No| Failure["Report issues; retain saved inventory"]
  Discover -->|Yes| Reconcile["Read originals, generate previews<br/>and publish complete photos"]
  Reconcile --> Retire["Retire absent photos<br/>Record intent and remove references atomically"]
  Retire --> Finished["Finish with processing / cleanup outcomes"]
  Failure & Finished --> Release["Release acquired processing permit"]
  Reconcile & Retire -.-> Events["Invalidate chapter inventory"]
  Events --> Read["Consumers read authoritative inventory"]
  Superseded["Source superseded"] --> Fence["Fence old generation's database mutations; cancel old work"]
  Fence --> Release
```

**Invariants**

- Only the current source generation can publish a coordinated database mutation.
- When Refresh replaces the metadata/thumbnail of a photo, it keeps the photo identity and authored caption. A read or generation failure for one photo keeps the previous usable photo.
- If the photo hash and selected thumbnail quality do not change, processing uses the current thumbnail again.

While import is queued or active, the photo browser shows Refresh as busy. The inventory shows if import is active; it does not show a percentage of the import that is complete.

The browser does not show usual import diagnostics. After an inventory read failure, Refresh can read the inventory again.

## Thumbnail publication and recovery

```mermaid
sequenceDiagram
  participant Photos as Photo<br/>reconciliation
  participant Saved as Photo repository<br/>SQLite
  participant Media as Thumbnail storage
  participant Recovery as Write recovery
  Photos->>Saved: Record publication intent<br/>before writing media
  alt Evidence cannot be recorded
    Saved-->>Photos: Fail without<br/>writing thumbnail
  else Durable intent exists
    Photos->>Media: Store thumbnail at fresh location
    alt Thumbnail stored
      Photos->>Saved: Publish photo metadata<br/>and new thumbnail reference
    else Storage failed
      Note over Photos,Saved: Retain old committed photo reference
    end
    Photos->>Recovery: Resolve intent after success or failure
    Recovery->>Saved: Read actual committed thumbnail references
    alt Reference read fails
      Recovery-->>Photos: Report issue and retain unfinished intent
    else References acquired
      Recovery->>Media: Remove unreferenced new<br/>and previous locations
      alt Cleanup fails
        Recovery-->>Photos: Report issue and retain unfinished intent
      else Cleanup succeeds
        Recovery->>Saved: Attempt intent completion<br/>Retain evidence on failure
      end
    end
  end
  Note over Saved,Recovery: Retirement uses the same reference-based cleanup
```

[Operator recovery](operational.md#recovery-and-maintenance).

## Saved-book export

```mermaid
sequenceDiagram
  participant Caller
  participant Export as Book export
  participant Saved as Saved book snapshot
  participant Handoff as InDesign handoff
  participant InDesign
  Caller->>Export: Export album
  Export->>Saved: Read album/chapter metadata<br/>composition / Cover<br/>gear / photo records in one transaction
  Saved-->>Export: Saved facts
  break Missing or incoherent owners / opening order
    Export-->>Caller: Not found / failed<br/>No partial handoff
  end
  Export->>Export: Keep referenced photos<br/>Check readiness
  Export->>Handoff: Encode saved content and frames
  break Invalid projection
    Export-->>Caller: Failed<br/>No partial handoff
  end
  alt Blocking issues
    Export-->>Caller: Located issues<br/>No artifact
  else No blocking issues
    Export->>Handoff: Validate JSON against the handoff schema
    alt Invalid schema
      Export-->>Caller: Failed<br/>No artifact
    else Valid schema
      Export-->>Caller: Ready JSON handoff
      Caller->>InDesign: Open handoff with local originals
      InDesign->>InDesign: Compose print output
    end
  end
```

[Handoff contract](contracts.md#provided-boundaries).

**Invariants**

- Empty Synopsis, chapter descriptions or photo slots are blocking issues for export; empty photo captions are permitted.
- An effective resolution below 300 DPI causes a warning, not a blocking issue.
- Export reads one transactional snapshot of saved facts and does not read original files. InDesign checks original availability and the print fidelity of the result.

## Presentation at the backend boundary

```mermaid
flowchart LR
  Backend["Edits / Undo / Redo<br/>via existing backend commands"] --> Outcome{"Write outcome"}
  Outcome -->|Acknowledged| Read["Read affected saved state"]
  Read -->|Available| Views["Catalog, editor and Reader projections"]
  Read -->|Unavailable| Retry["Retry reads, not the mutation"]
  Outcome -->|Rejected| Draft["Retain recoverable draft"]
  Outcome -->|Uncertain| Reconcile["Reconcile before another write attempt"]
  Invalidations["Inventory / ownership invalidations"] --> Read
```

**Invariants**

- An in-flight read that started before a write was acknowledged cannot replace the saved state of that write. Ownership and reconnection events do not grant authority and do not automatically send drafts again.
- Navigation and Reader keep browser history; album exit, reload or an unplanned access loss ends it.
- Compensation keeps saved work that is not related and follows regenerated identities. If compensation stops before it completes, it keeps the completed steps; a blocked or uncertain most recent action stops traversal.
- Chapter creation and source replacement make history boundaries; shared-catalog changes stay out of book history.
