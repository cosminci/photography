import { coverGeometries } from "./CoverGeometry";
import { createRoot, createSignal } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { createPlacementSession, matchesCompletedEdit } from "../../../src/features/albums/workspace/PlacementSession";
import type { CoverSnapshot, PlacementEdit, PlacementSnapshot, SpreadContext, SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import { AlbumRequestError } from "../../../src/features/albums/model/Album";

const initial: SpreadSnapshot = {
  kind: "spread",
  id: "spread",
  layout: {
    kind: "photos_only",
    bleed: { state: "disabled" as const, available: true },
    templateId: "layout",
    slots: [{ id: "s", kind: "photo", x: 0, y: 0, width: 100, height: 100 }],
  },
  placements: [
    { kind: "spread", captionCorner: "top_left", id: "p", slotId: "s", photoId: "photo", transform: { x: 0, y: 0, zoom: 1, mirrored: false } },
  ],
};
const context: SpreadContext = { kind: "spread", id: "spread" };

describe("placement save lifecycle", () => {
  it("should retain an unsaved preview after authority changes", () => {
    const { session, setAuthority } = retainPreview();

    setAuthority(2);

    expect({ retained: session.retained(), error: session.error() }).toEqual({
      retained: true,
      error: expect.stringContaining("Editing ownership changed") as unknown,
    });
  });

  it("should discard a retained preview only by acquiring independent saved photos", async () => {
    const { session, read, edit, setAuthority } = retainPreview();
    setAuthority(2);

    await session.discardRetained();

    expect({
      placements: session.placements(),
      retained: session.retained(),
      navigationReason: session.navigationReason(),
      reads: read.mock.calls,
      edits: edit.mock.calls,
    }).toEqual({ placements: initial.placements, retained: false, navigationReason: undefined, reads: [["album", context]], edits: [] });
  });

  it("should keep a cancelled preview cleared when a queued adjustment is confirmed by recovery", async () => {
    const original = initial.placements[0]?.transform;
    if (original === undefined) throw new Error("Missing framing.");
    const transform = { ...original, x: 2 };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform })) };
    const session = createRoot(() =>
      createPlacementSession(
        { readPlacements: vi.fn().mockResolvedValue(saved), editPlacements: vi.fn().mockRejectedValue(new Error("Lost response")) },
        () => Promise.resolve(),
      ),
    );
    session.selectSpread("album", initial);
    session.complete("p", transform);
    await vi.waitFor(() => {
      expect(session.saving()).toBe(false);
    });
    session.restore("p", original);

    await session.retry();

    expect(session.placements()).toEqual(saved.placements);
    expect(session.navigationReason()).toBeUndefined();
  });

  const unsavedCover: CoverSnapshot = {
    kind: "cover",
    frontSlotId: "front",
    backSlotId: "back",
    pageCount: 30,
    geometry: coverGeometries.front,
    spineOwner: "front",
    placements: [],
  };
  const savedCover: CoverSnapshot = { ...unsavedCover, geometry: coverGeometries.back, spineOwner: "back" };
  const spineChange = { operation: "spineOwner", owner: "back" } as const;
  interface Outcome {
    acknowledge: (value: PlacementSnapshot) => void;
    fail: (failure: Error) => void;
  }

  it.each(
    [
      {
        outcome: "acknowledged",
        settle: (pending: Outcome) => {
          pending.acknowledge(savedCover);
        },
        recover: () => Promise.resolve(),
      },
      {
        outcome: "uncertain",
        settle: (pending: Outcome) => {
          pending.fail(new Error("Lost response"));
        },
        recover: (session: ReturnType<typeof createPlacementSession>) => session.retry(),
      },
    ].flatMap((row) => [
      { ...row, lostAccess: false, revoke: () => Promise.resolve(), completed: [[unsavedCover, savedCover, spineChange]] },
      {
        ...row,
        lostAccess: true,
        revoke: async (setAuthority: (next: number) => void) => {
          setAuthority(2);
          await Promise.resolve();
        },
        completed: [],
      },
    ]),
  )(
    "should fence a reactive placement $outcome after loss=$lostAccess even if authority has rebound",
    async ({ settle, recover, revoke, completed }) => {
      const [authority, setAuthority] = createSignal(1);
      const onCompleted = vi.fn();
      const pending = {} as Outcome;
      const response = new Promise<PlacementSnapshot>((resolve, reject) => {
        pending.acknowledge = resolve;
        pending.fail = reject;
      });
      const session = createRoot(() =>
        createPlacementSession(
          {
            readPlacements: vi.fn().mockResolvedValueOnce(unsavedCover).mockResolvedValue(savedCover),
            editPlacements: vi.fn().mockReturnValue(response),
          },
          () => Promise.resolve(),
          { available: () => true, authority },
          onCompleted,
        ),
      );
      await session.load("album", { kind: "cover" });
      const editing = session.edit(spineChange);
      await revoke(setAuthority);

      settle(pending);
      await editing;
      await recover(session);

      expect(onCompleted.mock.calls).toEqual(completed);
    },
  );

  const unplaced = { ...initial, placements: [] };
  const placement = { operation: "place", photoId: "photo", slotId: "s" } as const;

  it.each([
    { ownership: "retained", lost: 0, completed: [[unplaced, initial, placement]] },
    { ownership: "lost", lost: 1, completed: [] },
  ])("should record a read-confirmed photo placement once only while authority is $ownership", async ({ lost, completed }) => {
    let authority = 1;
    const onCompleted = vi.fn();
    const edit = vi.fn().mockRejectedValue(new Error("Lost response"));
    const session = createRoot(() =>
      createPlacementSession(
        { readPlacements: vi.fn().mockResolvedValue(initial), editPlacements: edit },
        () => Promise.resolve(),
        { available: () => true, authority: () => authority },
        onCompleted,
      ),
    );
    session.selectSpread("album", unplaced);
    await session.edit(placement);
    authority += lost;

    await session.retry();
    await session.retry();

    expect({ edits: edit.mock.calls.length, completed: onCompleted.mock.calls, snapshot: session.snapshot() }).toEqual({
      edits: 1,
      completed,
      snapshot: initial,
    });
  });

  it("should record each completed adjustment separately before collection refresh", async () => {
    const onCompleted = vi.fn();
    const changes = [1, 2, 3].map((x) => ({ x, y: 0, zoom: 2, mirrored: false }));
    let finish!: (value: PlacementSnapshot) => void;
    const pending = new Promise<PlacementSnapshot>((resolve) => (finish = resolve));
    const [firstSaved, secondSaved, thirdSaved] = changes.map((transform) => ({
      ...initial,
      placements: initial.placements.map((row) => ({ ...row, transform })),
    }));
    if (firstSaved === undefined || secondSaved === undefined || thirdSaved === undefined) throw new Error("Missing adjustment acknowledgement");
    const edit = vi.fn().mockReturnValueOnce(pending).mockResolvedValueOnce(secondSaved).mockResolvedValueOnce(thirdSaved);
    const refresh = vi.fn().mockRejectedValue(new Error("Collection unavailable"));
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: edit }, refresh, undefined, onCompleted));
    session.selectSpread("album", initial);

    for (const change of changes) session.complete("p", change);
    finish(firstSaved);
    await vi.waitFor(() => {
      expect(session.saving()).toBe(false);
    });

    expect(onCompleted).toHaveBeenCalledTimes(3);
    expect(edit.mock.calls).toEqual(changes.map((transform) => ["album", context, { operation: "adjust", placementId: "p", transform }]));
    expect(session.snapshot()).toEqual(thirdSaved);
    expect(session.error()).toMatch(/collection could not be refreshed/);
  });

  describe("saved placement acknowledgement matching", () => {
    const missing = { ...initial, placements: [] };
    const cover: CoverSnapshot = {
      kind: "cover",
      frontSlotId: "front",
      backSlotId: "back",
      pageCount: 30,
      geometry: coverGeometries.front,
      spineOwner: "front",
      placements: [],
    };
    const cases: readonly { command: PlacementEdit; saved: PlacementSnapshot; completed: boolean }[] = [
      { command: { operation: "place", photoId: "photo", slotId: "s" }, saved: initial, completed: true },
      { command: { operation: "place", photoId: "other", slotId: "s" }, saved: initial, completed: false },
      { command: { operation: "place", photoId: "photo", slotId: "other" }, saved: initial, completed: false },
      { command: { operation: "bleed", enabled: false }, saved: initial, completed: true },
      { command: { operation: "bleed", enabled: true }, saved: initial, completed: false },
      { command: { operation: "bleed", enabled: true }, saved: cover, completed: false },
      { command: { operation: "spineOwner", owner: "front" }, saved: cover, completed: true },
      { command: { operation: "spineOwner", owner: "back" }, saved: cover, completed: false },
      { command: { operation: "spineOwner", owner: "front" }, saved: initial, completed: false },
      { command: { operation: "remove", placementId: "p" }, saved: missing, completed: true },
      { command: { operation: "remove", placementId: "p" }, saved: initial, completed: false },
      { command: { operation: "move", placementId: "p", slotId: "s" }, saved: initial, completed: true },
      { command: { operation: "move", placementId: "p", slotId: "other" }, saved: initial, completed: false },
      { command: { operation: "move", placementId: "p", slotId: "s" }, saved: missing, completed: false },
      {
        command: { operation: "adjust", placementId: "p", transform: { x: 0, y: 0, zoom: 1, mirrored: false } },
        saved: initial,
        completed: true,
      },
      {
        command: { operation: "adjust", placementId: "p", transform: { x: 0, y: 0, zoom: 1, mirrored: false } },
        saved: missing,
        completed: false,
      },
      { command: { operation: "captionCorner", placementId: "p", captionCorner: "top_left" }, saved: initial, completed: true },
      { command: { operation: "captionCorner", placementId: "p", captionCorner: "bottom_left" }, saved: initial, completed: false },
      { command: { operation: "captionCorner", placementId: "p", captionCorner: "top_left" }, saved: missing, completed: false },
      { command: { operation: "captionCorner", placementId: "p", captionCorner: "top_left" }, saved: cover, completed: false },
    ];

    it.each(cases)("should report completed=$completed for $command.operation against the saved composition", ({ command, saved, completed }) => {
      expect(matchesCompletedEdit(saved, command)).toBe(completed);
    });
  });

  const reconciliations = [
    {
      action: "retry",
      prepare: () => Promise.resolve(),
      reconcile: (session: ReturnType<typeof createPlacementSession>) => session.retry(),
      refreshes: 1,
    },
    {
      action: "apply",
      prepare: async (session: ReturnType<typeof createPlacementSession>, revoke: () => void) => {
        revoke();
        await session.retry();
      },
      reconcile: (session: ReturnType<typeof createPlacementSession>) => session.applyRetained(),
      refreshes: 2,
    },
  ];

  it.each(reconciliations)("should retain drafts when ownership changes during $action reconciliation", async (row) => {
    const { session, edit, transform, revokeWhileReading } = await changeOwnershipDuringReconciliation(row);

    await revokeWhileReading();

    expect({ edits: edit.mock.calls.length, retained: session.retained(), transform: session.placements()[0]?.transform }).toEqual({
      edits: 1,
      retained: true,
      transform,
    });
  });

  it.each(reconciliations)("should apply drafts retained during $action reconciliation", async (row) => {
    const { session, edit, revokeWhileReading } = await changeOwnershipDuringReconciliation(row);
    await revokeWhileReading();

    await session.applyRetained();

    expect({ edits: edit.mock.calls.length, retained: session.retained() }).toEqual({ edits: 2, retained: false });
  });

  it("should stop queued writes after ownership loss and retain the latest draft", async () => {
    const { session, edit, latest, loseOwnership } = stopQueuedWrites();

    await loseOwnership();

    expect({ edits: edit.mock.calls.length, retained: session.retained(), transform: session.placements()[0]?.transform }).toEqual({
      edits: 1,
      retained: true,
      transform: latest,
    });
  });

  it("should not read saved photos while editing is unavailable", async () => {
    const { session, read, loseOwnership } = stopQueuedWrites();
    await loseOwnership();

    await session.applyRetained();

    expect(read).not.toHaveBeenCalled();
  });

  it("should retain drafts when authoritative recovery fails", async () => {
    const { session, edit, reacquire, loseOwnership } = stopQueuedWrites();
    await loseOwnership();
    await session.applyRetained();
    reacquire();

    await session.applyRetained();

    expect({ edits: edit.mock.calls.length, retained: session.retained(), error: session.error() }).toEqual({
      edits: 1,
      retained: true,
      error: expect.stringMatching(/recovery failed/) as unknown,
    });
  });

  it("should apply retained drafts after authoritative recovery succeeds", async () => {
    const { session, edit, latest, reacquire, loseOwnership } = stopQueuedWrites();
    await loseOwnership();
    await session.applyRetained();
    reacquire();
    await session.applyRetained();

    await session.applyRetained();

    expect({ edits: edit.mock.calls.length, retained: session.retained(), transform: session.placements()[0]?.transform }).toEqual({
      edits: 2,
      retained: false,
      transform: latest,
    });
  });

  const pendingPhases = [
    { phase: "loading", start: (session: ReturnType<typeof createPlacementSession>) => session.load("album", context), writes: 0 },
    {
      phase: "saving",
      start: (session: ReturnType<typeof createPlacementSession>) => session.edit({ operation: "remove", placementId: "p" }),
      writes: 1,
    },
  ];

  it.each(pendingPhases)("should not apply or discard retained adjustments while $phase is pending", async ({ start, writes }) => {
    const { session, edit } = startPendingPhase(start);

    await session.applyRetained();
    await session.discardRetained();

    expect(edit).toHaveBeenCalledTimes(writes);
  });

  it.each(pendingPhases)("should leave nothing retained after the pending $phase settles", async ({ start }) => {
    const { session, settle } = startPendingPhase(start);
    await settle();

    await session.applyRetained();

    expect({ retained: session.retained(), error: session.error() }).toEqual({ retained: false, error: undefined });
  });

  it("should retain adjustments without replay after ownership loss, read recovery or reacquisition", async () => {
    const { session, edit, transformed } = await reacquireAfterUncertainAdjustment();

    await session.retry();

    expect({ edits: edit.mock.calls.length, transform: session.placements()[0]?.transform, error: session.error() }).toEqual({
      edits: 1,
      transform: transformed,
      error: expect.stringMatching(/review|ownership/i) as unknown,
    });
  });

  it("should apply adjustments retained across reacquisition", async () => {
    const { session, edit, transformed } = await reacquireAfterUncertainAdjustment();
    await session.retry();
    edit.mockResolvedValue({ ...initial, placements: initial.placements.map((row) => ({ ...row, transform: transformed })) });

    await session.applyRetained();

    expect({ edits: edit.mock.calls.length, error: session.error() }).toEqual({ edits: 2, error: undefined });
  });

  const transformed = { x: 2, y: 3, zoom: 2, mirrored: false };
  const transformedSaved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: transformed })) };
  type Edit = ReturnType<typeof vi.fn>;

  it.each([
    {
      state: "preview",
      refresh: () => Promise.resolve(),
      prepare: (session: ReturnType<typeof createPlacementSession>) => {
        session.preview("p", transformed);
        return Promise.resolve();
      },
      snapshot: initial,
      transform: transformed,
    },
    {
      state: "pending",
      refresh: () => Promise.resolve(),
      prepare: (session: ReturnType<typeof createPlacementSession>) => {
        session.complete("p", transformed);
        return Promise.resolve();
      },
      snapshot: initial,
      transform: transformed,
    },
    {
      state: "uncertain",
      refresh: () => Promise.resolve(),
      prepare: (session: ReturnType<typeof createPlacementSession>, edit: Edit) => {
        edit.mockRejectedValueOnce(new Error("lost acknowledgement"));
        return session.edit({ operation: "remove", placementId: "p" });
      },
      snapshot: initial,
      transform: initial.placements[0]?.transform,
    },
    {
      state: "acknowledged",
      refresh: () => Promise.reject(new Error("offline")),
      prepare: (session: ReturnType<typeof createPlacementSession>, edit: Edit) => {
        edit.mockResolvedValueOnce(transformedSaved);
        return session.edit({ operation: "remove", placementId: "p" });
      },
      snapshot: transformedSaved,
      transform: transformed,
    },
  ])("should retain $state photo state when a workspace read tries to reconcile older content", async ({ refresh, prepare, snapshot, transform }) => {
    const { session, edit } = openWithPendingEdit(refresh);
    await prepare(session, edit);

    session.reconcile({ ...initial, placements: [] });

    expect({ snapshot: session.snapshot(), transform: session.placements()[0]?.transform }).toEqual({ snapshot, transform });
  });

  it("should adopt a workspace read when no photo state is retained", () => {
    const { session } = openWithPendingEdit(() => Promise.resolve());

    session.reconcile(unplaced);

    expect(session.snapshot()).toEqual(unplaced);
  });

  it("should accept a pending save after a workspace read tried to reconcile older content", async () => {
    const { session, refreshInventory, finish } = openWithPendingEdit(() => Promise.resolve());
    session.complete("p", transformed);
    session.reconcile({ ...initial, placements: [] });

    finish(transformedSaved);
    await vi.waitUntil(() => !session.saving());

    expect({ snapshot: session.snapshot(), refreshes: refreshInventory.mock.calls.length }).toEqual({ snapshot: transformedSaved, refreshes: 1 });
  });

  it("should finish a newer adjustment queued during acknowledged saved-content reconciliation", async () => {
    let finish!: () => void;
    const reading = new Promise<void>((resolve) => {
      finish = resolve;
    });
    const first = { x: 1, y: 2, zoom: 2, mirrored: false };
    const latest = { ...first, x: 3 };
    const firstSaved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: first })) };
    const latestSaved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: latest })) };
    const edit = vi.fn().mockResolvedValueOnce(firstSaved).mockResolvedValueOnce(latestSaved);
    const refresh = vi.fn().mockReturnValueOnce(reading).mockResolvedValue(undefined);
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: edit }, refresh));
    session.selectSpread("album", initial);
    session.complete("p", first);
    await vi.waitFor(() => {
      expect(refresh).toHaveBeenCalledOnce();
    });

    session.complete("p", latest);
    finish();
    await vi.waitFor(() => {
      expect(session.saving()).toBe(false);
    });

    expect(session.snapshot()).toEqual(latestSaved);
    expect(session.placements()).toEqual(latestSaved.placements);
    expect(edit).toHaveBeenCalledTimes(2);
    expect(refresh).toHaveBeenCalledTimes(2);
  });

  it("should ignore a late Cover response after navigation uses an already acquired spread", async () => {
    let resolve!: (value: PlacementSnapshot) => void;
    const old = new Promise<PlacementSnapshot>((finish) => {
      resolve = finish;
    });
    const read = vi.fn().mockReturnValue(old);
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: vi.fn() }, vi.fn()));

    const pending = session.load("album", { kind: "cover" });
    session.selectSpread("album", initial);
    resolve({
      kind: "cover",
      frontSlotId: "front",
      backSlotId: "back",
      pageCount: 30,
      geometry: coverGeometries.front,
      spineOwner: "front",
      placements: [],
    });
    await pending;

    expect(session.snapshot()).toEqual(initial);
    expect(session.error()).toBeUndefined();
    expect(session.loading()).toBe(false);
    expect(read).toHaveBeenCalledExactlyOnceWith("album", { kind: "cover" });
  });

  it("should clear stale feedback when an authoritative reload removes the selected part", async () => {
    const clearSelection = vi.fn<() => void>();
    const refresh = () => {
      clearSelection();
      return Promise.resolve();
    };
    const read = vi.fn().mockRejectedValue(new AlbumRequestError(404, "missing"));
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: vi.fn() }, refresh));
    clearSelection.mockImplementation(session.clear);
    await session.load("album", context);

    await session.retry();

    expect(session.error()).toBeUndefined();
    expect(session.navigationReason()).toBeUndefined();
  });
  it.each([
    { status: 404, error: "Saved workspace recovery failed", refreshes: 1 },
    { status: 500, error: "Saved photo recovery failed", refreshes: 0 },
  ])("should keep missing-target recovery explicit for HTTP $status when workspace reload fails", async ({ status, error, refreshes }) => {
    const read = vi.fn().mockRejectedValue(new AlbumRequestError(status, "missing"));
    const refresh = vi.fn().mockRejectedValue(new Error("workspace offline"));
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: vi.fn() }, refresh));
    await session.load("album", context);

    await session.retry();

    expect(session.error()).toContain(error);
    expect(refresh).toHaveBeenCalledTimes(refreshes);
  });

  it("should not mutate or retry before a context has been loaded", async () => {
    const edit = vi.fn();
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: edit }, vi.fn()));

    await session.edit({ operation: "remove", placementId: "p" });
    await session.retry();

    expect(edit).not.toHaveBeenCalled();
  });

  it("should ignore an obsolete read failure after a newer context has loaded", async () => {
    let reject!: (error: Error) => void;
    const old = new Promise<PlacementSnapshot>((_resolve, fail) => {
      reject = fail;
    });
    const cover: CoverSnapshot = {
      kind: "cover",
      frontSlotId: "front",
      backSlotId: "back",
      pageCount: 30,
      geometry: coverGeometries.front,
      spineOwner: "front",
      placements: [],
    };
    const read = vi.fn().mockReturnValueOnce(old).mockResolvedValue(cover);
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: vi.fn() }, vi.fn()));

    const first = session.load("album", context);
    await session.load("album", { kind: "cover" });
    reject(new Error("old"));
    await first;

    expect(session.snapshot()).toEqual(cover);
    expect(session.error()).toBeUndefined();
  });
  it("should serialize completed transforms and keep the latest local preview while the first save is slow", async () => {
    const middle = { x: 1, y: 2, zoom: 2, mirrored: false };
    const latest = { x: 3, y: 4, zoom: 3, mirrored: true };
    const savedMiddle = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: middle })) };
    const savedLatest = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: latest })) };
    let acknowledge!: (value: PlacementSnapshot) => void;
    const first = new Promise<PlacementSnapshot>((resolve) => {
      acknowledge = resolve;
    });
    const edit = vi.fn().mockReturnValueOnce(first).mockResolvedValue(savedLatest);
    const refresh = vi.fn().mockResolvedValue(undefined);
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn().mockResolvedValue(initial), editPlacements: edit }, refresh));
    await session.load("album", context);

    session.complete("p", middle);
    session.complete("p", latest);
    const latestPreviewWhilePending = session.placements()[0]?.transform;
    const writesWhilePending = edit.mock.calls.length;
    acknowledge(savedMiddle);
    await vi.waitUntil(() => !session.saving());

    expect(latestPreviewWhilePending).toEqual(latest);
    expect(writesWhilePending).toBe(1);
    expect(edit).toHaveBeenCalledTimes(2);
    expect(session.placements()).toEqual(savedLatest.placements);
    expect(edit.mock.calls[1]?.[2]).toEqual({ operation: "adjust", placementId: "p", transform: latest });
    expect(refresh).toHaveBeenCalledOnce();
    expect(session.navigationReason()).toBeUndefined();
  });

  it("should retain a failed adjustment, read before retry and avoid replaying an already committed transform", async () => {
    const transform = { x: 1, y: 2, zoom: 2, mirrored: false };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform })) };
    const read = vi.fn().mockResolvedValueOnce(initial).mockRejectedValueOnce(new Error("offline")).mockResolvedValue(saved);
    const edit = vi.fn().mockRejectedValue(new Error("connection lost"));
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: edit }, vi.fn().mockResolvedValue(undefined)));
    await session.load("album", context);

    session.complete("p", transform);
    await vi.waitUntil(() => !session.saving());
    const failedSaveFeedback = session.error();
    await session.retry();
    const previewAfterReadFailure = session.placements()[0]?.transform;
    const readFailureFeedback = session.error();
    await session.retry();

    expect(failedSaveFeedback).toContain("uncertain");
    expect(previewAfterReadFailure).toEqual(transform);
    expect(readFailureFeedback).toContain("recovery failed");
    expect(edit).toHaveBeenCalledTimes(1);
    expect(session.error()).toBeUndefined();
    expect(session.navigationReason()).toBeUndefined();
  });

  const acknowledgedSaves = [
    {
      operation: "composition",
      save: (session: ReturnType<typeof createPlacementSession>) => session.edit({ operation: "place", photoId: "photo", slotId: "s" }),
    },
    {
      operation: "adjustment",
      save: async (session: ReturnType<typeof createPlacementSession>) => {
        session.complete("p", { x: 0, y: 0, zoom: 1, mirrored: false });
        await vi.waitUntil(() => !session.saving());
      },
    },
  ];
  const newer = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: { ...row.transform, zoom: 3 } })) };

  it.each(acknowledgedSaves)("should report an acknowledged $operation whose reconciliation failed", async ({ save }) => {
    const { session } = await loadWithFailingRefresh();

    await save(session);

    expect(session.error()).toContain("Photos saved");
  });

  it.each(acknowledgedSaves)("should retry acknowledged $operation reconciliation failures as reads only", async ({ save }) => {
    const { session, edit, read, refresh } = await loadWithFailingRefresh();
    await save(session);

    await session.retry();

    expect({
      reads: read.mock.calls.length,
      edits: edit.mock.calls.length,
      refreshes: refresh.mock.calls.length,
      error: session.error(),
      placements: session.placements(),
    }).toEqual({ reads: 2, edits: 1, refreshes: 2, error: undefined, placements: newer.placements });
  });

  it("should fail closed on initial reads and recover by reading before enabling edits", async () => {
    const read = vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue(initial);
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: vi.fn() }, vi.fn()));

    await session.load("album", context);
    const failedReadReason = session.unavailable();
    await session.retry();

    expect(failedReadReason).toContain("could not be loaded");
    expect(session.error()).toBeUndefined();
    expect(session.placements()).toEqual(initial.placements);
  });

  it("should retain confirmed composition after structural failure and never replay an uncertain structural mutation", async () => {
    const read = vi.fn().mockResolvedValue(initial);
    const edit = vi.fn().mockRejectedValue(new Error("offline"));
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: edit }, vi.fn()));
    await session.load("album", context);

    await session.edit({ operation: "remove", placementId: "p" });
    const structuralFailure = session.error();
    const confirmedComposition = session.placements();
    await session.retry();

    expect(structuralFailure).toContain("could not be confirmed");
    expect(confirmedComposition).toEqual(initial.placements);
    expect(edit).toHaveBeenCalledTimes(1);
    expect(read).toHaveBeenCalledTimes(2);
  });

  it("should retry an uncommitted adjustment only after reconciliation and drop vanished sources", async () => {
    const read = vi
      .fn()
      .mockResolvedValueOnce(initial)
      .mockResolvedValueOnce(initial)
      .mockResolvedValue({ ...initial, placements: [] });
    const edit = vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValueOnce(initial).mockRejectedValueOnce(new Error("stale"));
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: edit }, vi.fn()));
    await session.load("album", context);
    const transform = { x: 1, y: 1, zoom: 2, mirrored: false };

    session.complete("p", transform);
    await vi.waitUntil(() => !session.saving());
    const uncommittedFeedback = session.error();
    await session.retry();
    const writesAfterReconciliation = edit.mock.calls.length;
    session.preview("p", { ...transform, x: 4 });
    session.restore("p", transform);
    session.complete("p", transform);
    await vi.waitUntil(() => !session.saving());
    const staleSourceFeedback = session.error();
    await session.retry();

    expect(uncommittedFeedback).toBeDefined();
    expect(writesAfterReconciliation).toBe(2);
    expect(staleSourceFeedback).toBeDefined();
    expect(session.placements()).toEqual([]);
    expect(session.navigationReason()).toBeUndefined();
  });

  function retainPreview() {
    const [authority, setAuthority] = createSignal(1);
    const read = vi.fn().mockResolvedValue(initial);
    const edit = vi.fn();
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: read, editPlacements: edit }, vi.fn(), { available: () => true, authority }),
    );
    session.selectSpread("album", initial);
    session.preview("p", { x: 2, y: 0, zoom: 1, mirrored: false });
    return { session, read, edit, setAuthority };
  }

  async function changeOwnershipDuringReconciliation({ prepare, reconcile, refreshes }: (typeof reconciliations)[number]) {
    let authority = 1;
    const transform = { x: 2, y: 3, zoom: 2, mirrored: false };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform })) };
    const edit = vi.fn().mockRejectedValueOnce(new Error("lost acknowledgement")).mockResolvedValue(saved);
    const refresh = vi.fn().mockResolvedValue(undefined);
    const revoke = () => {
      authority++;
    };
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: vi.fn().mockResolvedValue(initial), editPlacements: edit }, refresh, {
        available: () => true,
        authority: () => authority,
      }),
    );
    session.selectSpread("album", initial);
    session.complete("p", transform);
    await vi.waitUntil(() => !session.saving());
    await prepare(session, revoke);
    let finish!: () => void;
    refresh.mockReturnValueOnce(
      new Promise<void>((resolve) => {
        finish = resolve;
      }),
    );
    const reconciling = reconcile(session);
    await vi.waitUntil(() => refresh.mock.calls.length === refreshes);
    const revokeWhileReading = async () => {
      revoke();
      finish();
      await reconciling;
    };
    return { session, edit, transform, revokeWhileReading };
  }

  function stopQueuedWrites() {
    let authority = 1;
    let available = true;
    let finish!: (value: PlacementSnapshot) => void;
    const pending = new Promise<PlacementSnapshot>((resolve) => {
      finish = resolve;
    });
    const first = { x: 1, y: 2, zoom: 2, mirrored: false };
    const latest = { ...first, x: 3 };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform: latest })) };
    const edit = vi.fn().mockReturnValueOnce(pending).mockResolvedValue(saved);
    const read = vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue(initial);
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: read, editPlacements: edit }, vi.fn().mockResolvedValue(undefined), {
        available: () => available,
        authority: () => authority,
      }),
    );
    session.selectSpread("album", initial);
    session.complete("p", first);
    session.complete("p", latest);
    const loseOwnership = async () => {
      available = false;
      authority++;
      finish({ ...initial, placements: initial.placements.map((row) => ({ ...row, transform: first })) });
      await vi.waitUntil(() => !session.saving());
    };
    const reacquire = () => {
      available = true;
      authority++;
    };
    return { session, edit, read, latest, loseOwnership, reacquire };
  }

  function startPendingPhase(start: (session: ReturnType<typeof createPlacementSession>) => Promise<void>) {
    let finish!: (value: PlacementSnapshot) => void;
    const pending = new Promise<PlacementSnapshot>((resolve) => {
      finish = resolve;
    });
    const edit = vi.fn().mockReturnValue(pending);
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: vi.fn().mockReturnValue(pending), editPlacements: edit }, vi.fn().mockResolvedValue(undefined)),
    );
    session.selectSpread("album", initial);
    const operation = start(session);
    const settle = async () => {
      finish(initial);
      await operation;
    };
    return { session, edit, settle };
  }

  async function reacquireAfterUncertainAdjustment() {
    let authority = 1;
    let available = true;
    const edit = vi.fn().mockRejectedValue(new Error("lost acknowledgement"));
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: vi.fn().mockResolvedValue(initial), editPlacements: edit }, vi.fn().mockResolvedValue(undefined), {
        available: () => available,
        authority: () => authority,
      }),
    );
    session.selectSpread("album", initial);
    session.complete("p", transformed);
    await vi.waitUntil(() => !session.saving());
    available = false;
    authority++;
    await session.retry();
    available = true;
    authority++;
    return { session, edit, transformed };
  }

  function openWithPendingEdit(refresh: () => Promise<void>) {
    let finish!: (value: PlacementSnapshot) => void;
    const edit = vi.fn().mockReturnValue(
      new Promise<PlacementSnapshot>((resolve) => {
        finish = resolve;
      }),
    );
    const refreshInventory = vi.fn(refresh);
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: edit }, refreshInventory));
    session.selectSpread("album", initial);
    return { session, edit, refreshInventory, finish };
  }

  async function loadWithFailingRefresh() {
    const edit = vi.fn().mockResolvedValue(initial);
    const read = vi.fn().mockResolvedValueOnce(initial).mockResolvedValue(newer);
    const refresh = vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue(undefined);
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: edit }, refresh));
    await session.load("album", context);
    return { session, edit, read, refresh };
  }
});
