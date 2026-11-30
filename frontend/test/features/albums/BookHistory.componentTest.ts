import { createRoot } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { createBookHistory, type BookHistory, type HistoryAction, type HistoryOutcome } from "../../../src/features/albums/workspace/BookHistory";

const blockedReason = "A new spread appeared without a confirmed identity. Review the saved book.";

describe("chronological book history", () => {
  it("should refuse traversal and recording after a book edit is blocked", async () => {
    const history = createRoot(() => createBookHistory());
    const older = buildAction("Edit caption");
    history.record(older);
    history.block(blockedReason);

    await history.traverse("undo");
    const recorded = history.record(buildAction("Another edit"));

    expect({ applied: vi.mocked(older.applyHistoryStep).mock.calls, recorded, state: observe(history) }).toEqual({
      applied: [],
      recorded: false,
      state: {
        nextUndo: "Edit caption",
        nextRedo: undefined,
        pending: false,
        uncertain: false,
        conflicted: true,
        unavailable: true,
        message: blockedReason,
      },
    });
  });

  it("should clear a blocked history on reset", () => {
    const history = createRoot(() => createBookHistory());
    history.record(buildAction("Edit caption"));
    history.block(blockedReason);

    history.reset();

    expect(observe(history)).toEqual({
      nextUndo: undefined,
      nextRedo: undefined,
      pending: false,
      uncertain: false,
      conflicted: false,
      unavailable: false,
      message: "",
    });
  });

  it("should undo a later lens selection before a caption and redo in chronological order", async () => {
    const history = createRoot(() => createBookHistory());
    const caption = buildAction("Edit caption");
    const lens = buildAction("Change chapter gear");
    history.record(caption);
    history.record(lens);

    await history.traverse("undo");
    await history.traverse("undo");
    await history.traverse("redo");
    await history.traverse("redo");

    expect(lens.applyHistoryStep).toHaveBeenNthCalledWith(1, "undo");
    expect(caption.applyHistoryStep).toHaveBeenNthCalledWith(1, "undo");
    expect(caption.applyHistoryStep).toHaveBeenNthCalledWith(2, "redo");
    expect(lens.applyHistoryStep).toHaveBeenNthCalledWith(2, "redo");
    expect(history.nextUndo()).toBe(lens);
    expect(history.nextRedo()).toBeUndefined();
  });

  const retention = [
    { limit: undefined, retained: 10 },
    { limit: 1, retained: 1 },
    { limit: 3, retained: 3 },
    { limit: 50, retained: 50 },
  ];

  it.each(retention)("should retain only the latest $retained completed edits", async ({ limit, retained }) => {
    const history = createRoot(() => createBookHistory(limit));
    const actions = Array.from({ length: retained + 1 }, (_, index) => buildAction(`Edit ${String(index)}`));
    for (const action of actions) history.record(action);

    await traverseTimes(history, "undo", retained + 1);

    expect({
      applied: actions.map((action) => vi.mocked(action.applyHistoryStep).mock.calls.length),
      nextUndo: history.nextUndo(),
      nextRedo: history.nextRedo(),
    }).toEqual({ applied: [0, ...Array.from({ length: retained }, () => 1)], nextUndo: undefined, nextRedo: actions[1] });
  });

  it.each(retention)("should restore the same $retained edit window after redoing and undoing again", async ({ limit, retained }) => {
    const history = createRoot(() => createBookHistory(limit));
    const actions = Array.from({ length: retained + 1 }, (_, index) => buildAction(`Edit ${String(index)}`));
    for (const action of actions) history.record(action);
    await traverseTimes(history, "undo", retained);
    await traverseTimes(history, "redo", retained);

    await traverseTimes(history, "undo", retained);

    expect({ nextUndo: history.nextUndo(), nextRedo: history.nextRedo() }).toEqual({ nextUndo: undefined, nextRedo: actions[1] });
  });

  it("should discard redo after a new recorded edit", async () => {
    const history = createRoot(() => createBookHistory());
    history.record(buildAction("Edit caption"));
    await history.traverse("undo");

    history.record(buildAction("New edit"));

    expect({ nextUndo: history.nextUndo()?.label, nextRedo: history.nextRedo() }).toEqual({ nextUndo: "New edit", nextRedo: undefined });
  });

  it.each([
    { kind: "blocked", applied: 2 },
    { kind: "conflict", applied: 1 },
  ] as const)("should never skip a $kind top action", async ({ kind, applied }) => {
    const history = createRoot(() => createBookHistory());
    const caption = buildAction("Edit caption");
    const lens = buildAction("Change chapter gear");
    vi.mocked(lens.applyHistoryStep).mockResolvedValue({ kind, message: "The saved gear changed." });
    history.record(caption);
    history.record(lens);

    await history.traverse("undo");
    await history.traverse("undo");

    expect(history.nextUndo()).toBe(lens);
    expect(history.nextRedo()).toBeUndefined();
    expect(history.message()).toBe("The saved gear changed.");
    expect(caption.applyHistoryStep).not.toHaveBeenCalled();
    expect(lens.applyHistoryStep).toHaveBeenCalledTimes(applied);
  });

  it("should refuse concurrent traversal and recording while the top action is pending", async () => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Remove photo");
    vi.mocked(action.applyHistoryStep).mockReturnValue(deferOutcome().outcome);
    history.record(action);
    void history.traverse("undo");

    await history.traverse("redo");
    const recorded = history.record(buildAction("Overlapping edit"));

    expect({ recorded, applied: vi.mocked(action.applyHistoryStep).mock.calls, state: observe(history) }).toEqual({
      recorded: false,
      applied: [["undo"]],
      state: {
        nextUndo: "Remove photo",
        nextRedo: undefined,
        pending: true,
        uncertain: false,
        conflicted: false,
        unavailable: true,
        message: "",
      },
    });
  });

  it("should move the pending top action to redo once it saves", async () => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Remove photo");
    const deferred = deferOutcome();
    vi.mocked(action.applyHistoryStep).mockReturnValue(deferred.outcome);
    history.record(action);
    const saving = history.traverse("undo");

    deferred.finish({ kind: "saved" });
    await saving;

    expect(observe(history)).toEqual({
      nextUndo: undefined,
      nextRedo: "Remove photo",
      pending: false,
      uncertain: false,
      conflicted: false,
      unavailable: false,
      message: "",
    });
  });

  it("should not replay an uncertain write when traversal is retried", async () => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Delete spread");
    vi.mocked(action.applyHistoryStep).mockRejectedValue(new Error("Lost acknowledgement"));
    history.record(action);
    await history.traverse("undo");

    await history.traverse("undo");

    expect({ applied: vi.mocked(action.applyHistoryStep).mock.calls, uncertain: history.uncertain(), message: history.message() }).toEqual({
      applied: [["undo"]],
      uncertain: true,
      message: "Save outcome is uncertain. Read saved content before continuing.",
    });
  });

  it.each([
    { outcome: { kind: "saved" }, nextUndo: undefined, nextRedo: "Delete spread", message: "" },
    {
      outcome: { kind: "unchanged" },
      nextUndo: "Delete spread",
      nextRedo: undefined,
      message: "The change was not saved. Review the saved book before retrying.",
    },
    {
      outcome: { kind: "conflict", message: "Saved state differs from both outcomes." },
      nextUndo: "Delete spread",
      nextRedo: undefined,
      message: "Saved state differs from both outcomes.",
    },
  ] as const)("should reconcile an uncertain $outcome.kind outcome without replaying the write", async ({ outcome, nextUndo, nextRedo, message }) => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Delete spread");
    vi.mocked(action.applyHistoryStep).mockRejectedValue(new Error("Lost acknowledgement"));
    vi.mocked(action.reconcile).mockResolvedValue(outcome);
    history.record(action);
    await history.traverse("undo");

    await history.reconcile();

    expect({
      reconciled: vi.mocked(action.reconcile).mock.calls,
      applied: vi.mocked(action.applyHistoryStep).mock.calls,
      state: { ...observe(history), conflicted: undefined, unavailable: undefined },
    }).toEqual({
      reconciled: [["undo"]],
      applied: [["undo"]],
      state: { nextUndo, nextRedo, pending: false, uncertain: false, conflicted: undefined, unavailable: undefined, message },
    });
  });

  it("should retain uncertainty after a failed recovery read", async () => {
    const { history } = recordUncertainMove();
    await history.traverse("undo");

    await history.reconcile();

    expect({ uncertain: history.uncertain(), message: history.message() }).toEqual({
      uncertain: true,
      message: "Saved content could not be read. History is retained; retry reads only.",
    });
  });

  it("should complete an explicit read retry after a failed recovery read", async () => {
    const { history, action } = recordUncertainMove();
    await history.traverse("undo");
    await history.reconcile();

    await history.reconcile();

    expect({ nextRedo: history.nextRedo(), applied: vi.mocked(action.applyHistoryStep).mock.calls }).toEqual({
      nextRedo: action,
      applied: [["undo"]],
    });
  });

  it.each([
    {
      operation: "apply",
      outcome: "saved",
      start: (history: BookHistory, action: HistoryAction, pending: Promise<HistoryOutcome>) => {
        vi.mocked(action.applyHistoryStep).mockReturnValue(pending);
        return Promise.resolve({ working: history.traverse("undo") });
      },
      settle: (deferred: ReturnType<typeof deferOutcome>) => {
        deferred.finish({ kind: "saved" });
      },
    },
    {
      operation: "apply",
      outcome: "failed",
      start: (history: BookHistory, action: HistoryAction, pending: Promise<HistoryOutcome>) => {
        vi.mocked(action.applyHistoryStep).mockReturnValue(pending);
        return Promise.resolve({ working: history.traverse("undo") });
      },
      settle: (deferred: ReturnType<typeof deferOutcome>) => {
        deferred.fail(new Error("Late failed request"));
      },
    },
    {
      operation: "reconcile",
      outcome: "saved",
      start: async (history: BookHistory, action: HistoryAction, pending: Promise<HistoryOutcome>) => {
        vi.mocked(action.applyHistoryStep).mockResolvedValue({ kind: "uncertain", message: "Read saved state." });
        vi.mocked(action.reconcile).mockReturnValue(pending);
        await history.traverse("undo");
        return { working: history.reconcile() };
      },
      settle: (deferred: ReturnType<typeof deferOutcome>) => {
        deferred.finish({ kind: "saved" });
      },
    },
    {
      operation: "reconcile",
      outcome: "failed",
      start: async (history: BookHistory, action: HistoryAction, pending: Promise<HistoryOutcome>) => {
        vi.mocked(action.applyHistoryStep).mockResolvedValue({ kind: "uncertain", message: "Read saved state." });
        vi.mocked(action.reconcile).mockReturnValue(pending);
        await history.traverse("undo");
        return { working: history.reconcile() };
      },
      settle: (deferred: ReturnType<typeof deferOutcome>) => {
        deferred.fail(new Error("Late failed request"));
      },
    },
  ])("should fence a late $operation $outcome after access loss without repopulating history", async ({ start, settle }) => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Change template");
    const deferred = deferOutcome();
    history.record(action);
    const { working } = await start(history, action, deferred.outcome);

    history.reset("Editing access was lost. Undo history has been cleared.");
    settle(deferred);
    await working;

    expect(observe(history)).toEqual({
      nextUndo: undefined,
      nextRedo: undefined,
      pending: false,
      uncertain: false,
      conflicted: false,
      unavailable: false,
      message: "Editing access was lost. Undo history has been cleared.",
    });
  });

  it("should keep the action on undo after an unchanged outcome", async () => {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Edit synopsis");
    vi.mocked(action.applyHistoryStep).mockResolvedValueOnce({ kind: "unchanged" });
    history.record(action);

    await history.traverse("undo");

    expect({ nextUndo: history.nextUndo(), message: history.message() }).toEqual({
      nextUndo: action,
      message: "The change was not saved. Review the saved book before retrying.",
    });
  });

  it("should preserve redo and refuse recording when a redo conflicts", async () => {
    const { history, action } = await prepareRedoConflict();

    await history.traverse("redo");
    const recorded = history.record(buildAction("Another edit"));

    expect({ nextRedo: history.nextRedo(), recorded, message: history.message() }).toEqual({
      nextRedo: action,
      recorded: false,
      message: "Synopsis changed.",
    });
  });

  it("should accept new edits after an explicit reset following a conflict", async () => {
    const { history } = await prepareRedoConflict();
    await history.traverse("redo");

    history.reset();

    expect({ unavailable: history.unavailable(), message: history.message() }).toEqual({ unavailable: false, message: "" });
  });

  it("should make empty traversal and reconciliation no-ops", async () => {
    const history = createRoot(() => createBookHistory());

    await history.traverse("undo");
    await history.traverse("redo");
    await history.reconcile();

    expect(history.pending()).toBe(false);
    expect(history.message()).toBe("");
  });

  it("should make history unavailable after partially saved compensation", async () => {
    const { history } = recordPartialRemoval();

    await history.traverse("undo");

    expect({ unavailable: history.unavailable(), message: history.message() }).toEqual({ unavailable: true, message: "Framing was not saved." });
  });

  it("should ignore the opposite direction after partially saved compensation", async () => {
    const { history, action } = recordPartialRemoval();
    await history.traverse("undo");

    await history.traverse("redo");

    expect(action.applyHistoryStep).toHaveBeenCalledExactlyOnceWith("undo");
  });

  it("should complete an explicit retry of the interrupted direction", async () => {
    const { history, action } = recordPartialRemoval();
    await history.traverse("undo");

    await history.traverse("undo");

    expect({ applied: vi.mocked(action.applyHistoryStep).mock.calls, nextRedo: history.nextRedo(), unavailable: history.unavailable() }).toEqual({
      applied: [["undo"], ["undo"]],
      nextRedo: action,
      unavailable: false,
    });
  });

  function recordUncertainMove() {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Move photo");
    vi.mocked(action.applyHistoryStep).mockResolvedValue({ kind: "uncertain", message: "Read saved photos." });
    vi.mocked(action.reconcile).mockRejectedValueOnce(new Error("Offline"));
    history.record(action);
    return { history, action };
  }

  async function prepareRedoConflict() {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Edit synopsis");
    history.record(action);
    await history.traverse("undo");
    vi.mocked(action.applyHistoryStep).mockResolvedValue({ kind: "conflict", message: "Synopsis changed." });
    return { history, action };
  }

  function recordPartialRemoval() {
    const history = createRoot(() => createBookHistory());
    const action = buildAction("Remove photo");
    vi.mocked(action.applyHistoryStep).mockResolvedValueOnce({ kind: "blocked", message: "Framing was not saved.", partial: true });
    history.record(action);
    return { history, action };
  }
});

function buildAction(label: string): HistoryAction {
  return {
    label,
    applyHistoryStep: vi.fn().mockResolvedValue({ kind: "saved" }),
    reconcile: vi.fn().mockResolvedValue({ kind: "saved" }),
  };
}

function observe(history: BookHistory) {
  return {
    nextUndo: history.nextUndo()?.label,
    nextRedo: history.nextRedo()?.label,
    pending: history.pending(),
    uncertain: history.uncertain(),
    conflicted: history.conflicted(),
    unavailable: history.unavailable(),
    message: history.message(),
  };
}

function deferOutcome() {
  let finish!: (outcome: HistoryOutcome) => void;
  let fail!: (failure: Error) => void;
  const outcome = new Promise<HistoryOutcome>((resolve, reject) => {
    finish = resolve;
    fail = reject;
  });
  return { outcome, finish, fail };
}

async function traverseTimes(history: BookHistory, direction: "undo" | "redo", times: number) {
  for (let index = 0; index < times; index++) await history.traverse(direction);
}
