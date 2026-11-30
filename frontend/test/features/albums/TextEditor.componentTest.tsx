import { cleanup, fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { createSignal } from "solid-js";
import { TextEditor } from "../../../src/features/albums/workspace/TextEditor";
import { createContentSave } from "../../../src/features/albums/workspace/ContentSave";
import { buildContentSave } from "./ContentSaveStub";
import { useDialogs } from "./DialogStub";

vi.mock("../../../src/features/albums/workspace/ContentSave", () => ({ createContentSave: vi.fn() }));
useDialogs();
afterEach(cleanup);

describe("TextEditor", () => {
  it.each([{ singleLine: true }, { singleLine: false }])("should submit edited text with singleLine=$singleLine", async ({ singleLine }) => {
    const user = userEvent.setup();
    const { refs } = renderEditor(singleLine);
    const input = screen.getByRole("textbox", { name: "Text" });
    await user.clear(input);
    await user.type(input, "Requested");

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(refs.save.begin).toHaveBeenCalledWith("Original");
    expect(refs.save.changeDraft).toHaveBeenLastCalledWith("Requested");
    expect(refs.save.commit).toHaveBeenCalledWith(true);
  });

  it("should delegate saving, reading, comparison, rebasing and authority", async () => {
    const { operations } = renderEditor();

    const saved = await operations.save("Requested");
    const read = await operations.read("Draft");

    expect(saved).toBe("Acknowledged");
    expect(read).toBe("Saved read");
    expect(operations.matchesSaved("Same", "Same")).toBe(true);
    expect(operations.matchesSaved("Saved", "Different")).toBe(false);
    expect(operations.rebase?.("Saved", "Original")).toBe("Saved");
    expect(operations.maybeAuthority?.()).toBe(1);
  });

  it("should publish completed edits and close once saved", () => {
    const { operations, onCompleted, close } = renderEditor();

    operations.onCompleted?.("Before", "After");
    operations.onSaved("Acknowledged", "Requested");

    expect(onCompleted).toHaveBeenCalledWith("Before", "After");
    expect(close).toHaveBeenCalledOnce();
  });

  it("should return focus after disposal", async () => {
    const { returnFocus, view } = renderEditor();

    view.unmount();
    await Promise.resolve();

    expect(returnFocus).toHaveBeenCalledOnce();
  });

  it("should validate before submission", async () => {
    const user = userEvent.setup();
    const { refs, input } = renderValidatedEditor();
    await user.clear(input);

    await user.click(screen.getByRole("button", { name: "Save" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Required text");
    expect(input).toHaveFocus();
    expect(refs.save.commit).not.toHaveBeenCalled();
  });

  it("should clear validation feedback when the text changes", async () => {
    const user = userEvent.setup();
    const { input } = renderValidatedEditor();
    await user.clear(input);
    await user.click(screen.getByRole("button", { name: "Save" }));

    await user.type(input, "Corrected");

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should return focus to the preserved text after a rejected save", () => {
    const { refs, input } = renderValidatedEditor();
    refs.setPending(true);
    refs.setError("Save failed");

    refs.setPending(false);

    expect(input).toHaveFocus();
  });

  it("should focus save feedback after an uncertain save", () => {
    const { refs } = renderValidatedEditor();
    refs.setError("Save failed");
    refs.setPending(true);
    refs.setRecovery("uncertain");
    refs.setUnavailable("Read saved content before continuing.");

    refs.setPending(false);

    expect(screen.getByText("Save failed").parentElement).toHaveFocus();
  });

  it("should read saved content after an uncertain save", async () => {
    const user = userEvent.setup();
    const { refs } = renderUncertainEditor();

    await user.click(screen.getByRole("button", { name: "Read saved content" }));

    expect(refs.save.reconcile).toHaveBeenCalledOnce();
  });

  it("should refuse dismissal while saved content is unresolved", () => {
    const { refs, close } = renderUncertainEditor();

    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));

    expect(refs.save.cancel).not.toHaveBeenCalled();
    expect(close).not.toHaveBeenCalled();
  });

  it("should recover ownership when authority is missing", async () => {
    const user = userEvent.setup();
    const { setAuthority, recover } = renderUncertainEditor();
    setAuthority(undefined);

    await user.click(screen.getByRole("button", { name: "Recover" }));

    expect(recover).toHaveBeenCalledOnce();
  });

  it("should cancel and close when dismissed with resolved content", () => {
    const { refs, close } = renderValidatedEditor();

    fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));

    expect(refs.save.cancel).toHaveBeenCalledOnce();
    expect(close).toHaveBeenCalledOnce();
  });

  it("should tolerate completed edits without a listener", () => {
    renderValidatedEditor();

    expect(() => vi.mocked(createContentSave<string>).mock.lastCall?.[0].onCompleted?.("Before", "After")).not.toThrow();
  });

  function renderEditor(singleLine = true) {
    const refs = buildContentSave<string>();
    vi.mocked(createContentSave<string>).mockReturnValue(refs.save);
    const close = vi.fn();
    const onCompleted = vi.fn();
    const returnFocus = vi.fn();
    const view = render(() => (
      <TextEditor
        heading="Edit saved text"
        label="Text"
        text="Original"
        singleLine={singleLine}
        save={vi.fn().mockResolvedValue("Acknowledged")}
        read={vi.fn().mockResolvedValue("Saved read")}
        onClose={close}
        onCompleted={onCompleted}
        onBlock={vi.fn()}
        returnFocus={returnFocus}
        ownership={{ maybeAuthority: 1, reason: "Unavailable", recoveryLabel: "Recover", pending: false, recover: vi.fn() }}
      />
    ));
    const operations = vi.mocked(createContentSave<string>).mock.lastCall?.[0];
    if (operations === undefined) throw new Error("Content operations were not supplied");
    return { refs, close, onCompleted, returnFocus, operations, view };
  }

  function renderValidatedEditor() {
    const refs = buildContentSave<string>();
    vi.mocked(createContentSave<string>).mockReturnValue(refs.save);
    const close = vi.fn();
    const [authority, setAuthority] = createSignal<number | undefined>(1);
    const recover = vi.fn();
    render(() => (
      <TextEditor
        heading="Edit"
        label="Text"
        text="Original"
        save={vi.fn()}
        read={vi.fn()}
        onClose={close}
        onBlock={vi.fn()}
        returnFocus={vi.fn()}
        validate={(text) => (text === "" ? "Required text" : undefined)}
        ownership={{ maybeAuthority: authority(), reason: "Retained draft", recoveryLabel: "Recover", pending: false, recover }}
      />
    ));
    return { refs, close, setAuthority, recover, input: screen.getByRole("textbox", { name: "Text" }) };
  }

  function renderUncertainEditor() {
    const editor = renderValidatedEditor();
    editor.refs.setError("Save failed");
    editor.refs.setRecovery("uncertain");
    editor.refs.setUnavailable("Read saved content before continuing.");
    return editor;
  }
});
