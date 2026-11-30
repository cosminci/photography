import { cleanup, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AlbumAuthors } from "../../../src/features/albums/workspace/AlbumAuthors";
import { createContentSave } from "../../../src/features/albums/workspace/ContentSave";
import type { Author } from "../../../src/features/albums/model/Album";
import { buildContentSave } from "./ContentSaveStub";

vi.mock("../../../src/features/albums/workspace/ContentSave", () => ({ createContentSave: vi.fn() }));
afterEach(cleanup);

describe("AlbumAuthors", () => {
  it("should deliver a canonical selection command for a toggled author", async () => {
    const user = userEvent.setup();
    const { refs } = renderAuthors();

    await user.click(screen.getByRole("button", { name: "Mara" }));

    expect(refs.save.begin).toHaveBeenCalledWith(["Mara", "Cosmin"]);
    expect(refs.save.changeDraft).toHaveBeenCalledWith(["Cosmin"]);
    expect(refs.save.commit).toHaveBeenCalledOnce();
  });

  it("should delegate saving and reading to the supplied collaborators", async () => {
    const { operations } = renderAuthors();

    const saved = await operations.save(["Mara"]);
    const read = await operations.read(["Iacob"]);

    expect(saved).toEqual(["Mara"]);
    expect(read).toEqual(["Cosmin"]);
  });

  it.each([
    { left: ["Cosmin", "Mara"], right: ["Mara", "Cosmin"], expected: true },
    { left: ["Cosmin"], right: ["Mara"], expected: false },
    { left: ["Cosmin"], right: ["Cosmin", "Mara"], expected: false },
  ] as const)("should compare saved authors $left with $right as $expected", ({ left, right, expected }) => {
    const { operations } = renderAuthors();

    expect(operations.matchesSaved(left, right)).toBe(expected);
  });

  it("should rebase onto saved authors and expose the supplied authority", () => {
    const { operations } = renderAuthors();

    expect(operations.rebase?.(["Mara"], ["Cosmin"])).toEqual(["Mara"]);
    expect(operations.maybeAuthority?.()).toBe(7);
  });

  it("should publish completed author changes", () => {
    const onCompleted = vi.fn();
    const { operations } = renderAuthors({ onCompleted });

    operations.onCompleted?.(["Cosmin"], ["Mara"]);

    expect(onCompleted).toHaveBeenCalledWith(["Cosmin"], ["Mara"]);
  });

  it("should tolerate completed author changes without a listener", () => {
    const { operations } = renderAuthors();

    expect(() => operations.onCompleted?.(["Cosmin"], ["Mara"])).not.toThrow();
  });

  it("should return focus to the toggled author after saving", async () => {
    const user = userEvent.setup();
    const { operations } = renderAuthors();
    const button = screen.getByRole("button", { name: "Mara" });
    await user.click(button);

    operations.onSaved(["Mara"], ["Cosmin"]);
    await settleFocus();

    expect(button).toHaveFocus();
  });

  it("should focus the author group and block leaving when the toggled author becomes final", async () => {
    const user = userEvent.setup();
    const { refs, operations, onBlock } = renderAuthors();
    await user.click(screen.getByRole("button", { name: "Mara" }));
    refs.setDraft({ original: ["Cosmin", "Mara"], edited: ["Mara"] });

    operations.onSaved(["Mara"], ["Mara"]);
    await settleFocus();

    expect(screen.getByRole("group", { name: "Album authors" })).toHaveFocus();
    expect(screen.getByRole("button", { name: "Mara" })).toBeDisabled();
    expect(onBlock).toHaveBeenLastCalledWith("Resolve the author save before leaving.");
  });

  it("should leave focus outside the author group untouched after saving", async () => {
    const user = userEvent.setup();
    const { operations } = renderAuthors();
    await user.click(screen.getByRole("button", { name: "Mara" }));
    const outside = screen.getByRole("button", { name: "Continue viewing" });
    await user.click(outside);

    operations.onSaved(["Mara"], ["Mara"]);
    await settleFocus();

    expect(outside).toHaveFocus();
  });

  it("should retry a rejected author save", async () => {
    const user = userEvent.setup();
    const { refs } = renderAuthors();
    refs.setError("Rejected authors");

    await user.click(screen.getByRole("button", { name: "Retry authors" }));

    expect(refs.save.commit).toHaveBeenCalledWith(true);
  });

  it("should read saved authors when the outcome is uncertain", async () => {
    const user = userEvent.setup();
    const { refs } = renderAuthors();
    refs.setError("Rejected authors");
    refs.setRecovery("uncertain");

    await user.click(screen.getByRole("button", { name: "Read saved authors" }));

    expect(refs.save.reconcile).toHaveBeenCalledOnce();
  });

  it("should disable recovery while a save is pending", () => {
    const { refs } = renderAuthors();
    refs.setError("Rejected authors");
    refs.setRecovery("uncertain");

    refs.setPending(true);
    refs.setUnavailable("Saving content. Please wait.");

    expect(screen.getByRole("button", { name: "Read saved authors" })).toBeDisabled();
  });

  it("should focus the author group when a pending save fails", () => {
    const { refs } = renderAuthors();
    refs.setError("Rejected authors");
    refs.setPending(true);

    refs.setPending(false);

    expect(screen.getByRole("group", { name: "Album authors" })).toHaveFocus();
  });

  it("should release the leave block when disposed", () => {
    const { onBlock, view } = renderAuthors();

    view.unmount();

    expect(onBlock).toHaveBeenLastCalledWith(undefined);
  });

  function renderAuthors(props: { onCompleted?: (before: readonly Author[], after: readonly Author[]) => void } = {}) {
    const refs = buildContentSave<readonly Author[]>();
    vi.mocked(createContentSave<readonly Author[]>).mockReturnValue(refs.save);
    const save = vi.fn().mockResolvedValue(["Mara"]);
    const read = vi.fn().mockResolvedValue(["Cosmin"]);
    const onBlock = vi.fn();
    const view = render(() => (
      <>
        <AlbumAuthors
          authors={["Mara", "Cosmin"]}
          save={save}
          read={read}
          unavailable={undefined}
          onBlock={onBlock}
          onCompleted={props.onCompleted ?? vi.fn()}
          maybeAuthority={() => 7}
        />
        <button type="button">Continue viewing</button>
      </>
    ));
    const operations = vi.mocked(createContentSave<readonly Author[]>).mock.lastCall?.[0];
    if (operations === undefined) throw new Error("Content operations were not supplied");
    return { refs, operations, onBlock, view };
  }
});

function settleFocus() {
  return new Promise((resolve) => {
    queueMicrotask(() => {
      resolve(undefined);
    });
  });
}
