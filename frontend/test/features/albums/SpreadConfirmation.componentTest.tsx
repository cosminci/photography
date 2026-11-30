import { cleanup, fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { afterEach, describe, expect, it, vi } from "vitest";
import { SpreadConfirmation } from "../../../src/features/albums/workspace/SpreadConfirmation";
import { useDialogs } from "./DialogStub";

useDialogs();
afterEach(cleanup);
describe("SpreadConfirmation", () => {
  it.each([{ deleting: true }, { deleting: false }])("should explain deleting=$deleting with cancel focused", ({ deleting }) => {
    const { dialog } = renderConfirmation(deleting);

    expect(dialog).toHaveTextContent("This spread contains 3 placements");
    expect(screen.getByRole("button", { name: "Cancel" })).toHaveFocus();
  });

  it("should confirm from the confirm command", async () => {
    const user = userEvent.setup();
    const { confirm, cancel } = renderConfirmation();

    await user.click(screen.getByRole("button", { name: "Confirm" }));

    expect(confirm).toHaveBeenCalledOnce();
    expect(cancel).not.toHaveBeenCalled();
  });

  it("should cancel from the cancel command", async () => {
    const user = userEvent.setup();
    const { confirm, cancel } = renderConfirmation();

    await user.click(screen.getByRole("button", { name: "Cancel" }));

    expect(cancel).toHaveBeenCalledOnce();
    expect(confirm).not.toHaveBeenCalled();
  });

  it("should cancel when the dialog is dismissed", () => {
    const { cancel, dialog } = renderConfirmation();

    fireEvent(dialog, new Event("cancel", { cancelable: true }));

    expect(cancel).toHaveBeenCalledOnce();
  });

  it("should protect an in-flight confirmation from dismissal and repetition", () => {
    const { cancel, dialog, setPending } = renderConfirmation();
    setPending(true);

    fireEvent(dialog, new Event("cancel", { cancelable: true }));

    expect(cancel).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Confirm" })).toBeDisabled();
  });

  it("should report a confirmation failure while pending", () => {
    const { setPending, setError } = renderConfirmation();
    setPending(true);

    setError("Confirmation failed");

    expect(screen.getByRole("alert")).toHaveTextContent("Confirmation failed");
  });

  it("should offer retry after a failed confirmation settles", () => {
    const { setPending, setError } = renderConfirmation();
    setPending(true);
    setError("Confirmation failed");

    setPending(false);

    expect(screen.getByRole("button", { name: "Retry confirmation" })).toBeEnabled();
  });

  function renderConfirmation(deleting = true) {
    const [pending, setPending] = createSignal(false);
    const [error, setError] = createSignal<string>();
    const confirm = vi.fn();
    const cancel = vi.fn();
    render(() => <SpreadConfirmation placements={3} deleting={deleting} pending={pending()} error={error()} onConfirm={confirm} onCancel={cancel} />);
    return { confirm, cancel, setPending, setError, dialog: screen.getByRole("alertdialog") };
  }
});
