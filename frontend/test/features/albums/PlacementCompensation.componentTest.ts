import { coverGeometries } from "./CoverGeometry";
import { describe, expect, it, vi } from "vitest";
import {
  createPlacementCompensation,
  type CompensationPlacementClient,
  planPlacementCompensation,
  isSameComposition,
} from "../../../src/features/albums/workspace/PlacementCompensation";
import type { CoverSnapshot, PlacementSnapshot, SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";

const transform = { x: 12, y: -3, zoom: 2, mirrored: true };
const empty: SpreadSnapshot = {
  kind: "spread",
  id: "spread",
  layout: {
    kind: "photos_only",
    templateId: "template",
    bleed: { state: "disabled", available: true },
    slots: [
      { kind: "photo", id: "left", x: 0, y: 0, width: 50, height: 100 },
      { kind: "photo", id: "right", x: 50, y: 0, width: 50, height: 100 },
    ],
  },
  placements: [],
};
const first: SpreadSnapshot["placements"][number] = {
  kind: "spread",
  id: "old-placement",
  slotId: "left",
  photoId: "photo",
  transform,
  captionCorner: "top_left",
};
const populated: SpreadSnapshot = { ...empty, placements: [first] };
const newlyPlaced: SpreadSnapshot = {
  ...populated,
  placements: populated.placements.map((row) => ({
    ...row,
    id: "new-placement",
    transform: { x: 0, y: 0, zoom: 1, mirrored: false },
    captionCorner: "bottom_right",
  })),
};
const framed: SpreadSnapshot = { ...newlyPlaced, placements: newlyPlaced.placements.map((row) => ({ ...row, transform })) };
const restored: SpreadSnapshot = { ...framed, placements: framed.placements.map((row) => ({ ...row, captionCorner: "top_left" })) };
const cover: CoverSnapshot = {
  kind: "cover",
  frontSlotId: "front",
  backSlotId: "back",
  pageCount: 30,
  geometry: coverGeometries.front,
  spineOwner: "front",
  placements: [],
};
const spreadTarget = { kind: "spread", id: "spread" } as const;

describe("placement compensating commands", () => {
  it("should place a missing photograph without removing an unaffected photograph", () => {
    const fresh = { ...first, transform: { x: 0, y: 0, zoom: 1, mirrored: false }, captionCorner: "bottom_right" as const };
    const retained = { ...fresh, id: "retained", photoId: "retained-photo", slotId: "right" };
    const current = { ...empty, placements: [retained] };
    const target = { ...empty, placements: [retained, fresh] };

    const step = requireStep(planPlacementCompensation(current, target));

    expect(step.edit).toEqual({ operation: "place", photoId: "photo", slotId: "left" });
    expect(isSameComposition(step.after, target)).toBe(true);
  });

  it("should preserve a completed Undo when access prevents Redo", async () => {
    const built = buildPlacementCompensationFixture(empty, populated);
    built.edit.mockResolvedValue(empty);
    await built.action.applyHistoryStep("undo");
    built.authorize.mockResolvedValue("The cover is view-only.");

    const outcome = await built.action.applyHistoryStep("redo");

    expect(outcome).toEqual({ kind: "blocked", message: "The cover is view-only." });
    expect(built.edit).toHaveBeenCalledOnce();
  });

  it("should compensate cover spine ownership while keeping both saved cover photographs", async () => {
    const front = {
      ...cover,
      placements: [
        { kind: "cover" as const, id: "front-photo", photoId: "front-photo", slotId: cover.frontSlotId, transform },
        { kind: "cover" as const, id: "back-photo", photoId: "back-photo", slotId: cover.backSlotId, transform },
      ],
    };
    const back = { ...front, pageCount: 30, geometry: coverGeometries.back, spineOwner: "back" as const };
    const edit = vi.fn().mockResolvedValue(back);
    const action = createPlacementCompensation({
      album: "album",
      label: "Change spine owner",
      before: back,
      after: front,
      context: () => ({ kind: "cover" }),
      authorize: () => Promise.resolve(undefined),
      client: { readPlacements: () => Promise.resolve(front), editPlacements: edit },
    });

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(edit).toHaveBeenCalledExactlyOnceWith("album", { kind: "cover" }, { operation: "spineOwner", owner: "back" });
  });

  it("should reconcile a lost template response after it retained one photo, reset framing and dropped an unmatched photo", async () => {
    const current: SpreadSnapshot = {
      ...populated,
      layout: { ...empty.layout, templateId: "two-photos" },
      placements: [first, { ...first, id: "second-placement", photoId: "second-photo", slotId: "right" }],
    };
    const recovered: SpreadSnapshot = {
      ...empty,
      layout: { ...empty.layout, slots: empty.layout.slots.slice(0, 1) },
      placements: [{ ...first, transform: { x: 0, y: 0, zoom: 1, mirrored: false } }],
    };
    const built = buildPlacementCompensationFixture(recovered, current);
    built.readTemplates.mockResolvedValue([{ id: "template", name: "One photograph", slots: recovered.layout.slots }]);
    built.changeSpreadTemplate.mockRejectedValue(new Error("Lost response"));
    await built.action.applyHistoryStep("undo");
    built.read.mockResolvedValue(recovered);

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(built.changeSpreadTemplate).toHaveBeenCalledOnce();
    expect(built.edit).not.toHaveBeenCalled();
  });

  it("should stop photo restoration if the acknowledged template read has incompatible geometry", async () => {
    const changed: SpreadSnapshot = { ...empty, layout: { ...empty.layout, templateId: "other", slots: [] } };
    const built = buildPlacementCompensationFixture(populated, changed);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message: /layout must be recreated/ });
    expect(built.edit).not.toHaveBeenCalled();
  });

  const keepRow = (row: SpreadSnapshot["placements"][number]) => row;

  it.each([
    {
      operation: "move",
      change: (row: SpreadSnapshot["placements"][number], index: number) => (index < 2 ? { ...row, slotId: `slot-${String(1 - index)}` } : row),
    },
    {
      operation: "adjust",
      change: (row: SpreadSnapshot["placements"][number], index: number) =>
        index === 0 ? { ...row, transform: { ...row.transform, zoom: 1 } } : keepRow(row),
    },
    {
      operation: "captionCorner",
      change: (row: SpreadSnapshot["placements"][number], index: number) =>
        index === 0 ? { ...row, captionCorner: "bottom_right" as const } : keepRow(row),
    },
  ])("should preserve unaffected photographs while planning $operation", ({ operation, change }) => {
    const slots = [0, 1, 2].map((index) => ({
      id: `slot-${String(index)}`,
      kind: "photo" as const,
      x: index * 30,
      y: 0,
      width: 30,
      height: 100,
    }));
    const target: SpreadSnapshot = {
      ...empty,
      layout: { ...empty.layout, slots },
      placements: slots.map((slot, index) => ({ ...first, id: `placement-${String(index)}`, photoId: `photo-${String(index)}`, slotId: slot.id })),
    };
    const current: SpreadSnapshot = { ...target, placements: target.placements.map(change) };

    const step = requireStep(planPlacementCompensation(current, target));

    expect(step.edit).toMatchObject({ operation, placementId: "placement-0" });
    expect(isSameComposition(step.after, target)).toBe(true);
  });

  it("should reject planning bleed across incompatible slot geometry", () => {
    const missingSlots = { ...empty, layout: { ...empty.layout, slots: [] } };

    const plan = () => planPlacementCompensation(empty, missingSlots);

    expect(plan).toThrow("The saved layout slot is unavailable.");
  });

  it.each([
    {
      name: "an unchanged spread",
      current: empty,
      target: empty,
      message: "This composition cannot yet be recreated by the available editing commands.",
    },
    {
      name: "an unchanged cover",
      current: cover,
      target: cover,
      message: "This composition cannot yet be recreated by the available editing commands.",
    },
    {
      name: "a cover replaced by a spread",
      current: cover,
      target: populated,
      message: "The saved layout must be recreated before restoring its photographs.",
    },
  ])("should explain why $name cannot be planned", ({ current, target, message }) => {
    const step = planPlacementCompensation(current, target);

    expect(step).toBe(message);
  });

  it("should stop before any command when ownership is unavailable", async () => {
    const built = buildPlacementCompensationFixture();
    built.authorize.mockResolvedValue("This spread is read-only.");

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message: "This spread is read-only." });
    expect(built.read).not.toHaveBeenCalled();
  });

  it("should stop when ownership disappears after the saved composition read", async () => {
    const built = buildPlacementCompensationFixture();
    built.authorize.mockResolvedValueOnce(undefined).mockResolvedValue("Ownership lost.");

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message: "Ownership lost." });
    expect(built.edit).not.toHaveBeenCalled();
  });

  it("should report an uncertain command when its response is lost", async () => {
    const built = buildPlacementCompensationFixture();

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "uncertain" });
  });

  it("should prevent replay of an uncertain command", async () => {
    const built = buildPlacementCompensationFixture();
    await built.action.applyHistoryStep("undo");

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "uncertain" });
    expect(built.edit).toHaveBeenCalledOnce();
  });

  it("should accept an unchanged read after an uncertain command without writing", async () => {
    const built = buildPlacementCompensationFixture();
    await built.action.applyHistoryStep("undo");

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toEqual({ kind: "unchanged" });
    expect(built.edit).toHaveBeenCalledOnce();
  });

  it("should report a conflict when an uncertain command reads an unpredicted composition", async () => {
    const built = buildPlacementCompensationFixture();
    await built.action.applyHistoryStep("undo");
    built.read.mockResolvedValue(populated);

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toMatchObject({ kind: "conflict" });
  });

  it("should report a conflict when a reconciled composition later changes", async () => {
    const built = buildPlacementCompensationFixture();
    await built.action.applyHistoryStep("undo");
    await built.action.reconcile("undo");
    built.read.mockResolvedValue(populated);

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toMatchObject({ kind: "conflict" });
  });

  it("should accept only the predicted uncertain outcome even when placement identities regenerate", async () => {
    const desired: SpreadSnapshot = {
      ...populated,
      placements: populated.placements.map((row) => ({
        ...row,
        transform: { x: 0, y: 0, zoom: 1, mirrored: false },
        captionCorner: "bottom_right",
      })),
    };
    const built = buildPlacementCompensationFixture(desired);
    await built.action.applyHistoryStep("undo");
    built.read.mockResolvedValue({ ...desired, placements: desired.placements.map((row) => ({ ...row, id: "regenerated" })) });

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(built.edit).toHaveBeenCalledOnce();
  });

  it("should expose a rejected acknowledgement", async () => {
    const built = buildPlacementCompensationFixture();
    built.edit.mockRejectedValue(new RejectedWriteError(422, "Photo unavailable."));

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message: "Photo unavailable." });
  });

  it("should expose a non-progressing acknowledgement without looping", async () => {
    const built = buildPlacementCompensationFixture();
    built.edit.mockResolvedValue(empty);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "conflict" });
    expect(built.edit).toHaveBeenCalledOnce();
  });

  it("should reject compensation across a cover/interior context change", async () => {
    const built = buildPlacementCompensationFixture(cover);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message: "The composition context changed." });
  });

  const changedTemplate: SpreadSnapshot = { ...empty, layout: { ...empty.layout, templateId: "other" } };
  type CompensationFixture = ReturnType<typeof buildPlacementCompensationFixture>;

  it.each([
    {
      failure: "missing",
      kind: "blocked",
      arrange: (built: CompensationFixture) => {
        built.readTemplates.mockResolvedValue([]);
      },
    },
    {
      failure: "geometry",
      kind: "blocked",
      arrange: (built: CompensationFixture) => {
        built.readTemplates.mockResolvedValue([{ id: "template", name: "Original", slots: [] }]);
      },
    },
    {
      failure: "lost-access",
      kind: "blocked",
      arrange: (built: CompensationFixture) => {
        built.authorize.mockResolvedValueOnce(undefined).mockResolvedValue("Ownership lost.");
      },
    },
    {
      failure: "rejection",
      kind: "blocked",
      arrange: (built: CompensationFixture) => {
        built.changeSpreadTemplate.mockRejectedValue(new RejectedWriteError(422, "Template unavailable."));
      },
    },
    {
      failure: "uncertain",
      kind: "uncertain",
      arrange: (built: CompensationFixture) => {
        built.changeSpreadTemplate.mockRejectedValue(new Error("Lost response"));
      },
    },
  ])("should retain a $failure template restoration without unsafe photo commands", async ({ kind, arrange }) => {
    const built = buildPlacementCompensationFixture(empty, changedTemplate);
    arrange(built);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind });
    expect(built.edit).not.toHaveBeenCalled();
  });

  it("should accept an uncertain template restoration once a read confirms it", async () => {
    const built = buildPlacementCompensationFixture(empty, changedTemplate);
    built.changeSpreadTemplate.mockRejectedValue(new Error("Lost response"));
    await built.action.applyHistoryStep("undo");
    built.read.mockResolvedValue(empty);

    const outcome = await built.action.reconcile("undo");

    expect(outcome).toEqual({ kind: "saved" });
  });

  const templateOptions = {
    album: "album",
    label: "Template",
    before: empty,
    after: changedTemplate,
    authorize: () => Promise.resolve(undefined),
  };
  const templateReads = { readPlacements: () => Promise.resolve(changedTemplate), editPlacements: vi.fn() };

  it.each([
    {
      message: "Template editing is unavailable.",
      context: () => spreadTarget,
      client: templateReads,
    },
    {
      message: "Choose an interior spread.",
      context: () => ({ kind: "cover" }) as const,
      client: {
        ...templateReads,
        readTemplates: () => Promise.resolve([{ id: "template", name: "Original", slots: empty.layout.slots }]),
        changeSpreadTemplate: vi.fn(),
      },
    },
  ])("should block template restoration with $message", async ({ message, context, client }) => {
    const action = createPlacementCompensation({ ...templateOptions, context, client });

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", message });
  });

  it("should swap photos by visible slot geometry without requiring the old slot identities", () => {
    const second = { ...first, id: "second", photoId: "second-photo", slotId: "right" };
    const target = { ...populated, placements: [first, second] };
    const current = {
      ...target,
      placements: [
        { ...first, slotId: "right" },
        { ...second, slotId: "left" },
      ],
    };

    const step = requireStep(planPlacementCompensation(current, target));

    expect(step.edit).toEqual({ operation: "move", placementId: first.id, slotId: "left" });
    expect(isSameComposition(step.after, target)).toBe(true);
  });

  const oldFrontCover: CoverSnapshot = {
    ...cover,
    frontSlotId: "old-front",
    placements: [{ kind: "cover", id: "old", slotId: "old-front", photoId: "photo", transform }],
  };

  it("should restore cover photos independently of generated slot identities", () => {
    const step = planPlacementCompensation(cover, oldFrontCover);

    expect(step).toMatchObject({ edit: { operation: "place", photoId: "photo", slotId: "front" } });
  });

  it("should restore the saved cover spine owner", () => {
    const step = planPlacementCompensation(cover, { ...cover, pageCount: 30, geometry: coverGeometries.back, spineOwner: "back" });

    expect(step).toMatchObject({ edit: { operation: "spineOwner", owner: "back" } });
  });

  it("should distinguish front and back cover photographs", () => {
    const back = { ...oldFrontCover, placements: oldFrontCover.placements.map((row) => ({ ...row, slotId: oldFrontCover.backSlotId })) };

    const same = isSameComposition(oldFrontCover, back);

    expect(same).toBe(false);
  });

  const bleedEnabled: SpreadSnapshot = {
    ...empty,
    layout: {
      ...empty.layout,
      bleed: { state: "enabled", available: true },
      slots: empty.layout.slots.map((slot) => ({ ...slot, presentation: { bleed: ["top", "bottom"], contentBox: slot, visibleBox: slot } })),
    },
  };

  it.each([
    { direction: "restore", enabled: true, before: bleedEnabled, after: empty },
    { direction: "clear", enabled: false, before: empty, after: bleedEnabled },
  ])("should $direction saved bleed through the boolean API without altering template boxes", async ({ enabled, before, after }) => {
    const built = buildPlacementCompensationFixture(before, after);
    built.edit.mockResolvedValue(before);

    const outcome = await built.action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(built.edit).toHaveBeenCalledExactlyOnceWith("album", spreadTarget, { operation: "bleed", enabled });
  });

  it("should change back to the saved template and follow newly generated slot and placement identities", async () => {
    const after: SpreadSnapshot = { ...empty, layout: { ...empty.layout, templateId: "other", slots: [] } };
    const remapped = { ...empty, layout: { ...empty.layout, slots: empty.layout.slots.map((slot) => ({ ...slot, id: `new-${slot.id}` })) } };
    const placed = { ...remapped, placements: newlyPlaced.placements.map((row) => ({ ...row, slotId: "new-left" })) };
    const adjusted = { ...remapped, placements: framed.placements.map((row) => ({ ...row, slotId: "new-left" })) };
    const completed = { ...remapped, placements: restored.placements.map((row) => ({ ...row, slotId: "new-left" })) };
    const read = vi.fn().mockResolvedValueOnce(after).mockResolvedValueOnce(remapped);
    const changeTemplate = vi.fn().mockResolvedValue(undefined);
    const edit = vi.fn().mockResolvedValueOnce(placed).mockResolvedValueOnce(adjusted).mockResolvedValueOnce(completed);
    const action = createPlacementCompensation({
      album: "album",
      label: "Change template",
      before: populated,
      after,
      context: () => spreadTarget,
      authorize: () => Promise.resolve(undefined),
      client: {
        readPlacements: read,
        editPlacements: edit,
        changeSpreadTemplate: changeTemplate,
        readTemplates: () => Promise.resolve([{ id: "template", name: "Original", slots: empty.layout.slots }]),
      },
    });

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(changeTemplate).toHaveBeenCalledExactlyOnceWith({ albumId: "album", spreadId: "spread", templateId: "template", confirmPlacements: true });
    expect(edit.mock.calls).toEqual([
      ["album", spreadTarget, { operation: "place", photoId: "photo", slotId: "new-left" }],
      ["album", spreadTarget, { operation: "adjust", placementId: "new-placement", transform }],
      ["album", spreadTarget, { operation: "captionCorner", placementId: "new-placement", captionCorner: "top_left" }],
    ]);
  });

  it("should recreate a removed photograph and restore its framing and corner through ordinary commands", async () => {
    const read = vi.fn().mockResolvedValue(empty);
    const edit = vi.fn().mockResolvedValueOnce(newlyPlaced).mockResolvedValueOnce(framed).mockResolvedValueOnce(restored);
    const action = createRemovalCompensation(read, edit);

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(edit.mock.calls).toEqual([
      ["album", spreadTarget, { operation: "place", photoId: "photo", slotId: "left" }],
      ["album", spreadTarget, { operation: "adjust", placementId: "new-placement", transform }],
      ["album", spreadTarget, { operation: "captionCorner", placementId: "new-placement", captionCorner: "top_left" }],
    ]);
  });

  it("should redo a removal against the recreated photograph identity", async () => {
    const read = vi.fn().mockResolvedValueOnce(empty).mockResolvedValueOnce(restored);
    const edit = vi
      .fn()
      .mockResolvedValueOnce(newlyPlaced)
      .mockResolvedValueOnce(framed)
      .mockResolvedValueOnce(restored)
      .mockResolvedValueOnce(empty);
    const action = createRemovalCompensation(read, edit);
    await action.applyHistoryStep("undo");

    const outcome = await action.applyHistoryStep("redo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(edit).toHaveBeenLastCalledWith("album", spreadTarget, { operation: "remove", placementId: "new-placement" });
  });

  it("should retain acknowledged steps when a later request is rejected", async () => {
    const { action, edit } = createInterruptedRemovalCompensation();

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "blocked", message: "Editing ownership unavailable.", partial: true });
    expect(edit.mock.calls).toEqual([
      ["album", spreadTarget, { operation: "place", photoId: "photo", slotId: "left" }],
      ["album", spreadTarget, { operation: "adjust", placementId: "new-placement", transform }],
    ]);
  });

  it("should retry only unfinished compensation after a rejected request", async () => {
    const { action, edit } = createInterruptedRemovalCompensation();
    await action.applyHistoryStep("undo");
    edit.mockClear();

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(edit.mock.calls).toEqual([
      ["album", spreadTarget, { operation: "adjust", placementId: "new-placement", transform }],
      ["album", spreadTarget, { operation: "captionCorner", placementId: "new-placement", captionCorner: "top_left" }],
    ]);
  });

  it("should reconcile a lost placement acknowledgement using reads without placing the photo twice", async () => {
    const read = vi.fn().mockResolvedValueOnce(empty).mockResolvedValueOnce(newlyPlaced);
    const edit = vi.fn().mockRejectedValue(new Error("Lost acknowledgement"));
    const action = createRemovalCompensation(read, edit);
    await action.applyHistoryStep("undo");

    const outcome = await action.reconcile("undo");

    expect(outcome).toEqual({ kind: "unchanged" });
    expect(edit).toHaveBeenCalledOnce();
  });

  it("should block an intervening saved change without issuing compensation", async () => {
    const edit = vi.fn();
    const changed = { ...populated, placements: populated.placements.map((row) => ({ ...row, photoId: "someone-elses-photo" })) };
    const action = createRemovalCompensation(vi.fn().mockResolvedValue(changed), edit);

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "conflict" });
    expect(edit).not.toHaveBeenCalled();
  });

  function createInterruptedRemovalCompensation() {
    const read = vi.fn().mockResolvedValueOnce(empty).mockResolvedValueOnce(newlyPlaced);
    const edit = vi
      .fn()
      .mockResolvedValueOnce(newlyPlaced)
      .mockRejectedValueOnce(new RejectedWriteError(409, "Editing ownership unavailable."))
      .mockResolvedValueOnce(framed)
      .mockResolvedValueOnce(restored);
    return { action: createRemovalCompensation(read, edit), edit };
  }
});

function requireStep(step: ReturnType<typeof planPlacementCompensation>) {
  if (typeof step === "string") throw new Error(step);
  return step;
}

function createRemovalCompensation(read: CompensationPlacementClient["readPlacements"], edit: CompensationPlacementClient["editPlacements"]) {
  return createPlacementCompensation({
    album: "album",
    label: "Remove photo",
    before: populated,
    after: empty,
    context: () => spreadTarget,
    authorize: vi.fn().mockResolvedValue(undefined),
    client: { readPlacements: read, editPlacements: edit },
  });
}

function buildPlacementCompensationFixture(before: PlacementSnapshot = populated, after: PlacementSnapshot = empty) {
  const read = vi.fn().mockResolvedValue(after);
  const edit = vi.fn().mockRejectedValue(new Error("Lost response"));
  const authorize = vi.fn().mockResolvedValue(undefined);
  const readTemplates = vi.fn().mockResolvedValue([{ id: "template", name: "Original", slots: empty.layout.slots }]);
  const changeSpreadTemplate = vi.fn().mockResolvedValue(undefined);
  const action = createPlacementCompensation({
    album: "album",
    label: "Edit composition",
    before,
    after,
    context: () => ({ kind: "spread", id: "spread" }),
    authorize,
    client: { readPlacements: read, editPlacements: edit, readTemplates, changeSpreadTemplate },
  });
  return { action, read, edit, authorize, readTemplates, changeSpreadTemplate };
}
