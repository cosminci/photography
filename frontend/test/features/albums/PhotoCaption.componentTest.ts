import { createRoot } from "solid-js";
import { beforeEach, describe, expect, it, onTestFinished, vi } from "vitest";
import { createCaptionEditing } from "../../../src/features/albums/workspace/PhotoCaption";
import { createContentSave } from "../../../src/features/albums/workspace/ContentSave";
import { buildContentSave } from "./ContentSaveStub";

vi.mock("../../../src/features/albums/workspace/ContentSave", () => ({ createContentSave: vi.fn() }));
describe("PhotoCaption", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("should retain one save owner per photo", () => {
    const { refs, editing } = createEditing();

    const saves = [editing.getPhotoSave("photo"), editing.getPhotoSave("photo")];

    expect({ saves, sessions: editing.sessions(), created: vi.mocked(createContentSave).mock.calls.length }).toEqual({
      saves: [refs.save, refs.save],
      sessions: [{ photoId: "photo", save: refs.save }],
      created: 1,
    });
  });

  it("should scope saves to the photo", async () => {
    const { save, editing } = createEditing();
    editing.getPhotoSave("photo");

    await readOperations().save("Requested caption");

    expect(save).toHaveBeenCalledExactlyOnceWith("photo", "Requested caption");
  });

  it("should scope reads to the photo", async () => {
    const { read, editing } = createEditing();
    editing.getPhotoSave("photo");

    const value = await readOperations().read("Draft");

    expect({ value, reads: read.mock.calls }).toEqual({ value: "Saved caption", reads: [["photo"]] });
  });

  it("should scope completion to the photo", () => {
    const { onCompleted, editing } = createEditing();
    editing.getPhotoSave("photo");

    readOperations().onCompleted?.("Before", "After");

    expect(onCompleted).toHaveBeenCalledExactlyOnceWith("photo", "Before", "After");
  });

  it("should accept saved captions without side effects", () => {
    const { save, read, onCompleted, editing } = createEditing();
    editing.getPhotoSave("photo");

    readOperations().onSaved("Saved", "Draft");

    expect([save, read, onCompleted].map((program) => program.mock.calls.length)).toEqual([0, 0, 0]);
  });

  it.each([
    { left: "Same", right: "Same", matches: true },
    { left: "Before", right: "After", matches: false },
  ])("should compare $left with $right", ({ left, right, matches }) => {
    const { editing } = createEditing();
    editing.getPhotoSave("photo");

    const compared = readOperations().matchesSaved(left, right);

    expect(compared).toBe(matches);
  });

  it("should rebase a draft onto the saved caption", () => {
    const { editing } = createEditing();
    editing.getPhotoSave("photo");

    const rebased = readOperations().rebase?.("Saved", "Draft");

    expect(rebased).toBe("Saved");
  });

  it("should forward the editing authority", () => {
    const { editing } = createEditing();
    editing.getPhotoSave("photo");

    const authority = readOperations().maybeAuthority?.();

    expect(authority).toBe(7);
  });

  it("should request focus for a photo", () => {
    const { editing } = createEditing();

    editing.focus.request("photo");

    expect(editing.focus.requested()).toBe("photo");
  });

  it("should clear a focus request", () => {
    const { editing } = createEditing();
    editing.focus.request("photo");

    editing.focus.clear();

    expect(editing.focus.requested()).toBeUndefined();
  });

  function createEditing() {
    const refs = buildContentSave<string>();
    vi.mocked(createContentSave<string>).mockReturnValue(refs.save);
    const save = vi.fn().mockResolvedValue(undefined);
    const read = vi.fn().mockResolvedValue("Saved caption");
    const onBlock = vi.fn();
    const onCompleted = vi.fn();
    const root = createRoot((dispose) => ({ dispose, editing: createCaptionEditing({ save, read, onBlock, onCompleted, maybeAuthority: () => 7 }) }));
    onTestFinished(root.dispose);
    return { refs, save, read, onCompleted, editing: root.editing };
  }

  function readOperations() {
    return requireProvided(vi.mocked(createContentSave<string>).mock.lastCall?.[0]);
  }
});

function requireProvided<T>(value: T | undefined): T {
  if (value === undefined) throw new Error("Caption save operations were not supplied");
  return value;
}
