import { describe, expect, it, vi } from "vitest";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";
import { createChapterCompensation, type ChapterBookState } from "../../../src/features/albums/workspace/ChapterCompensation";

describe("chapter book compensation", () => {
  const before: ChapterBookState = { details: { kind: "home", countries: ["ro"], sourceFolder: "/photos" }, gear: [] };
  const after: ChapterBookState = { details: { ...before.details, countries: ["it"] }, gear: [{ cameraId: "camera", lensIds: [] }] };
  const groupedAfter: ChapterBookState = {
    details: { kind: "home", countries: ["ro", "it"], sourceFolder: "/photos" },
    gear: [{ cameraId: "camera", lensIds: ["lens"] }],
  };

  it("should leave an unchanged chapter untouched when applying its saved state", async () => {
    const saveDetails = vi.fn();
    const saveGear = vi.fn();
    const action = buildCompensation(
      { saveDetails, saveGear },
      { before, after: before, readDetails: () => Promise.resolve(before.details), readGear: () => Promise.resolve(before.gear) },
    );

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveDetails).not.toHaveBeenCalled();
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should leave an unchanged chapter untouched when reconciling its saved state", async () => {
    const saveDetails = vi.fn();
    const saveGear = vi.fn();
    const action = buildCompensation(
      { saveDetails, saveGear },
      { before, after: before, readDetails: () => Promise.resolve(before.details), readGear: () => Promise.resolve(before.gear) },
    );
    await action.applyHistoryStep("undo");

    const outcome = await action.reconcile("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveDetails).not.toHaveBeenCalled();
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should report a lost first portion as uncertain without writing gear", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost response"));
    const saveGear = vi.fn();
    const action = buildCompensation(
      { saveDetails, saveGear },
      { before, after, readDetails: () => Promise.resolve(after.details), readGear: () => Promise.resolve(after.gear) },
    );

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "uncertain" });
    expect(saveDetails).toHaveBeenCalledOnce();
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should reconcile an unchanged first portion without skipping it or writing gear", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost response"));
    const saveGear = vi.fn();
    const action = buildCompensation(
      { saveDetails, saveGear },
      { before, after, readDetails: () => Promise.resolve(after.details), readGear: () => Promise.resolve(after.gear) },
    );
    await action.applyHistoryStep("undo");

    const outcome = await action.reconcile("undo");

    expect(outcome).toEqual({ kind: "unchanged" });
    expect(saveDetails).toHaveBeenCalledOnce();
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should block the opposite step while a saved portion is uncertain", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost metadata response"));
    const saveGear = vi.fn().mockRejectedValue(new Error("Lost gear response"));
    const action = buildCompensation({ saveDetails, saveGear }, buildUncertainPortionReads());
    await action.applyHistoryStep("undo");

    const outcome = await action.applyHistoryStep("redo");

    expect(outcome).toMatchObject({ kind: "blocked", partial: true });
    expect(saveDetails).toHaveBeenCalledExactlyOnceWith(before.details);
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should reconcile an uncertain metadata portion without replay", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost metadata response"));
    const saveGear = vi.fn().mockRejectedValue(new Error("Lost gear response"));
    const action = buildCompensation({ saveDetails, saveGear }, buildUncertainPortionReads());
    await action.applyHistoryStep("undo");
    await action.applyHistoryStep("redo");

    const outcome = await action.reconcile("undo");

    expect(outcome).toEqual({ kind: "unchanged" });
    expect(saveDetails).toHaveBeenCalledExactlyOnceWith(before.details);
    expect(saveGear).not.toHaveBeenCalled();
  });

  it("should report a lost gear portion as uncertain after its metadata is reconciled", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost metadata response"));
    const saveGear = vi.fn().mockRejectedValue(new Error("Lost gear response"));
    const action = buildCompensation({ saveDetails, saveGear }, buildUncertainPortionReads());
    await action.applyHistoryStep("undo");
    await action.applyHistoryStep("redo");
    await action.reconcile("undo");

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "uncertain" });
    expect(saveDetails).toHaveBeenCalledExactlyOnceWith(before.details);
    expect(saveGear).toHaveBeenCalledExactlyOnceWith(before.gear);
  });

  it("should reconcile an uncertain gear portion as saved without replay", async () => {
    const saveDetails = vi.fn().mockRejectedValue(new Error("Lost metadata response"));
    const saveGear = vi.fn().mockRejectedValue(new Error("Lost gear response"));
    const action = buildCompensation({ saveDetails, saveGear }, buildUncertainPortionReads());
    await action.applyHistoryStep("undo");
    await action.applyHistoryStep("redo");
    await action.reconcile("undo");
    await action.applyHistoryStep("undo");

    const outcome = await action.reconcile("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveDetails).toHaveBeenCalledExactlyOnceWith(before.details);
    expect(saveGear).toHaveBeenCalledExactlyOnceWith(before.gear);
  });

  it("should compensate gear alone and preserve independent metadata", async () => {
    const readDetails = vi.fn();
    const saveDetails = vi.fn();
    const saveGear = vi.fn().mockResolvedValue(undefined);
    const gearOnlyAfter: ChapterBookState = { details: before.details, gear: after.gear };
    const action = buildCompensation(
      { saveDetails, saveGear },
      { before, after: gearOnlyAfter, readDetails, readGear: () => Promise.resolve(gearOnlyAfter.gear) },
    );

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveGear).toHaveBeenCalledExactlyOnceWith([]);
    expect(readDetails).not.toHaveBeenCalled();
    expect(saveDetails).not.toHaveBeenCalled();
  });

  it("should block a grouped edit whose gear is rejected after its metadata is saved", async () => {
    const saveDetails = vi.fn().mockResolvedValue(undefined);
    const saveGear = vi.fn().mockRejectedValueOnce(new RejectedWriteError(422, "Retry gear")).mockResolvedValue(undefined);
    const action = buildCompensation({ saveDetails, saveGear }, buildGroupedEditReads());

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toMatchObject({ kind: "blocked", partial: true });
    expect(saveDetails.mock.calls).toEqual([[before.details]]);
    expect(saveGear.mock.calls).toEqual([[before.gear]]);
  });

  it("should resume only the unfinished part of a grouped metadata and gear edit", async () => {
    const saveDetails = vi.fn().mockResolvedValue(undefined);
    const saveGear = vi.fn().mockRejectedValueOnce(new RejectedWriteError(422, "Retry gear")).mockResolvedValue(undefined);
    const action = buildCompensation({ saveDetails, saveGear }, buildGroupedEditReads());
    await action.applyHistoryStep("undo");

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveDetails.mock.calls).toEqual([[before.details]]);
    expect(saveGear.mock.calls).toEqual([[before.gear], [before.gear]]);
  });

  it("should redo both parts of a grouped edit after its resumed undo", async () => {
    const saveDetails = vi.fn().mockResolvedValue(undefined);
    const saveGear = vi.fn().mockRejectedValueOnce(new RejectedWriteError(422, "Retry gear")).mockResolvedValue(undefined);
    const action = buildCompensation({ saveDetails, saveGear }, buildGroupedEditReads());
    await action.applyHistoryStep("undo");
    await action.applyHistoryStep("undo");

    const outcome = await action.applyHistoryStep("redo");

    expect(outcome).toEqual({ kind: "saved" });
    expect(saveDetails.mock.calls).toEqual([[before.details], [groupedAfter.details]]);
    expect(saveGear.mock.calls).toEqual([[before.gear], [before.gear], [groupedAfter.gear]]);
  });

  function buildUncertainPortionReads(): CompensationReads {
    return {
      before,
      after,
      readDetails: vi.fn().mockResolvedValueOnce(after.details).mockResolvedValueOnce(before.details),
      readGear: vi.fn().mockResolvedValueOnce(after.gear).mockResolvedValueOnce(before.gear),
    };
  }

  function buildGroupedEditReads(): CompensationReads {
    return {
      before,
      after: groupedAfter,
      readDetails: vi.fn().mockResolvedValueOnce(groupedAfter.details).mockResolvedValueOnce(before.details),
      readGear: vi.fn().mockResolvedValueOnce(groupedAfter.gear).mockResolvedValueOnce(groupedAfter.gear).mockResolvedValueOnce(before.gear),
    };
  }

  function buildCompensation(writes: CompensationWrites, reads: CompensationReads) {
    return createChapterCompensation({ ...reads, ...writes, prepare: () => Promise.resolve(undefined) });
  }
});

type CompensationOptions = Parameters<typeof createChapterCompensation>[0];
type CompensationWrites = Pick<CompensationOptions, "saveDetails" | "saveGear">;
type CompensationReads = Pick<CompensationOptions, "before" | "after" | "readDetails" | "readGear">;
