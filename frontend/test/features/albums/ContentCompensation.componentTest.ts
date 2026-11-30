import { describe, expect, it, vi } from "vitest";
import { createContentCompensation } from "../../../src/features/albums/workspace/ContentCompensation";
import { RejectedWriteError } from "../../../src/shared/HttpRequestError";

describe("content compensating commands", () => {
  it("should block before reads when the session is unavailable", async () => {
    const { read, action } = buildRejectedSave("Reconnect first.");

    const outcome = await action.applyHistoryStep("undo");

    expect({ outcome, reads: read.mock.calls.length }).toEqual({ outcome: { kind: "blocked", message: "Reconnect first." }, reads: 0 });
  });

  it("should preserve a rejected content save as a blocking message", async () => {
    const { action } = buildRejectedSave(undefined);

    const outcome = await action.applyHistoryStep("undo");

    expect(outcome).toEqual({ kind: "blocked", message: "Content is invalid." });
  });

  it.each([
    { saved: "After", outcome: { kind: "unchanged" } },
    { saved: "Unexpected", outcome: expect.objectContaining({ kind: "conflict" }) as unknown },
  ])("should reconcile a rejected save against saved $saved content", async ({ saved, outcome }) => {
    const { read, action } = buildRejectedSave(undefined);
    read.mockResolvedValue(saved);
    await action.applyHistoryStep("undo");

    const reconciled = await action.reconcile("undo");

    expect(reconciled).toEqual(outcome);
  });

  it("should not write when editing access is lost while saved content is being read", async () => {
    const write = vi.fn();
    const prepare = vi.fn().mockResolvedValueOnce(undefined).mockResolvedValue("Editing access was lost.");
    const action = createContentCompensation({
      label: "Edit caption",
      before: "Before",
      after: "After",
      read: () => Promise.resolve("After"),
      write,
      matchesSaved: (left, right) => left === right,
      prepare,
    });
    expect(await action.applyHistoryStep("undo")).toEqual({ kind: "blocked", message: "Editing access was lost." });
    expect(write).not.toHaveBeenCalled();
  });
  it("should reverse and reapply only the saved content after checking current content", async () => {
    const read = vi.fn().mockResolvedValueOnce("After").mockResolvedValueOnce("Before");
    const write = vi.fn().mockResolvedValue(undefined);
    const action = createContentCompensation({
      label: "Edit caption",
      before: "Before",
      after: "After",
      read,
      write,
      matchesSaved: (left, right) => left === right,
      prepare: () => Promise.resolve(undefined),
    });

    expect(await action.applyHistoryStep("undo")).toEqual({ kind: "saved" });
    expect(write).toHaveBeenCalledExactlyOnceWith("Before");
    expect(await action.applyHistoryStep("redo")).toEqual({ kind: "saved" });
    expect(write.mock.calls).toEqual([["Before"], ["After"]]);
  });

  it("should reject independently changed content and never write on read reconciliation", async () => {
    const write = vi.fn().mockRejectedValue(new Error("Lost acknowledgement"));
    const read = vi.fn().mockResolvedValueOnce("After").mockResolvedValueOnce("Before").mockResolvedValueOnce("Someone else's edit");
    const action = createContentCompensation({
      label: "Edit description",
      before: "Before",
      after: "After",
      read,
      write,
      matchesSaved: (left, right) => left === right,
      prepare: () => Promise.resolve(undefined),
    });

    expect(await action.applyHistoryStep("undo")).toMatchObject({ kind: "uncertain" });
    expect(await action.reconcile("undo")).toEqual({ kind: "saved" });
    expect(await action.applyHistoryStep("redo")).toMatchObject({ kind: "conflict" });
    expect(write).toHaveBeenCalledOnce();
  });

  function buildRejectedSave(refusal: string | undefined) {
    const prepare = vi.fn().mockResolvedValue(refusal);
    const read = vi.fn().mockResolvedValue("After");
    const write = vi.fn().mockRejectedValue(new RejectedWriteError(422, "Content is invalid."));
    const action = createContentCompensation({
      label: "Edit synopsis",
      before: "Before",
      after: "After",
      read,
      write,
      matchesSaved: (left, right) => left === right,
      prepare,
    });
    return { read, action };
  }
});
