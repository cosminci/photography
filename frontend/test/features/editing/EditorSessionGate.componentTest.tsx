import { fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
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
  it("should hide application content until the profile is identified", () => {
    renderGate();

    expect(screen.queryByRole("main")).not.toBeInTheDocument();
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("should retain an unsaved draft behind the connection-loss dialog", async () => {
    await renderDraftAfterConnectionLoss();

    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Retained draft" })).toHaveValue("Unsaved");
  });

  it("should refuse dismissing the connection-loss dialog", async () => {
    await renderDraftAfterConnectionLoss();

    const dispatched = fireEvent(screen.getByRole("dialog"), new Event("cancel", { cancelable: true }));

    expect(dispatched).toBe(false);
    expect(screen.getByRole("dialog")).toBeInTheDocument();
  });

  it.each([{ connecting: true }, { connecting: false }])("should reconnect on request while connecting=$connecting", async ({ connecting }) => {
    const { user, setConnecting, reconnect } = await renderDraftAfterConnectionLoss();
    setConnecting(connecting);

    await user.click(screen.getByRole("button", { name: "Reconnect browser" }));

    expect(reconnect).toHaveBeenCalledOnce();
    expect(screen.getByRole("textbox", { name: "Retained draft" })).toHaveValue("Unsaved");
  });

  it("should hide application content while another tab owns editing", async () => {
    const { setBlocked } = await renderDraftAfterConnectionLoss();

    setBlocked(true);

    expect(screen.queryByRole("main")).not.toBeInTheDocument();
  });

  it("should restore the retained draft when the tab regains editing", async () => {
    const { setBlocked } = await renderDraftAfterConnectionLoss();
    setBlocked(true);

    setBlocked(false);

    expect(screen.getByRole("textbox", { name: "Retained draft" })).toHaveValue("Unsaved");
  });

  it("should close the connection-loss dialog once the connection recovers", async () => {
    const { setMessage } = await renderDraftAfterConnectionLoss();

    setMessage(undefined);

    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Retained draft" })).toHaveValue("Unsaved");
  });

  function renderGate() {
    const [opened, setOpened] = createSignal(false);
    const [blocked, setBlocked] = createSignal(false);
    const [message, setMessage] = createSignal<string>();
    const [connecting, setConnecting] = createSignal(false);
    const reconnect = vi.fn().mockResolvedValue(undefined);
    const available = () => opened() && !blocked() && message() === undefined;
    const session = { opened, blocked, available, message, connecting, reconnect };
    render(() => (
      <EditorSessionGate session={session}>
        <main>
          <textarea aria-label="Retained draft" />
        </main>
      </EditorSessionGate>
    ));
    return { setOpened, setBlocked, setMessage, setConnecting, reconnect };
  }

  async function renderDraftAfterConnectionLoss() {
    const user = userEvent.setup();
    const gate = renderGate();
    gate.setOpened(true);
    await user.type(screen.getByRole("textbox", { name: "Retained draft" }), "Unsaved");
    gate.setMessage("Connection lost.");
    return { user, ...gate };
  }
});
