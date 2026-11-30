import { createSignal } from "solid-js";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createSpreadEditing } from "../../../src/features/albums/workspace/SpreadEditing";
import { createSpreadCompensation } from "../../../src/features/albums/workspace/SpreadCompensation";
import { createContentCompensation } from "../../../src/features/albums/workspace/ContentCompensation";
import type { HistoryAction } from "../../../src/features/albums/workspace/BookHistory";
import { AlbumRequestError } from "../../../src/features/albums/model/Album";
import { snapshotSpread, type Spread } from "../../../src/features/albums/model/Workspace";
import { buildAlbumClient } from "./AlbumClientStub";
import { buildBookHistory } from "./BookHistoryStub";

vi.mock("../../../src/features/albums/workspace/SpreadCompensation", () => ({ createSpreadCompensation: vi.fn() }));
vi.mock("../../../src/features/albums/workspace/ContentCompensation", () => ({ createContentCompensation: vi.fn() }));
const slot = { id: "slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };
const opening: Spread = {
  id: "opening",
  chapter: "chapter",
  kind: "chapter_start",
  templateId: "layout",
  slots: [slot],
  placements: [],
  bleed: { state: "disabled", available: true },
};
const first: Spread = { ...opening, id: "first", kind: "photos_only" };
const second: Spread = { ...first, id: "second" };
const added: Spread = { ...first, id: "added" };
const initial = [opening, first, second];
const action: HistoryAction = { label: "Configured history", applyHistoryStep: vi.fn(), reconcile: vi.fn() };
beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(createSpreadCompensation).mockReturnValue(action);
  vi.mocked(createContentCompensation).mockReturnValue(action);
});

const addition = { kind: "add", spreadId: opening.id, chapterId: "chapter" } as const;
const move = { kind: "move", spreadId: second.id, direction: "earlier" } as const;
const templateChange = { kind: "template", spreadId: first.id, templateId: "new-layout" } as const;
const removal = { kind: "delete", spreadId: first.id, index: 1 } as const;

describe("SpreadEditing", () => {
  it("should return an acknowledged addition as the destination", async () => {
    const refs = buildRefs();

    const destination = await refs.editing.saveSpreadCommand(addition, { selection: opening.id, confirmPlacements: false, visible: initial });

    expect({ destination, added: vi.mocked(refs.client.addSpread).mock.calls }).toEqual({
      destination: { kind: "part", part: added.id },
      added: [[{ albumId: "album", chapterId: "chapter", afterSpreadId: opening.id }]],
    });
  });

  it("should refuse to record an acknowledged addition before its composition is read", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(addition, { selection: opening.id, confirmPlacements: false, visible: initial });

    const reconcileSpreads = () => {
      refs.editing.reconcile();
    };

    expect(reconcileSpreads).toThrow("The new spread was saved, but its composition could not be read.");
    expect(refs.history.record).not.toHaveBeenCalled();
  });

  it("should record existence once after the added composition is read", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(addition, { selection: opening.id, confirmPlacements: false, visible: initial });
    ignoreFailure(refs.editing.reconcile);
    refs.setSpreads([opening, first, added, second]);

    refs.editing.reconcile();
    refs.editing.reconcile();

    const operations = vi.mocked(createSpreadCompensation).mock.lastCall?.[0];
    expect(refs.history.record).toHaveBeenCalledExactlyOnceWith(action);
    expect(operations).toMatchObject({
      order: ["opening", "first", "added", "second"],
      present: true,
      prepare: refs.prepare,
      onRemoved: refs.onRemoved,
    });
  });

  it("should share replacement identities with existence compensation", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(addition, { selection: opening.id, confirmPlacements: false, visible: initial });
    refs.setSpreads([opening, first, added, second]);
    refs.editing.reconcile();
    const { identities } = requireSupplied(vi.mocked(createSpreadCompensation).mock.lastCall?.[0]);

    identities.replace("added", "recreated");
    identities.replace("first", "other");
    identities.replace("recreated", "newest");

    expect(["added", "first", "unchanged"].map(refs.editing.resolve)).toEqual(["newest", "other", "unchanged"]);
  });

  it("should propagate an unacknowledged addition failure", async () => {
    const refs = buildRefs();
    vi.mocked(refs.client.addSpread).mockRejectedValue(new Error("No acknowledgement"));

    const saving = refs.editing.saveSpreadCommand(addition, { selection: null, confirmPlacements: false, visible: initial });

    await expect(saving).rejects.toThrow("No acknowledgement");
  });

  it("should leave history available when an unacknowledged addition left the order unchanged", async () => {
    const refs = buildRefs();
    await failAddition(refs);

    refs.editing.reconcile();

    expect(refs.history.block).not.toHaveBeenCalled();
  });

  it("should block history instead of guessing an unacknowledged addition identity", async () => {
    const refs = buildRefs();
    await failAddition(refs);
    refs.setSpreads([opening, added, first, second]);

    refs.editing.reconcile();

    expect(refs.history.block).toHaveBeenCalledExactlyOnceWith(
      "A new spread appeared without a confirmed identity. Review the saved book; Undo cannot skip this edit or guess which spread to remove.",
    );
  });

  it("should fence reconciliation after access loss", async () => {
    const refs = buildRefs();
    await failAddition(refs);
    refs.setSpreads([opening, added, first, second]);
    refs.setRevision(1);

    refs.editing.reconcile();

    expect({ blocked: vi.mocked(refs.history.block).mock.calls, recorded: vi.mocked(refs.history.record).mock.calls }).toEqual({
      blocked: [],
      recorded: [],
    });
  });

  it("should reject a command for an absent spread", async () => {
    const refs = buildRefs();

    const saving = refs.editing.saveSpreadCommand(
      { kind: "delete", spreadId: "absent", index: 1 },
      { selection: null, confirmPlacements: false, visible: initial },
    );

    await expect(saving).rejects.toThrow(new AlbumRequestError(404, "The spread is no longer available."));
  });

  it("should not record an acknowledged addition found in a different chapter", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(addition, { selection: null, confirmPlacements: false, visible: initial });
    refs.setSpreads([...initial, { ...added, chapter: "other" }]);

    const reconcileSpreads = () => {
      refs.editing.reconcile();
    };

    expect(reconcileSpreads).toThrow("The new spread was saved, but its composition could not be read.");
    expect(refs.history.record).not.toHaveBeenCalled();
  });

  it("should reject opening removal before sending a delete request", async () => {
    const refs = buildRefs();

    const saving = refs.editing.saveSpreadCommand(
      { kind: "delete", spreadId: opening.id, index: 0 },
      { selection: null, confirmPlacements: false, visible: initial },
    );

    await expect(saving).rejects.toThrow("An opening spread cannot be deleted here.");
    expect(refs.client.deleteSpread).not.toHaveBeenCalled();
  });

  const replacement = {
    albumId: "album",
    chapterId: "chapter",
    expectedSpreadIds: ["opening", "first", "second"],
    spreadIds: ["opening", "second", "first"],
  };

  it("should forward an optimistic order replacement", async () => {
    const refs = buildRefs();

    const destination = await refs.editing.saveSpreadCommand(move, { selection: first.id, confirmPlacements: false, visible: initial });

    expect({ destination, replaced: vi.mocked(refs.client.replaceChapterComposition).mock.calls }).toEqual({
      destination: { kind: "part", part: first.id },
      replaced: [[replacement]],
    });
  });

  it("should record order compensation between the expected and replacement orders", async () => {
    const { operations } = await recordMove();

    const orders = { before: operations.before, after: operations.after };

    expect(orders).toEqual({ before: ["opening", "first", "second"], after: ["opening", "second", "first"] });
  });

  it("should prepare order compensation against the moved spread", async () => {
    const { refs, operations } = await recordMove();

    const prepared = await operations.prepare();

    expect({ prepared, requested: refs.prepare.mock.calls }).toEqual({ prepared: undefined, requested: [[second.id, false]] });
  });

  it("should read only the saved chapter order for order compensation", async () => {
    const { operations } = await recordMove();

    const saved = await operations.read();

    expect(saved).toEqual(["opening", "first", "second"]);
  });

  it.each([
    { left: ["opening", "first"], right: ["opening", "first"], matches: true },
    { left: ["opening", "first"], right: ["first", "opening"], matches: false },
    { left: ["opening"], right: ["opening", "first"], matches: false },
  ])("should report saved order $left matching $right as $matches", async ({ left, right, matches }) => {
    const { operations } = await recordMove();

    const matched = operations.matchesSaved(left, right);

    expect(matched).toBe(matches);
  });

  it("should write order compensation against the observed saved order", async () => {
    const { refs, operations } = await recordMove();
    await operations.read();

    await operations.write(["opening", "second", "first"]);

    expect(refs.client.replaceChapterComposition).toHaveBeenLastCalledWith(replacement);
  });

  it.each([
    { saved: initial, records: 0, blocks: 0 },
    { saved: [opening, second, first], records: 1, blocks: 0 },
    { saved: [opening, first, added], records: 0, blocks: 1 },
  ])("should distinguish known order outcomes from another editor's order after lost acknowledgement", async ({ saved, records, blocks }) => {
    const refs = buildRefs();
    vi.mocked(refs.client.replaceChapterComposition).mockRejectedValue(new Error("No acknowledgement"));
    await refs.editing.saveSpreadCommand(move, { selection: first.id, confirmPlacements: false, visible: initial }).catch(() => undefined);
    refs.setSpreads(saved);

    refs.editing.reconcile();

    expect(refs.history.record).toHaveBeenCalledTimes(records);
    expect(refs.history.block).toHaveBeenCalledTimes(blocks);
  });

  const changed: Spread = { ...first, templateId: "new-layout", slots: [{ ...slot, width: 30 }] };

  it("should return the template destination after acknowledgement", async () => {
    const refs = buildRefs();

    const destination = await refs.editing.saveSpreadCommand(templateChange, { selection: first.id, confirmPlacements: true, visible: initial });

    expect({ destination, changed: vi.mocked(refs.client.changeSpreadTemplate).mock.calls }).toEqual({
      destination: { kind: "part", part: first.id },
      changed: [[{ albumId: "album", spreadId: first.id, templateId: "new-layout", confirmPlacements: true }]],
    });
  });

  it("should refuse to record a template change before its composition is read", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(templateChange, { selection: first.id, confirmPlacements: true, visible: initial });
    refs.setSpreads([opening, second]);

    const reconcileSpreads = () => {
      refs.editing.reconcile();
    };

    expect(reconcileSpreads).toThrow("The saved template composition could not be read.");
    expect(refs.recordComposition).not.toHaveBeenCalled();
  });

  it("should record an acknowledged template from independently acquired geometry", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(templateChange, { selection: first.id, confirmPlacements: true, visible: initial });
    refs.setSpreads([opening, second]);
    ignoreFailure(refs.editing.reconcile);
    refs.setSpreads([opening, changed, second]);

    refs.editing.reconcile();

    expect(refs.recordComposition).toHaveBeenCalledExactlyOnceWith(snapshotSpread(first), snapshotSpread(changed), "Change template");
  });

  it.each([
    { saved: initial, records: 0, blocks: 0 },
    { saved: [opening, { ...first, templateId: "new-layout" }, second], records: 1, blocks: 0 },
    { saved: [opening, { ...first, slots: [{ ...slot, width: 30 }] }, second], records: 0, blocks: 1 },
    { saved: [opening, second], records: 0, blocks: 1 },
  ])("should reconcile known template outcomes and refuse incompatible saved geometry", async ({ saved, records, blocks }) => {
    const refs = buildRefs();
    vi.mocked(refs.client.changeSpreadTemplate).mockRejectedValue(new Error("No acknowledgement"));
    await refs.editing.saveSpreadCommand(templateChange, { selection: first.id, confirmPlacements: false, visible: initial }).catch(() => undefined);
    refs.setSpreads(saved);

    refs.editing.reconcile();

    expect(refs.recordComposition).toHaveBeenCalledTimes(records);
    expect(refs.history.block).toHaveBeenCalledTimes(blocks);
  });

  it("should return the removed album position after deletion", async () => {
    const refs = buildRefs();

    const destination = await refs.editing.saveSpreadCommand(removal, { selection: first.id, confirmPlacements: true, visible: initial });

    expect({ destination, deleted: vi.mocked(refs.client.deleteSpread).mock.calls }).toEqual({
      destination: { kind: "index", index: 1 },
      deleted: [[{ albumId: "album", spreadId: first.id, confirmPlacements: true }]],
    });
  });

  it("should record deletion against its original chapter order", async () => {
    const refs = buildRefs();
    await refs.editing.saveSpreadCommand(removal, { selection: first.id, confirmPlacements: true, visible: initial });

    refs.editing.reconcile();

    expect(vi.mocked(createSpreadCompensation).mock.lastCall?.[0]).toMatchObject({
      chapter: "chapter",
      present: false,
      order: ["opening", "first", "second"],
    });
  });

  it.each([
    { saved: initial, records: 0, blocks: 0 },
    { saved: [opening, second], records: 1, blocks: 0 },
    { saved: [opening, first, added], records: 0, blocks: 1 },
  ])("should distinguish retained, removed and conflicting membership after an uncertain deletion", async ({ saved, records, blocks }) => {
    const refs = buildRefs();
    vi.mocked(refs.client.deleteSpread).mockRejectedValue(new Error("No acknowledgement"));
    await refs.editing.saveSpreadCommand(removal, { selection: first.id, confirmPlacements: false, visible: initial }).catch(() => undefined);
    refs.setSpreads(saved);

    refs.editing.reconcile();

    expect(refs.history.record).toHaveBeenCalledTimes(records);
    expect(refs.history.block).toHaveBeenCalledTimes(blocks);
  });

  async function failAddition(refs: ReturnType<typeof buildRefs>) {
    vi.mocked(refs.client.addSpread).mockRejectedValue(new Error("No acknowledgement"));
    await refs.editing.saveSpreadCommand(addition, { selection: null, confirmPlacements: false, visible: initial }).catch(() => undefined);
  }

  async function recordMove() {
    const refs = buildRefs();
    vi.mocked(refs.client.readComposition).mockResolvedValue([
      { id: "opening", chapter: "chapter" },
      { id: "first", chapter: "chapter" },
      { id: "second", chapter: "chapter" },
      { id: "outside", chapter: "other" },
    ]);
    await refs.editing.saveSpreadCommand(move, { selection: first.id, confirmPlacements: false, visible: initial });
    refs.editing.reconcile();
    return { refs, operations: requireSupplied(vi.mocked(createContentCompensation).mock.lastCall?.[0]) };
  }
});

function requireSupplied<T>(operations: T | undefined): T {
  if (operations === undefined) throw new Error("Compensation was not supplied");
  return operations;
}

function ignoreFailure(attempt: () => void) {
  try {
    attempt();
  } catch {
    return;
  }
}

function buildRefs() {
  const [spreads, setSpreads] = createSignal<readonly Spread[]>(initial);
  const [revision, setRevision] = createSignal(0);
  const { history } = buildBookHistory();
  const client = buildAlbumClient({
    addSpread: vi.fn().mockResolvedValue(added.id),
    replaceChapterComposition: vi.fn().mockResolvedValue(undefined),
    changeSpreadTemplate: vi.fn().mockResolvedValue(undefined),
    deleteSpread: vi.fn().mockResolvedValue(undefined),
  });
  const prepare = vi.fn().mockResolvedValue(undefined);
  const onRemoved = vi.fn();
  const recordComposition = vi.fn();
  const editing = createSpreadEditing({ album: "album", client, history, spreads, lossRevision: revision, prepare, onRemoved, recordComposition });
  return { editing, client, history, setSpreads, setRevision, prepare, onRemoved, recordComposition };
}
