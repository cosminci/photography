# Photography design

## Backend responsibilities

```mermaid
flowchart TB
  Client["Browser / API clients"] --> HTTP["HTTP adapters"]
  subgraph Backend["Backend"]
    subgraph Core["Domain and application"]
      Access["Editing admission"]
      Book["Book usecases"]
      Photos["Photo processing"]
      Ports["Ports"]
      Access -->|Protected commands| Book
      Book -->|Chapter sources| Photos
      Book & Photos --> Ports
    end
    HTTP -->|Reads and independent commands| Book
    HTTP --> Access
    Ports --> Adapters["SQLite / file / image adapters"]
  end
  Adapters --> State[("Saved book, catalogs and write intents")]
  Adapters --> Thumbnails[("Derived thumbnails")]
  Originals[("Independent original-photo archive")] -->|Read only| Adapters
```

[External protocols and formats](contracts.md).

## Book ownership

```mermaid
flowchart TB
  Album["Album"] --> Opening["Synopsis opening"]
  Album --> Cover["Cover"]
  Album --> Chapters["Ordered chapters"]
  Chapters --> ChapterOpening["Chapter opening"]
  Chapters --> Spreads["Ordered photo spreads"]
  Chapters --> Collection["Chapter photo collection<br/>Photo identity and caption"]
  ChapterOpening & Spreads -->|Place from own chapter; do not own| Collection
  Opening & Cover -->|Place from any chapter; do not own| Collection
  Catalogs["Shared template, camera and lens catalogs"] -->|Referenced by identity| Chapters & Spreads
```

- A photo occupies at most one placement across the interior and Cover. Removing a placement or spread never deletes the photo or its caption.
- Catalogs outlive albums: an edit must preserve every saved selection, and a referenced entry cannot be deleted.

## Layout geometry

```mermaid
flowchart LR
  Count["Interior spread count"] & Specifications["Print specifications"] & Spine["Spine owner"] --> Frames["Cover frames"]
  Frames & Transforms["Saved photo transforms"] --> Editor["Editor"] & Reader["Reader"] & Export["InDesign export"]
```

- Interior changes resize the Cover. Editor, Reader and export derive geometry from the same saved frames and transforms.
- Bleed changes frame edges, not template geometry or placement identities.

## Chapter source changes

```mermaid
sequenceDiagram
  participant Caller
  participant Chapters as Chapter usecase
  participant Saved as SQLite
  participant Import as Import coordinator
  Caller->>Chapters: Create or update chapter
  Note over Chapters,Saved: Shared mutation coordination
  Chapters->>Saved: Commit chapter<br/>Source replacement also records retirements<br/>and removes old photo references
  opt Acknowledgement lost
    Chapters->>Saved: Reread to resolve the outcome
  end
  break Commit failed or still unresolved
    opt Source change outcome uncertain
      Chapters->>Import: Suspend chapter import
    end
    Chapters-->>Caller: Failed
  end
  Note over Chapters,Import: Coordination released
  opt New or changed source
    Chapters->>Import: Schedule current source generation
  end
  Chapters-->>Caller: Saved + scheduling outcome
```

- A scheduling failure does not undo the saved chapter.
- Chapter metadata and gear selection commit separately; a partial save keeps the completed owner.

## Protected mutation admission

```mermaid
sequenceDiagram
  participant Caller
  participant Access as Editing admission
  participant Authority as Sessions and grants<br/>in memory
  participant Owner as Owning usecase
  Caller->>Access: Command + connection / grant
  Note over Access,Owner: One shared mutex spans admission and write
  Access->>Authority: Validate connection and target grant
  alt Rejected, blocked or affected target unreadable
    Access-->>Caller: Outcome<br/>Mutation not invoked
  else Admitted
    Access->>Owner: Apply and commit
    Owner-->>Access: Outcome
    Access-->>Caller: Outcome
  end
```

- A browser profile edits through one tab; a session owns at most one spread or the whole Cover. Other sessions keep read access and cannot force a takeover.
- Session, tab binding and target grant expire independently: unbinding a tab ends neither the session nor its grant, and releasing a target does not end the session.
- Authority is volatile: a backend restart clears sessions and grants, never saved books. [OpenAPI](http-api.openapi.json) owns binding, lease and renewal rules.
- Edits inside a spread or Cover and destructive spread changes need that target's grant. Metadata, catalogs and nondestructive insertion or reordering do not.
- A failed read of affected targets is a failure, never an empty set.
- Original-file reading and image generation stay outside the mutex.

## Photo processing

```mermaid
flowchart TD
  Request["New source or Refresh"] --> Active{"Same chapter/source active?"}
  Active -->|Yes| Join["Join current request"]
  Active -->|No| Queue["Queue a source generation"]
  Queue --> Permit["Single processing permit"]
  Permit --> Discover{"Original discovery complete?"}
  Discover -->|No| Keep["Report issues; keep saved inventory"]
  Discover -->|Yes| Reconcile["Publish new and changed photos<br/>Retire absent photos"]
  Reconcile -.-> Events["Invalidate chapter inventory"]
  Events --> Read["Consumers reread inventory"]
  Superseded["Source superseded"] --> Fence["Fence the old generation; cancel its work"]
```

- Only the current source generation can commit.
- Refresh keeps photo identity and caption. A failed read or generation keeps the previous usable photo.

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
  participant Saved as Saved owners
  participant InDesign
  Caller->>Export: Export album
  Export->>Saved: Read saved records
  alt Blocking issues
    Export-->>Caller: Located issues<br/>No artifact
  else Ready
    Export-->>Caller: Schema-valid JSON with warnings
    Caller->>InDesign: Place with local originals
  end
```

Export reads owners without a shared snapshot and never opens original files. Stop editing before export; InDesign checks originals and print fidelity. [Handoff contract](contracts.md#provided-boundaries).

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

- Older in-flight reads cannot replace acknowledged saved state. Ownership events never grant authority or replay drafts.
- Compensation preserves unrelated saved work and follows regenerated identities; a blocked or uncertain newest action stops traversal.
- Chapter creation and source replacement establish history boundaries; shared-catalog changes remain outside book history.
- Access loss clears history only when a change is unfinished, because that change can be saved without a history record.
