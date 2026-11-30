import { fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent, type UserEvent } from "@testing-library/user-event";
import { Show, createRoot, createSignal } from "solid-js";
import { afterEach, describe, expect, it, vi } from "vitest";
import { PhotoSlot } from "../../../src/features/albums/workspace/PhotoSlot";
import { createPlacementSession } from "../../../src/features/albums/workspace/PlacementSession";
import type { PlacementSnapshot, SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import { photoDragType, type PhotoChoice } from "../../../src/features/albums/workspace/PhotoDrag";
import { createCaptionEditing } from "../../../src/features/albums/workspace/PhotoCaption";
import { RetainedCaption } from "../../../src/features/albums/workspace/RetainedCaption";
import { buildPlacementSession } from "./PlacementSessionStub";

const photo = {
  id: "photo",
  filename: "Mountains.jpg",
  width: 400,
  height: 200,
  capturedLocal: null,
  caption: null,
  thumbnail: { url: "/photo.jpg", width: 400, height: 200 },
};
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
    { kind: "spread", captionCorner: "top_left", id: "p", slotId: "s", photoId: "photo", transform: { x: 0, y: 0, zoom: 2, mirrored: false } },
  ],
};
const spread = { kind: "spread", id: "spread" } as const;

type Session = ReturnType<typeof createPlacementSession>;
type SlotProps = Parameters<typeof PhotoSlot>[0];

describe("on-slot photo editing", () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("should focus an explicitly highlighted saved-photo frame without issuing a placement command", () => {
    const refs = buildPlacementSession();

    render(() => (
      <PhotoSlot
        slotId="s"
        label="Photo slot 1"
        width={200}
        height={200}
        session={refs.session}
        placement={undefined}
        photo={undefined}
        choice={undefined}
        onChoose={vi.fn()}
        unavailable={undefined}
        readerOpen={true}
        highlighted
      />
    ));

    expect(screen.getByRole("group", { name: "Photo slot 1" })).toHaveFocus();
    expect(screen.getByRole("group", { name: "Photo slot 1" })).toHaveAttribute("aria-current", "true");
    expect(refs.session.edit).not.toHaveBeenCalled();
  });

  it("should expose a failed photograph", async () => {
    renderSlot(await loadSession());

    fireEvent.error(screen.getByRole("img", { name: photo.filename }));

    expect(screen.getByRole("alert")).toHaveTextContent("Photograph could not be loaded.");
  });

  it("should retry a failed photograph without repeating placement writes", async () => {
    const user = userEvent.setup();
    const write = vi.fn();
    renderSlot(await loadSession(initial, write));
    const image = screen.getByRole("img", { name: photo.filename });
    fireEvent.error(image);

    await user.click(screen.getByRole("button", { name: "Retry photograph" }));

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(image.getAttribute("src")).toContain("retry=1");
    expect(write).not.toHaveBeenCalled();
  });

  it("should preserve the native caret when reading caption input", async () => {
    const { user } = await renderCaption("Saved");
    const editor = await editCaption(user);
    editor.textContent = "  山\n\n ";
    const selection = requireSelection();
    selection.selectAllChildren(editor);
    selection.collapseToEnd();
    const before = selection.getRangeAt(0).cloneRange();

    fireEvent.input(editor);

    const after = selection.getRangeAt(0);
    expect(after.collapsed).toBe(true);
    expect(after.startContainer).toBe(before.startContainer);
    expect(after.startOffset).toBe(before.startOffset);
  });

  it("should not commit a caption while the pointer stays inside it", async () => {
    const { user, save } = await renderCaption("Saved");
    const editor = await editCaption(user);
    vi.spyOn(editor, "getBoundingClientRect").mockReturnValue(new DOMRect(10, 10, 20, 20));
    enterCaption(editor, "Changed");

    await user.pointer({ target: document.body, coords: { clientX: 20, clientY: 20 } });

    expect(save).not.toHaveBeenCalled();
    expect(screen.getByRole("textbox", { name: "Caption for Mountains.jpg" })).toBeInTheDocument();
  });

  it.each([
    { edge: "left", x: 5, y: 20 },
    { edge: "right", x: 35, y: 20 },
    { edge: "top", x: 20, y: 5 },
    { edge: "bottom", x: 20, y: 35 },
  ])("should commit a caption once when the pointer moves past the $edge edge", async ({ x, y }) => {
    const text = "  山\n\n ";
    const { user, save } = await renderCaption("Saved", vi.fn().mockResolvedValue(undefined), vi.fn().mockResolvedValue(text));
    const editor = await editCaption(user);
    vi.spyOn(editor, "getBoundingClientRect").mockReturnValue(new DOMRect(10, 10, 20, 20));
    enterCaption(editor, text);

    await user.pointer({ target: document.body, coords: { clientX: x, clientY: y } });
    await waitUntilEditorClosed();

    expect(save).toHaveBeenCalledExactlyOnceWith(photo.id, text);
  });

  it.each([
    { departure: "pointer", depart: leaveCaption },
    { departure: "blur", depart: (user: UserEvent) => user.tab() },
  ])("should not write composed text while composition is active after a $departure departure", async ({ depart }) => {
    const { user, save } = await renderCaption("Saved");
    const editor = await editCaption(user);
    fireEvent.compositionStart(editor);
    enterCaption(editor, "桜");

    await depart(user);

    expect(save).not.toHaveBeenCalled();
    expect(editor).toHaveTextContent("桜");
  });

  it.each([
    { departure: "pointer", depart: leaveCaption },
    { departure: "blur", depart: (user: UserEvent) => user.tab() },
  ])("should write composed text once when composition ends after a $departure departure", async ({ depart }) => {
    const { user, save } = await renderCaption("Saved", vi.fn().mockResolvedValue(undefined), vi.fn().mockResolvedValue("桜"));
    const editor = await editCaption(user);
    fireEvent.compositionStart(editor);
    enterCaption(editor, "桜");
    await depart(user);

    fireEvent.compositionEnd(editor);
    await waitUntilEditorClosed();

    expect(save).toHaveBeenCalledExactlyOnceWith(photo.id, "桜");
  });

  it("should keep editing composed text when composition ends without a departure", async () => {
    const { user, save } = await renderCaption("Saved");
    const editor = await editCaption(user);
    fireEvent.compositionStart(editor);
    enterCaption(editor, "桜");

    fireEvent.compositionEnd(editor);

    expect(save).not.toHaveBeenCalled();
    expect(screen.getByRole("textbox", { name: "Caption for Mountains.jpg" })).toHaveTextContent("桜");
  });

  it("should discard composed text when Escape follows a deferred departure", async () => {
    const { user, save } = await renderCaption("Saved");
    const editor = await editCaption(user);
    fireEvent.compositionStart(editor);
    enterCaption(editor, "桜");
    await leaveCaption(user);

    await user.keyboard("{Escape}");
    fireEvent.compositionEnd(editor);

    expect(save).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Edit caption for Mountains.jpg" })).toHaveTextContent("Saved");
  });

  it("should explain unavailable native caption editing without presenting an empty saved caption or sending a write", async () => {
    vi.spyOn(window, "getSelection").mockReturnValue(null);

    const { save } = await renderCaption("Saved", vi.fn());

    const caption = screen.getByRole("button", { name: "Edit caption for Mountains.jpg" });
    expect(caption).toHaveTextContent("Saved");
    expect(caption).toHaveAttribute("aria-disabled", "true");
    expect(caption).toHaveAccessibleDescription("Caption editing is not supported by this browser.");
    expect(save).not.toHaveBeenCalled();
  });

  it("should not open caption editing when native selection is unavailable", async () => {
    vi.spyOn(window, "getSelection").mockReturnValue(null);
    const { user, save } = await renderCaption("Saved", vi.fn());
    const caption = screen.getByRole("button", { name: "Edit caption for Mountains.jpg" });

    await user.click(caption);
    fireEvent.input(caption);

    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(save).not.toHaveBeenCalled();
  });

  it("should bind caption writes to the current photo after replacement in the same slot", async () => {
    const user = userEvent.setup();
    const replacement = { ...photo, id: "replacement", filename: "Replacement.jpg", caption: "Replacement caption" };
    const save = vi.fn().mockResolvedValue(undefined);
    const session = await loadSession();
    renderSlot(session, {
      get photo() {
        return session.placements()[0]?.photoId === photo.id ? photo : replacement;
      },
      captions: createCaptionEditingInRoot(save, vi.fn().mockResolvedValue("Changed replacement")),
    });
    session.reconcile({ ...initial, placements: initial.placements.map((row) => ({ ...row, photoId: replacement.id })) });
    const editor = await editCaption(user, "Replacement.jpg");
    enterCaption(editor, "Changed replacement");

    await user.tab();
    await waitUntilEditorClosed();

    expect(save).toHaveBeenCalledExactlyOnceWith(replacement.id, "Changed replacement");
    expect(session.placements()[0]).toEqual({ ...initial.placements[0], photoId: replacement.id });
  });

  describe("retained drafts", () => {
    it("should focus the retained caption alert when the slot with the focused caption unmounts", async () => {
      const { setVisible } = await renderRetainable();

      setVisible(false);

      expect(screen.getByRole("alert")).toHaveFocus();
    });

    it("should restore the draft and caption focus when the slot remounts", async () => {
      const { setVisible, save, returnFocus } = await renderRetainable();

      setVisible(false);
      setVisible(true);

      const editor = screen.getByRole("textbox", { name: "Caption for Mountains.jpg" });
      expect(editor.textContent).toBe("Draft");
      expect(editor).toHaveFocus();
      expect(returnFocus).not.toHaveBeenCalled();
      expect(save).not.toHaveBeenCalled();
    });

    it("should cancel a restored caption draft with Escape", async () => {
      const { user, setVisible, save } = await renderRetainable();
      setVisible(false);
      setVisible(true);

      await user.keyboard("{Escape}");

      expect(screen.getByRole("button", { name: "Add caption for Mountains.jpg" })).toBeInTheDocument();
      expect(save).not.toHaveBeenCalled();
    });

    it("should keep focus on another control when the slot unmounts", async () => {
      const { user, setVisible, save } = await renderRetainable();
      await user.click(screen.getByRole("button", { name: "Other action" }));

      setVisible(false);

      expect(screen.getByRole("button", { name: "Other action" })).toHaveFocus();
      expect(save).toHaveBeenCalledExactlyOnceWith(photo.id, "Draft");
    });

    it("should restore the saving draft without taking focus from another control", async () => {
      const { user, setVisible, save, returnFocus } = await renderRetainable();
      await user.click(screen.getByRole("button", { name: "Other action" }));

      setVisible(false);
      setVisible(true);

      expect(screen.getByRole("textbox", { name: "Caption for Mountains.jpg" }).textContent).toBe("Draft");
      expect(screen.getByRole("button", { name: "Other action" })).toHaveFocus();
      expect(returnFocus).not.toHaveBeenCalled();
      expect(save).toHaveBeenCalledOnce();
    });

    it("should close the restored caption once its save is acknowledged", async () => {
      const { user, setVisible, acknowledge } = await renderRetainable();
      await user.click(screen.getByRole("button", { name: "Other action" }));
      setVisible(false);
      setVisible(true);

      acknowledge();
      await waitUntilEditorClosed();

      expect(screen.getByRole("button", { name: "Other action" })).toHaveFocus();
    });

    async function renderRetainable() {
      const user = userEvent.setup();
      const acknowledgement = createDeferred<undefined>();
      const save = vi.fn(() => acknowledgement.promise);
      const captions = createCaptionEditingInRoot(save);
      const caption = { photoId: photo.id, save: captions.getPhotoSave(photo.id) };
      const returnFocus = vi.fn();
      const session = await loadSession();
      const [visible, setVisible] = createSignal(true);
      render(() => (
        <>
          <button type="button">Other action</button>
          <Show when={visible()} fallback={<RetainedCaption caption={caption} focus={captions.focus} returnFocus={returnFocus} />}>
            <PhotoSlot
              slotId="s"
              label="Photo slot 1"
              width={200}
              height={200}
              placement={session.placements()[0]}
              photo={photo}
              session={session}
              choice={undefined}
              onChoose={vi.fn()}
              unavailable={undefined}
              readerOpen={false}
              captions={captions}
            />
          </Show>
        </>
      ));
      await user.click(screen.getByRole("button", { name: "Add caption for Mountains.jpg" }));
      enterCaption(screen.getByRole("textbox", { name: "Caption for Mountains.jpg" }), "Draft");
      return {
        user,
        save,
        returnFocus,
        setVisible,
        acknowledge: () => {
          acknowledgement.resolve(undefined);
        },
      };
    }
  });

  describe("caption commits", () => {
    const departures = {
      blur: (user: UserEvent) => user.tab(),
      "pointer departure": leaveCaption,
    };

    it("should focus the caption editor with the caret inside when Enter begins editing", async () => {
      const { user } = await renderCommittable("Saved", "Saved");

      const editor = await beginWithEnter(user);

      expect(editor).toHaveFocus();
      expect(editor.contains(window.getSelection()?.focusNode ?? null)).toBe(true);
    });

    it.each([
      { trigger: "pointer departure", text: "  山\n\n ", name: "Edit caption for Mountains.jpg", label: "  山\n\n " },
      { trigger: "blur", text: "", name: "Add caption for Mountains.jpg", label: "Add caption" },
    ] as const)("should commit changed caption text=$text once on $trigger", async ({ trigger, text, name, label }) => {
      const { user, save, read, session } = await renderCommittable("Saved", text);
      enterCaption(await beginWithEnter(user), text);

      await departures[trigger](user);
      await waitUntilEditorClosed();

      expect(save).toHaveBeenCalledExactlyOnceWith(photo.id, text);
      expect(read).toHaveBeenCalledExactlyOnceWith(photo.id);
      expect(session.placements()[0]).toEqual(initial.placements[0]);
      expect(screen.getByRole("button", { name }).textContent).toBe(label);
    });

    it.each([
      { trigger: "blur", text: "Saved", original: "Saved", name: "Edit caption for Mountains.jpg", label: "Saved" },
      { trigger: "blur", text: "Saved\n", original: "Saved\n", name: "Edit caption for Mountains.jpg", label: "Saved\n" },
      { trigger: "pointer departure", text: "", original: "", name: "Add caption for Mountains.jpg", label: "Add caption" },
    ] as const)("should close unchanged caption text=$text on $trigger without writing", async ({ trigger, text, original, name, label }) => {
      const { user, save, read, session } = await renderCommittable(original, original);
      enterCaption(await beginWithEnter(user), text);

      await departures[trigger](user);
      await waitUntilEditorClosed();

      expect(save).not.toHaveBeenCalled();
      expect(read).not.toHaveBeenCalled();
      expect(session.placements()[0]).toEqual(initial.placements[0]);
      expect(screen.getByRole("button", { name }).textContent).toBe(label);
    });

    it("should discard an edited caption on Escape and ignore a later departure", async () => {
      const { user, save, read } = await renderCommittable("Saved", "Saved");
      enterCaption(await beginWithEnter(user), "Changed");

      await user.keyboard("{Escape}");
      await leaveCaption(user);

      expect(save).not.toHaveBeenCalled();
      expect(read).not.toHaveBeenCalled();
      expect(screen.getByRole("button", { name: "Edit caption for Mountains.jpg" }).textContent).toBe("Saved");
    });

    async function renderCommittable(original: string, saved: string) {
      const user = userEvent.setup();
      const save = vi.fn().mockResolvedValue(undefined);
      const read = vi.fn<(id: string) => Promise<string>>().mockResolvedValue(saved);
      const session = await loadSession();
      const [caption, setCaption] = createSignal(original);
      const captions = createRoot(() =>
        createCaptionEditing({
          save,
          read: async (id) => {
            const value = await read(id);
            setCaption(value);
            return value;
          },
          onBlock: vi.fn(),
        }),
      );
      renderSlot(session, {
        get photo() {
          return { ...photo, caption: caption() };
        },
        captions,
      });
      return { user, save, read, session };
    }

    async function beginWithEnter(user: UserEvent) {
      await user.tab();
      await user.tab();
      await user.keyboard("{Enter}");
      return screen.getByRole("textbox", { name: "Caption for Mountains.jpg" });
    }
  });

  describe.each([
    { selected: "top_right", alternative: "top_left" },
    { selected: "bottom_left", alternative: "top_right" },
    { selected: "bottom_right", alternative: "bottom_left" },
    { selected: "top_left", alternative: "bottom_right" },
  ] as const)("caption corner $selected", ({ selected, alternative }) => {
    const placed = { ...initial, placements: initial.placements.map((row) => ({ ...row, captionCorner: selected })) };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, captionCorner: alternative })) };

    it("should offer only the three alternative corners", async () => {
      await renderCorner();

      expect(screen.queryByRole("button", { name: `Move caption to ${selected.replace("_", " ")}` })).not.toBeInTheDocument();
      expect(screen.getAllByRole("button", { name: /^Move caption to / })).toHaveLength(3);
      expect(screen.getByRole("button", { name: "Edit caption for Mountains.jpg" })).toHaveTextContent("Saved caption");
    });

    it(`should save ${alternative} without changing the caption text or transform`, async () => {
      const user = userEvent.setup();
      const { editPlacements, session } = await renderCorner();

      await user.click(screen.getByRole("button", { name: `Move caption to ${alternative.replace("_", " ")}` }));
      await waitUntilSettled(session);

      expect(editPlacements).toHaveBeenCalledWith("album", spread, { operation: "captionCorner", placementId: "p", captionCorner: alternative });
      expect(session.snapshot()).toEqual(saved);
      expect(screen.getByRole("button", { name: "Edit caption for Mountains.jpg" })).toHaveTextContent("Saved caption");
    });

    async function renderCorner() {
      const editPlacements = vi.fn().mockResolvedValue(saved);
      const session = await loadSession(placed, editPlacements);
      renderSlot(session, { photo: { ...photo, caption: "Saved caption" }, captions: createCaptionEditingInRoot(vi.fn(), vi.fn()) });
      return { editPlacements, session };
    }
  });

  it("should keep captions read-only in Reader", async () => {
    const user = userEvent.setup();
    const save = vi.fn();
    renderSlot(await loadSession(), { readerOpen: true, photo: { ...photo, caption: "Saved" }, captions: createCaptionEditingInRoot(save) });

    await leaveCaption(user);
    await user.click(screen.getByText("Saved"));

    expect(screen.queryByRole("button", { name: "Edit caption for Mountains.jpg" })).not.toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(save).not.toHaveBeenCalled();
  });

  it("should hide an empty caption placeholder in Reader", async () => {
    renderSlot(await loadSession(), { readerOpen: true, photo: { ...photo, caption: "" }, captions: createCaptionEditingInRoot() });

    expect(screen.queryByText("Add caption")).not.toBeInTheDocument();
  });

  it("should explain and ignore caption edits while another resource saves", async () => {
    const user = userEvent.setup();
    renderSlot(await loadSession(), {
      unavailable: "Saving another resource.",
      photo: { ...photo, caption: "Saved" },
      captions: createCaptionEditingInRoot(),
    });
    const label = screen.getByRole("button", { name: "Edit caption for Mountains.jpg" });

    await user.click(label);

    expect(label).toHaveAttribute("aria-disabled", "true");
    expect(label).toHaveAccessibleDescription("Saving another resource.");
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  });

  it.each([
    { key: "Tab", keys: "{Tab}", editing: false },
    { key: "Space", keys: " ", editing: true },
  ])("should begin caption editing from the label on $key only for activation keys", async ({ keys, editing }) => {
    const { user } = await renderCaption("Saved");
    await user.tab();
    await user.tab();

    await user.keyboard(keys);

    expect(screen.queryByRole("textbox", { name: "Caption for Mountains.jpg" }) !== null).toBe(editing);
  });

  it("should keep the caption editor open for clicks and non-Escape keys", async () => {
    const { user, save } = await renderCaption("Saved");
    const editor = await editCaption(user);

    await user.click(editor);
    await user.keyboard("{ArrowLeft}");

    expect(screen.getByRole("textbox", { name: "Caption for Mountains.jpg" })).toHaveFocus();
    expect(save).not.toHaveBeenCalled();
  });

  it("should preserve an unchanged draft against live caption text changes", async () => {
    const user = userEvent.setup();
    const save = vi.fn().mockResolvedValue(undefined);
    const [text, setText] = createSignal("Saved");
    renderSlot(await loadSession(), {
      get photo() {
        return { ...photo, caption: text() };
      },
      captions: createCaptionEditingInRoot(save),
    });
    await editCaption(user);
    setText("New authoritative caption");

    await leaveCaption(user);

    expect(save).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Edit caption for Mountains.jpg" })).toHaveTextContent("New authoritative caption");
  });

  describe("caption retry", () => {
    it("should retain rejected caption text and ignore Escape while awaiting acknowledgement", async () => {
      const { user, editor } = await renderAwaitingRetry();

      await user.keyboard("{Escape}");

      expect(editor).toBeInTheDocument();
      expect(editor).toHaveAttribute("contenteditable", "false");
    });

    it("should close the caption once the retried save is acknowledged", async () => {
      const { save, acknowledge } = await renderAwaitingRetry();

      acknowledge();
      await waitUntilEditorClosed();

      expect(save).toHaveBeenCalledTimes(2);
    });

    async function renderAwaitingRetry() {
      const acknowledgement = createDeferred<undefined>();
      const save = vi.fn().mockRejectedValueOnce(new Error("uncertain")).mockReturnValueOnce(acknowledgement.promise);
      const { user } = await renderCaption("Original", save, vi.fn().mockResolvedValue("Original"));
      const editor = await editCaption(user);
      enterCaption(editor, "Draft");
      await user.tab();
      await user.click(await screen.findByRole("button", { name: "Read saved caption" }));
      await user.click(await screen.findByRole("button", { name: "Retry caption" }));
      return {
        user,
        save,
        editor,
        acknowledge: () => {
          acknowledgement.resolve(undefined);
        },
      };
    }
  });

  it.each([false, true])("should let mirror supersede an unfocused wheel burst with slow acknowledgement %s", async (slow) => {
    vi.useFakeTimers();
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    const acknowledgement = createDeferred<PlacementSnapshot>();
    const transform = { x: 0, y: 0, zoom: 2.2, mirrored: true };
    const saved = { ...initial, placements: initial.placements.map((row) => ({ ...row, transform })) };
    const editPlacements = vi.fn().mockImplementation(() => (slow ? acknowledgement.promise : Promise.resolve(saved)));
    const session = await loadSession(initial, editPlacements);
    renderSlot(session);
    fireEvent.wheel(screen.getByRole("button", { name: "Photo slot 1: Mountains.jpg" }), { deltaY: -100 });

    await user.click(screen.getByRole("button", { name: "Mirror photo in Photo slot 1" }));
    await vi.advanceTimersByTimeAsync(350);
    acknowledgement.resolve(saved);
    await vi.advanceTimersByTimeAsync(350);

    expect(editPlacements).toHaveBeenCalledExactlyOnceWith("album", spread, { operation: "adjust", placementId: "p", transform });
    expect(session.placements()[0]?.transform).toEqual(transform);
  });

  describe("adjustment bursts", () => {
    it("should preview wheel and keyboard bursts locally without writing", async () => {
      const { user, editPlacements, session } = await renderAdjustable();

      await adjust(user);

      expect(editPlacements).not.toHaveBeenCalled();
      expect(session.placements()[0]?.transform.zoom).toBeCloseTo(2.3);
    });

    it("should save completed wheel and keyboard input once when the slot loses focus", async () => {
      const { user, editPlacements, session } = await renderAdjustable();
      await adjust(user);
      const preview = session.placements()[0]?.transform;

      await user.tab();
      await waitUntilSettled(session);

      expect(editPlacements).toHaveBeenCalledExactlyOnceWith("album", spread, { operation: "adjust", placementId: "p", transform: preview });
    });

    it("should mirror through its compact accessible action", async () => {
      const { user, editPlacements, session } = await renderAdjustable();

      await user.click(screen.getByRole("button", { name: "Mirror photo in Photo slot 1" }));
      await waitUntilSettled(session);

      expect(editPlacements).toHaveBeenCalledOnce();
      expect(session.placements()[0]?.transform.mirrored).toBe(true);
      expect(screen.queryByRole("slider")).not.toBeInTheDocument();
    });

    async function renderAdjustable() {
      const user = userEvent.setup();
      const editPlacements = vi
        .fn()
        .mockImplementation((_album, _context, edit: { transform: (typeof initial.placements)[number]["transform"] }) =>
          Promise.resolve({ ...initial, placements: initial.placements.map((row) => ({ ...row, transform: edit.transform })) }),
        );
      const session = await loadSession(initial, editPlacements);
      renderSlot(session);
      return { user, editPlacements, session };
    }

    async function adjust(user: UserEvent) {
      fireEvent.wheel(screen.getByRole("button", { name: "Photo slot 1: Mountains.jpg" }), { deltaY: -100 });
      await user.tab();
      await user.keyboard("{ArrowRight}+");
    }
  });

  describe("pointer pan", () => {
    it("should preview a pan without per-event writes", async () => {
      const { edit, session } = await renderPannable();

      expect(session.placements()[0]?.transform.x).toBe(20);
      expect(edit).not.toHaveBeenCalled();
    });

    it("should restore the saved transform when the pointer is cancelled", async () => {
      const { edit, session, slot } = await renderPannable();

      fireEvent.pointerCancel(slot);

      expect(session.placements()[0]?.transform).toEqual(initial.placements[0]?.transform);
      expect(edit).not.toHaveBeenCalled();
    });

    it("should save the panned transform once on release", async () => {
      const { user, edit, session, slot } = await renderPannable();

      await user.pointer([
        { target: slot, coords: { clientX: 50, clientY: 60 } },
        { keys: "[/MouseLeft]", target: slot },
      ]);
      await waitUntilSettled(session);

      expect(edit).toHaveBeenCalledExactlyOnceWith("album", spread, {
        operation: "adjust",
        placementId: "p",
        transform: { x: 40, y: 50, zoom: 2, mirrored: false },
      });
    });

    async function renderPannable() {
      const user = userEvent.setup();
      const edit = vi.fn().mockResolvedValue(initial);
      const session = await loadSession(initial, edit);
      renderSlot(session);
      const slot = prepareSurface();
      await user.pointer([
        { keys: "[MouseLeft>]", target: slot, coords: { clientX: 10, clientY: 10 } },
        { target: slot, coords: { clientX: 30, clientY: 40 } },
      ]);
      return { user, edit, session, slot };
    }
  });

  describe("moves and drops", () => {
    it("should not choose a move from a pointer click on the move handle", async () => {
      const { user, onChoose, hand } = await renderMovable();

      await user.click(hand);

      expect(onChoose).not.toHaveBeenCalled();
    });

    it("should choose a move from keyboard activation of the move handle", async () => {
      const { user, onChoose, hand } = await renderMovable();
      hand.focus();

      await user.keyboard("{Enter}");

      expect(onChoose).toHaveBeenCalledExactlyOnceWith({ kind: "move", placementId: "p" });
      expect(hand).toHaveAttribute("aria-pressed", "true");
    });

    it("should move the keyboard-chosen placement into the activated destination slot", async () => {
      const { user, edit, session, hand } = await renderMovable();
      hand.focus();
      await user.keyboard("{Enter}");

      await user.click(prepareSurface());
      await waitUntilSettled(session);

      expect(edit).toHaveBeenCalledExactlyOnceWith("album", spread, { operation: "move", placementId: "p", slotId: "s" });
    });

    it("should start a native drag with the move payload", async () => {
      const { hand } = await renderMovable();
      const image = screen.getByRole("img", { name: "Mountains.jpg" });
      Object.defineProperties(image, { complete: { value: true }, naturalWidth: { value: 1600 } });
      prepareSurface();
      vi.spyOn(image, "getBoundingClientRect").mockReturnValue(new DOMRect(-300, -100, 800, 400));
      vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockImplementation(
        vi.fn().mockReturnValue({ scale: vi.fn(), translate: vi.fn(), drawImage: vi.fn() }),
      );
      const dataTransfer = { setData: vi.fn(), setDragImage: vi.fn(), effectAllowed: "none" };

      fireEvent.dragStart(hand, { dataTransfer });

      expect(dataTransfer.setData).toHaveBeenCalledWith(photoDragType, JSON.stringify({ kind: "move", placementId: "p" }));
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    });

    it.each([
      { types: [photoDragType], accepted: true },
      { types: ["text/plain"], accepted: false },
    ])("should accept a drag over the slot with types $types: $accepted", async ({ types, accepted }) => {
      await renderMovable();

      const proceeded = fireEvent.dragOver(prepareSurface(), { dataTransfer: { types } });

      expect(proceeded).toBe(!accepted);
    });

    it("should place a photo dropped onto the slot", async () => {
      const { edit, session } = await renderMovable();

      fireEvent.drop(prepareSurface(), { dataTransfer: { getData: () => JSON.stringify({ kind: "photo", photoId: "new" }) } });
      await waitUntilSettled(session);

      expect(edit).toHaveBeenCalledExactlyOnceWith("album", spread, { operation: "place", photoId: "new", slotId: "s" });
    });

    async function renderMovable() {
      const user = userEvent.setup();
      const edit = vi.fn().mockResolvedValue(initial);
      const onChoose = vi.fn();
      const session = await loadSession(initial, edit);
      const [choice, setChoice] = createSignal<PhotoChoice>();
      renderSlot(session, {
        get choice() {
          return choice();
        },
        onChoose: (next) => {
          setChoice(next);
          onChoose(next);
        },
      });
      return { user, edit, onChoose, session, hand: screen.getByRole("button", { name: "Move photo from Photo slot 1" }) };
    }
  });

  it("should remove the photo through its action", async () => {
    const user = userEvent.setup();
    const edit = vi.fn().mockResolvedValue(initial);
    const session = await loadSession(initial, edit);
    renderSlot(session);

    await user.click(screen.getByRole("button", { name: "Remove photo from Photo slot 1" }));
    await waitUntilSettled(session);

    expect(edit).toHaveBeenCalledExactlyOnceWith("album", spread, { operation: "remove", placementId: "p" });
  });

  it.each([
    { input: "Enter without a chosen photo", act: (user: UserEvent) => user.keyboard("{Enter}") },
    { input: "Tab", act: (user: UserEvent) => user.tab() },
    { input: "Alt+ArrowRight", act: (user: UserEvent) => user.keyboard("{Alt>}{ArrowRight}{/Alt}") },
    {
      input: "pointer move without a press",
      act: (user: UserEvent) => user.pointer({ target: prepareSurface(), coords: { clientX: 30, clientY: 30 } }),
    },
    { input: "secondary button press and release", act: (user: UserEvent) => user.pointer({ keys: "[MouseRight]", target: prepareSurface() }) },
    { input: "pointer cancellation without a pan", act: () => fireEvent.pointerCancel(prepareSurface()) },
    { input: "drop without data", act: () => fireEvent.drop(prepareSurface()) },
  ])("should ignore $input on the slot", async ({ act }) => {
    const user = userEvent.setup();
    const edit = vi.fn().mockResolvedValue(initial);
    const session = await loadSession(initial, edit);
    renderSlot(session);
    await user.tab();

    await act(user);
    await waitUntilSettled(session);

    expect(edit).not.toHaveBeenCalled();
    expect(session.placements()[0]).toEqual(initial.placements[0]);
  });

  it("should ignore adjustment keys while the photo metadata is unavailable", async () => {
    const user = userEvent.setup();
    const edit = vi.fn();
    renderSlot(await loadSession(initial, edit), { photo: undefined });
    await user.tab();

    await user.keyboard("+");

    expect(edit).not.toHaveBeenCalled();
  });

  it("should explain that dragging waits for the photo to load", async () => {
    renderSlot(await loadSession(), { photo: undefined });

    fireEvent.dragStart(screen.getByRole("button", { name: "Move photo from Photo slot 1" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Wait for the photo to load, or use keyboard selection");
  });

  it("should cancel a pending wheel burst on teardown", async () => {
    const edit = vi.fn();
    const view = renderSlot(await loadSession(initial, edit));
    vi.useFakeTimers();
    fireEvent.wheel(screen.getByRole("button", { name: "Photo slot 1: Mountains.jpg" }), { deltaY: 10 });

    view.unmount();
    vi.advanceTimersByTime(300);

    expect(edit).not.toHaveBeenCalled();
  });

  describe("retained transforms", () => {
    const retained = {
      kind: "spread" as const,
      captionCorner: "top_left" as const,
      id: "p",
      slotId: "s",
      photoId: "photo",
      transform: { x: 900, y: 0, zoom: 2, mirrored: false },
    };

    it("should start a pan from the bounded destination crop", async () => {
      const { session } = await renderRetainedPan();

      expect(session.placements()[0]?.transform.x).toBe(280);
    });

    it("should restore the original retained transform on cancellation", async () => {
      const { edit, session, slot } = await renderRetainedPan();

      fireEvent.pointerCancel(slot);

      expect(session.placements()[0]?.transform).toEqual(retained.transform);
      expect(edit).not.toHaveBeenCalled();
    });

    async function renderRetainedPan() {
      const user = userEvent.setup();
      const edit = vi.fn();
      const session = await loadSession({ ...initial, placements: [retained] }, edit);
      renderSlot(session);
      const slot = prepareSurface();
      await user.pointer([
        { keys: "[MouseLeft>]", target: slot, coords: { clientX: 30, clientY: 10 } },
        { target: slot, coords: { clientX: 10, clientY: 10 } },
      ]);
      return { edit, session, slot };
    }
  });

  it.each([
    { input: "wheel", act: (_user: UserEvent, slot: HTMLElement) => fireEvent.wheel(slot, { deltaY: 10 }) },
    {
      input: "adjustment key",
      act: async (user: UserEvent) => {
        await user.tab();
        await user.keyboard("+");
      },
    },
    { input: "pointer press", act: (user: UserEvent, slot: HTMLElement) => user.pointer({ keys: "[MouseLeft>]", target: slot }) },
  ])("should keep an empty slot free of $input adjustments", async ({ act }) => {
    const user = userEvent.setup();
    const edit = vi.fn();
    const session = await loadSession({ ...initial, placements: [] }, edit);
    renderSlot(session, { placement: undefined, photo: undefined });

    await act(user, screen.getByRole("button", { name: "Photo slot 1: empty" }));

    expect(edit).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Photo slot 1: empty" })).toBeEnabled();
  });
});

async function loadSession(snapshot: SpreadSnapshot = initial, editPlacements = vi.fn().mockResolvedValue(initial)) {
  const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn().mockResolvedValue(snapshot), editPlacements }, vi.fn()));
  await session.load("album", spread);
  return session;
}

function renderSlot(session: Session, overrides: Partial<SlotProps> = {}) {
  return render(() => (
    <PhotoSlot
      slotId="s"
      label="Photo slot 1"
      width={200}
      height={200}
      session={session}
      onChoose={vi.fn()}
      unavailable={undefined}
      readerOpen={false}
      {...overrides}
      placement={"placement" in overrides ? overrides.placement : session.placements()[0]}
      photo={"photo" in overrides ? overrides.photo : photo}
      choice={overrides.choice}
    />
  ));
}

function createCaptionEditingInRoot(save = vi.fn().mockResolvedValue(undefined), read = vi.fn().mockResolvedValue("")) {
  return createRoot(() => createCaptionEditing({ save, read, onBlock: vi.fn() }));
}

async function renderCaption(caption: string | null, save = vi.fn().mockResolvedValue(undefined), read = vi.fn().mockResolvedValue("")) {
  const user = userEvent.setup();
  const session = await loadSession();
  renderSlot(session, { photo: { ...photo, caption }, captions: createCaptionEditingInRoot(save, read) });
  return { user, session, save, read };
}

async function editCaption(user: UserEvent, filename = "Mountains.jpg") {
  await user.click(screen.getByRole("button", { name: `Edit caption for ${filename}` }));
  return screen.getByRole("textbox", { name: `Caption for ${filename}` });
}

function enterCaption(editor: HTMLElement, text: string) {
  editor.textContent = text;
  fireEvent.input(editor);
}

async function leaveCaption(user: UserEvent) {
  await user.pointer({ target: document.body, coords: { clientX: -1, clientY: -1 } });
}

async function waitUntilEditorClosed() {
  await vi.waitUntil(() => screen.queryByRole("textbox") === null);
}

function prepareSurface() {
  const slot = screen.getByRole("button", { name: "Photo slot 1: Mountains.jpg" });
  Object.defineProperty(slot, "setPointerCapture", { value: vi.fn() });
  vi.spyOn(slot, "getBoundingClientRect").mockReturnValue(new DOMRect(0, 0, 200, 200));
  return slot;
}

async function waitUntilSettled(session: Session) {
  await vi.waitUntil(() => !session.saving());
}

function createDeferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((resolvePromise) => {
    resolve = resolvePromise;
  });
  return { promise, resolve };
}

function requireSelection() {
  const selection = window.getSelection();
  if (selection === null) throw new Error("Native selection unavailable");
  return selection;
}
