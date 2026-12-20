import { fireEvent, render, screen } from "@solidjs/testing-library";
import { createSignal } from "solid-js";
import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { EditorSessionGate } from "../../../src/features/editing/EditorSessionGate";

const nativeMethods = {
  showModal: Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "showModal"),
  close: Object.getOwnPropertyDescriptor(HTMLDialogElement.prototype, "close"),
};
beforeAll(() => {
  HTMLDialogElement.prototype.showModal = function () {
    this.setAttribute("open", "");
    this.querySelector<HTMLElement>("input, button")?.focus();
  };
  HTMLDialogElement.prototype.close = function () {
    this.removeAttribute("open");
  };
});
afterAll(() => {
  for (const [name, descriptor] of Object.entries(nativeMethods)) {
    if (descriptor === undefined) Reflect.deleteProperty(HTMLDialogElement.prototype, name);
    else Object.defineProperty(HTMLDialogElement.prototype, name, descriptor);
  }
});

describe("browser identification and tab gate", () => {
  it("should identify the profile before exposing any application content and retain the application through connection loss", async () => {
    vi.useFakeTimers();
    const [opened, setOpened] = createSignal(false);
    const [blocked, setBlocked] = createSignal(false);
    const [available, setAvailable] = createSignal(false);
    const [expired, setExpired] = createSignal(false);
    const reconnect = vi.fn().mockResolvedValue(undefined);
    const dismissExpiry = () => {
      setExpired(false);
    };
    const session = { opened, blocked, available, reconnect, expired, dismissExpiry };
    render(() => (
      <EditorSessionGate session={session}>
        <main>
          <textarea aria-label="Retained draft" />
        </main>
      </EditorSessionGate>
    ));

    await vi.advanceTimersByTimeAsync(2_000);
    expect(screen.queryByRole("main")).not.toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Connecting…");
    setOpened(true);
    setAvailable(true);
    const draft = screen.getByRole("textbox", { name: "Retained draft" });
    fireEvent.input(draft, { target: { value: "Unsaved" } });
    setAvailable(false);
    await vi.advanceTimersByTimeAsync(1_999);
    expect(screen.getByRole("status")).toBeEmptyDOMElement();
    await vi.advanceTimersByTimeAsync(1);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Connection lost. Editing is paused.");
    fireEvent.click(screen.getByRole("button", { name: "Retry now" }));
    expect(reconnect).toHaveBeenCalledOnce();
    setExpired(true);
    setAvailable(true);
    expect(screen.getByRole("status")).toHaveTextContent("Your editing lease expired. Review retained drafts.");
    fireEvent.click(screen.getByRole("button", { name: "Dismiss" }));
    expect(screen.getByRole("status")).toBeEmptyDOMElement();
    setAvailable(false);
    setBlocked(true);
    expect(screen.queryByRole("main")).not.toBeInTheDocument();
    expect(fireEvent(screen.getByRole("dialog", { name: "Already open in another tab" }), new Event("cancel", { cancelable: true }))).toBe(false);
    fireEvent.click(screen.getByRole("button", { name: "Reconnect browser" }));
    expect(reconnect).toHaveBeenCalledTimes(2);
    setBlocked(false);
    setAvailable(true);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(draft).toHaveValue("Unsaved");
    vi.useRealTimers();
  });
});
