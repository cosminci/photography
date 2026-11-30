import { cleanup, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { afterEach, describe, expect, it, vi } from "vitest";
import { RetainedCaption } from "../../../src/features/albums/workspace/RetainedCaption";
import { buildContentSave } from "./ContentSaveStub";

afterEach(cleanup);
describe("RetainedCaption", () => {
  it("should focus retained feedback when its photo is requested", () => {
    const { focus, setRequested } = renderRetained();

    setRequested("photo");

    expect(screen.getByRole("alert")).toHaveFocus();
    expect(focus.clear).toHaveBeenCalledOnce();
  });

  it("should save the retained caption", async () => {
    const user = userEvent.setup();
    const { refs } = renderRetained();

    await user.click(screen.getByRole("button", { name: "Save retained caption" }));

    expect(refs.save.commit).toHaveBeenCalledExactlyOnceWith(true);
  });

  it("should cancel the retained caption", async () => {
    const user = userEvent.setup();
    const { refs } = renderRetained();

    await user.click(screen.getByRole("button", { name: "Cancel retained caption" }));

    expect(refs.save.cancel).toHaveBeenCalledOnce();
  });

  it("should disable reading an uncertain caption while pending and explain why", () => {
    const { refs } = renderRetained();
    refs.setRecovery("uncertain");
    refs.setError("Outcome uncertain");

    refs.setUnavailable("Read saved content before continuing.");
    refs.setPending(true);

    expect(screen.getByRole("button", { name: "Read retained caption" })).toBeDisabled();
    expect(screen.getByRole("status")).toHaveTextContent("Read saved content before continuing.");
    expect(screen.getByRole("alert")).toHaveTextContent("Outcome uncertain");
  });

  it("should read an uncertain caption on request", async () => {
    const user = userEvent.setup();
    const { refs } = renderRetained();
    refs.setRecovery("uncertain");

    await user.click(screen.getByRole("button", { name: "Read retained caption" }));

    expect(refs.save.commit).toHaveBeenCalledExactlyOnceWith(true);
  });

  it.each([
    { resolved: true, draft: undefined, returned: 1, requested: 0 },
    { resolved: false, draft: { original: "Saved", edited: "Retained" }, returned: 0, requested: 1 },
  ])("should hand focus back on disposal according to resolved=$resolved", ({ draft, returned, requested }) => {
    const { refs, focus, returnFocus, view } = renderRetained();
    refs.setDraft(draft);
    screen.getByRole("alert").focus();

    view.unmount();

    expect(returnFocus).toHaveBeenCalledTimes(returned);
    expect(focus.request).toHaveBeenCalledTimes(requested);
  });

  it("should leave unrelated focus untouched when retained feedback is disposed", () => {
    const refs = buildContentSave<string>();
    const focus = { requested: () => undefined, request: vi.fn(), clear: vi.fn() };
    const returnFocus = vi.fn();
    const view = render(() => <RetainedCaption caption={{ photoId: "photo", save: refs.save }} focus={focus} returnFocus={returnFocus} />);

    view.unmount();

    expect(returnFocus).not.toHaveBeenCalled();
    expect(focus.request).not.toHaveBeenCalled();
  });

  function renderRetained() {
    const refs = buildContentSave<string>();
    refs.setDraft({ original: "Saved", edited: "Retained" });
    const [requested, setRequested] = createSignal<string>();
    const focus = { requested, request: vi.fn(), clear: vi.fn() };
    const returnFocus = vi.fn();
    const view = render(() => <RetainedCaption caption={{ photoId: "photo", save: refs.save }} focus={focus} returnFocus={returnFocus} />);
    return { refs, focus, setRequested, returnFocus, view };
  }
});
