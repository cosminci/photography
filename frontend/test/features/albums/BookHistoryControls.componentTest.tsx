import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { describe, expect, it, onTestFinished, vi } from "vitest";
import { createSignal } from "solid-js";
import { createBookHistory, type BookHistory, type HistoryAction } from "../../../src/features/albums/workspace/BookHistory";
import { BookHistoryControls } from "../../../src/features/albums/workspace/BookHistoryControls";
const buildSavedAction = (): HistoryAction => ({
  label: "Edit caption",
  applyHistoryStep: vi.fn().mockResolvedValue({ kind: "saved" }),
  reconcile: vi.fn().mockResolvedValue({ kind: "saved" }),
});

describe("book history controls", () => {
  it("should describe empty history", () => {
    mountHistoryControls();

    expect(screen.getByRole("button", { name: "Undo" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Redo" })).toHaveAccessibleDescription("Nothing to redo.");
  });

  it("should describe an existing save block on recorded history", () => {
    const built = mountHistoryControls();

    built.history.record(buildSavedAction());
    built.setUnavailable("Finish the caption edit.");

    expect(screen.getByRole("button", { name: "Undo: Edit caption" })).toHaveAccessibleDescription("Finish the caption edit.");
  });

  it("should ignore the Undo shortcut during an existing save block", async () => {
    const user = userEvent.setup();
    const built = mountHistoryControls(buildSavedAction());
    built.setUnavailable("Finish the caption edit.");

    await user.keyboard("{Control>}z{/Control}");

    expect(built.traverse).not.toHaveBeenCalled();
  });

  it("should accept a shortcut from focused vector content without treating it as an HTML focus opener", async () => {
    const user = userEvent.setup();
    const built = mountHistoryControls(buildSavedAction());
    const graphic = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    graphic.setAttribute("tabindex", "0");
    built.container.append(graphic);
    graphic.focus();

    await user.keyboard("{Control>}z{/Control}");

    await waitFor(() => {
      expect(built.traverse).toHaveBeenCalledExactlyOnceWith("undo");
    });
    expect(built.history.nextRedo()?.label).toBe("Edit caption");
  });

  it("should undo with an accessible label", async () => {
    const user = userEvent.setup();
    mountHistoryControls(buildSavedAction());

    await user.click(screen.getByRole("button", { name: "Undo: Edit caption" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Redo: Edit caption" })).toBeEnabled());
    expect(screen.getByRole("group", { name: "Book edit history" })).toBeInTheDocument();
  });

  it("should redo with an accessible label", async () => {
    const user = userEvent.setup();
    mountHistoryControls(buildSavedAction());
    const undoButton = screen.getByRole("button", { name: "Undo: Edit caption" });
    await user.click(undoButton);
    await waitFor(() => expect(screen.getByRole("button", { name: "Redo: Edit caption" })).toBeEnabled());

    await user.click(screen.getByRole("button", { name: "Redo: Edit caption" }));

    await waitFor(() => expect(undoButton).toBeEnabled());
  });

  it.each([
    { another: true, buildInitial: buildSavedAction, findTarget: () => screen.getByRole("button", { name: "Undo: Edit caption" }) },
    { another: false, buildInitial: undefined, findTarget: () => screen.getByRole("group", { name: "Book edit history" }) },
  ])("should restore focus after Undo when another action is available: $another", async ({ buildInitial, findTarget }) => {
    const user = userEvent.setup();
    let finishUndo!: (outcome: { kind: "saved" }) => void;
    const undoOutcome = new Promise<{ kind: "saved" }>((resolve) => {
      finishUndo = resolve;
    });
    const built = mountHistoryControls(buildInitial?.());
    built.history.record({ ...buildSavedAction(), applyHistoryStep: () => undoOutcome });
    const focusTarget = findTarget();
    await user.click(screen.getByRole("button", { name: "Undo: Edit caption" }));
    moveFocusToBody();

    finishUndo({ kind: "saved" });

    await waitFor(() => expect(focusTarget).toHaveFocus());
  });

  it.each([
    { shortcut: "{Control>}z{/Control}", prior: [], direction: "undo" },
    { shortcut: "{Meta>}{Shift>}z{/Shift}{/Meta}", prior: ["undo"], direction: "redo" },
    { shortcut: "{Control>}y{/Control}", prior: ["undo"], direction: "redo" },
  ] as const)("should route $shortcut to the chronological book action", async ({ shortcut, prior, direction }) => {
    const user = userEvent.setup();
    const built = mountHistoryControls(buildSavedAction());
    for (const step of prior) await built.history.traverse(step);

    await user.keyboard(shortcut);

    await waitFor(() => {
      expect(built.traverse).toHaveBeenCalledWith(direction);
    });
  });

  it.each([
    { kind: "input", build: () => document.createElement("input") },
    { kind: "textarea", build: () => document.createElement("textarea") },
    { kind: "select", build: () => document.createElement("select") },
    {
      kind: "dialog",
      build: () => {
        const dialog = document.createElement("dialog");
        dialog.open = true;
        dialog.tabIndex = -1;
        return dialog;
      },
    },
    {
      kind: "contenteditable",
      build: () => {
        const editable = document.createElement("div");
        editable.setAttribute("contenteditable", "");
        return editable;
      },
    },
  ])("should leave native Undo alone in $kind", async ({ build }) => {
    const user = userEvent.setup();
    const built = mountHistoryControls(buildSavedAction());
    const element = build();
    built.container.append(element);
    element.focus();
    const prevented = recordDefaultPrevented();

    await user.keyboard("{Control>}z{/Control}");

    expect(prevented.at(-1)).toBe(false);
    expect(built.traverse).not.toHaveBeenCalled();
  });

  it.each(["z", "{Control>}{Alt>}z{/Alt}{/Control}", "{Control>}x{/Control}", "{Control>}{Shift>}y{/Shift}{/Control}"])(
    "should not intercept the non-history shortcut %s",
    async (shortcut) => {
      const user = userEvent.setup();
      const built = mountHistoryControls(buildSavedAction());
      const prevented = recordDefaultPrevented();

      await user.keyboard(shortcut);

      expect(prevented).not.toContain(true);
      expect(built.traverse).not.toHaveBeenCalled();
    },
  );

  it("should not intercept a composing shortcut", () => {
    const built = mountHistoryControls(buildSavedAction());

    const notPrevented = fireEvent.keyDown(document, { key: "z", ctrlKey: true, isComposing: true, cancelable: true });

    expect(notPrevented).toBe(true);
    expect(built.traverse).not.toHaveBeenCalled();
  });

  it("should respect an already handled shortcut", () => {
    const built = mountHistoryControls(buildSavedAction());
    const event = new KeyboardEvent("keydown", { key: "z", ctrlKey: true, cancelable: true });
    event.preventDefault();

    document.dispatchEvent(event);

    expect(built.traverse).not.toHaveBeenCalled();
  });

  it("should remove its shortcut listener on exit", async () => {
    const user = userEvent.setup();
    const built = mountHistoryControls(buildSavedAction());
    built.unmount();

    await user.keyboard("{Control>}z{/Control}");

    expect(built.traverse).not.toHaveBeenCalled();
  });

  it("should disable traversal during a save", async () => {
    const user = userEvent.setup();
    mountPendingUndo();

    await user.click(screen.getByRole("button", { name: "Undo: Edit caption" }));

    expect(screen.getByRole("button", { name: "Undo: Edit caption" })).toHaveAccessibleDescription("Saving the history action. Please wait.");
  });

  it("should expose read-only recovery after an uncertain save", async () => {
    const user = userEvent.setup();

    await mountUncertainUndo(user);

    expect(screen.getByRole("button", { name: "Undo: Edit caption" })).toHaveAccessibleDescription("Read saved content before continuing.");
  });

  it("should disable uncertain recovery while the workspace is unavailable", async () => {
    const user = userEvent.setup();
    const built = await mountUncertainUndo(user);

    built.setUnavailable("Refreshing the saved workspace.");

    const recoverButton = screen.getByRole("button", { name: "Read saved history action" });
    expect(recoverButton).toBeDisabled();
    expect(recoverButton).toHaveAccessibleDescription("Refreshing the saved workspace.");
  });

  it("should fence uncertain recovery while reading the saved action", async () => {
    const user = userEvent.setup();
    const built = await mountUncertainUndo(user, () => new Promise(() => undefined));
    const recoverButton = screen.getByRole("button", { name: "Read saved history action" });

    await user.click(recoverButton);

    expect(recoverButton).toBeDisabled();
    expect(recoverButton).toHaveAccessibleDescription("Saving the history action. Please wait.");
    expect(built.reconcile).toHaveBeenCalledOnce();
  });

  it("should resume traversal once uncertain recovery reads the saved action", async () => {
    const user = userEvent.setup();
    const built = await mountUncertainUndo(user);

    await user.click(screen.getByRole("button", { name: "Read saved history action" }));

    await waitFor(() => expect(screen.getByRole("button", { name: "Redo: Edit caption" })).toBeEnabled());
    expect(built.reconcile).toHaveBeenCalledOnce();
  });

  const unresolved = [
    {
      kind: "conflict",
      outcome: { kind: "conflict", message: "Saved book changed." },
      control: "Undo: Edit caption",
      description: "Resolve the history conflict before continuing.",
    },
    {
      kind: "blocked",
      outcome: { kind: "blocked", partial: true, message: "Finish compensation." },
      control: "Redo",
      description: "Finish the interrupted history action first.",
    },
  ] as const;

  it.each(unresolved)("should explain why traversal waits after a $kind", async ({ outcome, control, description }) => {
    const user = userEvent.setup();

    await mountUnresolvedUndo(user, outcome);

    expect(screen.getByRole("button", { name: control })).toHaveAccessibleDescription(description);
  });

  it.each(unresolved)("should disable explicit recovery from a $kind while the workspace is unavailable", async ({ outcome }) => {
    const user = userEvent.setup();
    const built = await mountUnresolvedUndo(user, outcome);

    built.setUnavailable("Finishing the saved read.");

    const clearButton = screen.getByRole("button", { name: "Keep current book and clear history" });
    expect(clearButton).toBeDisabled();
    expect(clearButton).toHaveAccessibleDescription("Finishing the saved read.");
  });

  it.each(unresolved)("should keep the current book only after explicit recovery from a $kind", async ({ outcome }) => {
    const user = userEvent.setup();
    const built = await mountUnresolvedUndo(user, outcome);

    await user.click(screen.getByRole("button", { name: "Keep current book and clear history" }));

    expect(built.history.nextUndo()).toBeUndefined();
    expect(screen.getByRole("status")).toHaveTextContent("Current saved book kept.");
  });

  function mountPendingUndo(reconcile = buildSavedAction().reconcile) {
    let finish!: (value: { kind: "uncertain"; message: string }) => void;
    const built = mountHistoryControls({
      ...buildSavedAction(),
      reconcile,
      applyHistoryStep: () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    });
    return {
      ...built,
      finish: (value: { kind: "uncertain"; message: string }) => {
        finish(value);
      },
    };
  }

  async function mountUncertainUndo(user: ReturnType<typeof userEvent.setup>, reconcile?: HistoryAction["reconcile"]) {
    const built = mountPendingUndo(reconcile);
    await user.click(screen.getByRole("button", { name: "Undo: Edit caption" }));
    built.finish({ kind: "uncertain", message: "Read saved book." });
    await screen.findByRole("button", { name: "Read saved history action" });
    return built;
  }

  async function mountUnresolvedUndo(user: ReturnType<typeof userEvent.setup>, outcome: (typeof unresolved)[number]["outcome"]) {
    const built = mountHistoryControls({ ...buildSavedAction(), applyHistoryStep: () => Promise.resolve(outcome) });
    await user.click(screen.getByRole("button", { name: "Undo: Edit caption" }));
    await screen.findByRole("button", { name: "Keep current book and clear history" });
    return built;
  }
});

function mountHistoryControls(action?: HistoryAction) {
  let history!: BookHistory;
  const [unavailable, setUnavailable] = createSignal<string>();
  const traverse = vi.fn((direction: "undo" | "redo") => history.traverse(direction));
  const reconcile = vi.fn(() => history.reconcile());
  const view = render(() => {
    history = createBookHistory();
    if (action !== undefined) history.record(action);
    return <BookHistoryControls history={history} unavailable={unavailable()} traverse={traverse} reconcile={reconcile} />;
  });
  return { ...view, history, traverse, reconcile, setUnavailable };
}

function recordDefaultPrevented() {
  const outcomes: boolean[] = [];
  const record = (event: KeyboardEvent) => outcomes.push(event.defaultPrevented);
  window.addEventListener("keydown", record);
  onTestFinished(() => {
    window.removeEventListener("keydown", record);
  });
  return outcomes;
}

function moveFocusToBody() {
  document.body.tabIndex = -1;
  document.body.focus();
  document.body.removeAttribute("tabindex");
}
