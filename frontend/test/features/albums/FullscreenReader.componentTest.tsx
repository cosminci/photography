import { render, screen, waitFor, within } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, onTestFinished, vi } from "vitest";
import { createSignal } from "solid-js";
import { FullscreenReader } from "../../../src/features/albums/workspace/FullscreenReader";

describe("fullscreen reader browser boundary", () => {
  it("should retain the canvas heading and mount the Reader control in the global toolbar", () => {
    const toolbar = document.createElement("div");
    toolbar.setAttribute("role", "toolbar");
    toolbar.setAttribute("aria-label", "Workspace controls");
    document.body.append(toolbar);
    onTestFinished(() => {
      toolbar.remove();
    });
    render(() => (
      <FullscreenReader
        aspectRatio={3}
        canPrevious={false}
        canNext={true}
        entryMount={toolbar}
        unavailable={undefined}
        onNavigate={vi.fn()}
        label="Kyoto"
      >
        <div role="img" aria-label="Kyoto composition" />
      </FullscreenReader>
    ));

    const reader = within(toolbar).getByRole("button", { name: "Reader mode" });

    expect(screen.getByRole("heading", { name: "Kyoto" })).toBeInTheDocument();
    expect(reader).toHaveAccessibleName("Reader mode");
    expect(reader).toHaveAttribute("title", "Reader mode");
    expect(reader).toHaveTextContent(/^$/);
  });

  let fullscreen: Element | null;
  const request = vi.fn<() => Promise<void>>();
  const exit = vi.fn<() => Promise<void>>();

  beforeEach(() => {
    fullscreen = null;
    request.mockImplementation(function (this: HTMLElement) {
      fullscreen = document.contains(this) ? this : null;
      document.dispatchEvent(new Event("fullscreenchange"));
      return Promise.resolve();
    });
    exit.mockImplementation(() => {
      fullscreen = null;
      document.dispatchEvent(new Event("fullscreenchange"));
      return Promise.resolve();
    });
    Object.defineProperty(document, "fullscreenElement", { configurable: true, get: () => fullscreen });
    Object.defineProperty(HTMLElement.prototype, "requestFullscreen", { configurable: true, value: request });
    Object.defineProperty(document, "exitFullscreen", { configurable: true, value: exit });
  });
  afterEach(() => {
    vi.restoreAllMocks();
    Reflect.deleteProperty(document, "fullscreenElement");
    Reflect.deleteProperty(HTMLElement.prototype, "requestFullscreen");
    Reflect.deleteProperty(document, "exitFullscreen");
  });

  it("should ignore arrow navigation outside Reader", async () => {
    const user = userEvent.setup();
    const { navigate } = renderReader();

    await user.keyboard("{ArrowRight}");

    expect(navigate).not.toHaveBeenCalled();
  });

  it("should enter browser fullscreen and focus Exit reader", async () => {
    const user = userEvent.setup();
    const { reader } = renderReader();

    await user.click(reader);

    await waitFor(() => expect(screen.getByRole("button", { name: "Exit reader" })).toHaveFocus());
    expect(request).toHaveBeenCalledOnce();
    expect(screen.getByRole("dialog", { name: "Fullscreen reader" })).toBeInTheDocument();
    expect(screen.getByRole("img", { name: "Persisted canvas" })).toBeInTheDocument();
    expect(screen.getByRole("status")).toHaveTextContent("Kyoto");
  });

  it("should navigate by keyboard and controls in Reader", async () => {
    const user = userEvent.setup();
    const { navigate } = await enterReader(user);

    await user.keyboard("{ArrowLeft}{ArrowRight}");
    await user.click(screen.getByRole("button", { name: "Previous spread" }));
    await user.click(screen.getByRole("button", { name: "Next spread" }));

    expect(navigate.mock.calls).toEqual([[-1], [1], [-1], [1]]);
  });

  it.each([
    { from: "Exit reader", shift: false, to: "Previous spread" },
    { from: "Previous spread", shift: true, to: "Exit reader" },
    { from: "outside the controls", shift: true, to: "Exit reader" },
    { from: "outside the controls", shift: false, to: "Previous spread" },
  ])("should trap Tab from $from with shift=$shift on $to", async ({ from, shift, to }) => {
    const user = userEvent.setup();
    await enterReader(user);
    screen.getByRole("button", { name: "Exit reader" }).blur();
    screen.queryByRole("button", { name: from })?.focus();

    await user.tab({ shift });

    expect(screen.getByRole("button", { name: to })).toHaveFocus();
  });

  it("should ignore unrelated keys in Reader", async () => {
    const user = userEvent.setup();
    const { navigate } = await enterReader(user);

    await user.keyboard("{Home}");

    expect(navigate).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Exit reader" })).toHaveFocus();
  });

  it("should restore Reader focus when the browser leaves fullscreen", async () => {
    const user = userEvent.setup();
    const { reader } = await enterReader(user);

    fullscreen = null;
    document.dispatchEvent(new Event("fullscreenchange"));

    expect(reader).toHaveFocus();
    expect(screen.queryByRole("button", { name: "Exit reader" })).not.toBeInTheDocument();
  });

  it.each([
    { exitBy: "Exit reader", leave: (user: ReturnType<typeof userEvent.setup>) => user.click(screen.getByRole("button", { name: "Exit reader" })) },
    { exitBy: "Escape", leave: (user: ReturnType<typeof userEvent.setup>) => user.keyboard("{Escape}") },
  ])("should leave fullscreen and restore Reader focus after $exitBy", async ({ leave }) => {
    const user = userEvent.setup();
    const { reader } = await enterReader(user);

    await leave(user);

    await waitFor(() => expect(reader).toHaveFocus());
    expect(exit).toHaveBeenCalledOnce();
  });

  it.each([
    { canPrevious: false, canNext: true, key: "ArrowLeft", button: "Previous spread" },
    { canPrevious: true, canNext: false, key: "ArrowRight", button: "Next spread" },
  ])("should disable endpoint navigation at $button without explanatory text", async ({ canPrevious, canNext, key, button }) => {
    const user = userEvent.setup();
    const navigate = vi.fn();
    render(() => (
      <FullscreenReader
        aspectRatio={3}
        canPrevious={canPrevious}
        canNext={canNext}
        unavailable={undefined}
        onNavigate={navigate}
        label="Current part"
      >
        <div />
      </FullscreenReader>
    ));
    await user.click(screen.getByRole("button", { name: "Reader mode" }));
    const control = await screen.findByRole("button", { name: button });

    await user.keyboard(`{${key}}{Tab}`);

    expect(control).toBeDisabled();
    expect(control).not.toHaveAttribute("aria-describedby");
    expect(screen.queryByText(/Cover is the first part|This is the last spread/)).not.toBeInTheDocument();
    expect(navigate).not.toHaveBeenCalled();
  });

  it.each([
    { failure: "unsupported", arrange: () => Reflect.deleteProperty(HTMLElement.prototype, "requestFullscreen") },
    { failure: "rejected", arrange: () => request.mockRejectedValue(new Error("denied")) },
  ])("should expose a readable $failure fullscreen entry failure without losing the canvas", async ({ arrange }) => {
    const user = userEvent.setup();
    arrange();
    renderCover();

    await user.click(screen.getByRole("button", { name: "Reader mode" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(/fullscreen/i);
    expect(screen.getByRole("img", { name: "Saved Cover" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Reader mode" })).toBeEnabled();
  });

  it("should expose a readable fullscreen exit failure without losing the canvas", async () => {
    const user = userEvent.setup();
    exit.mockRejectedValue(new Error("denied"));
    renderCover();
    await user.click(screen.getByRole("button", { name: "Reader mode" }));

    await user.click(await screen.findByRole("button", { name: "Exit reader" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(/fullscreen/i);
    expect(screen.getByRole("img", { name: "Saved Cover" })).toBeInTheDocument();
  });

  it("should explain why an unavailable selection cannot enter Reader", () => {
    render(() => (
      <FullscreenReader aspectRatio={3} canPrevious={true} canNext={true} unavailable="Choose an available album part." onNavigate={vi.fn()} label="">
        <div />
      </FullscreenReader>
    ));

    expect(screen.getByRole("button", { name: "Reader mode" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Reader mode" })).toHaveAccessibleDescription("Choose an available album part.");
  });

  it("should hold Reader return focus on the pending reason while acquisition is pending", async () => {
    const user = userEvent.setup();

    await exitWhileAcquiring(user);

    await waitFor(() => expect(screen.getByText("Loading saved content.")).toHaveFocus());
  });

  it("should return focus to Reader once pending acquisition completes", async () => {
    const user = userEvent.setup();
    const change = await exitWhileAcquiring(user);
    await waitFor(() => expect(screen.getByText("Loading saved content.")).toHaveFocus());

    change(undefined);

    const reader = screen.getByRole("button", { name: "Reader mode" });
    await waitFor(() => expect(reader).toHaveFocus());
    expect(reader).toBeEnabled();
    expect(screen.getByRole("img", { name: "Saved book" })).toBeInTheDocument();
  });

  it("should leave focus the user moved elsewhere once pending acquisition completes", async () => {
    const user = userEvent.setup();
    const change = await exitWhileAcquiring(user);
    await waitFor(() => expect(screen.getByText("Loading saved content.")).toHaveFocus());
    const outsideButton = screen.getByRole("button", { name: "Other control" });
    await user.click(outsideButton);

    change(undefined);

    await waitFor(() => expect(screen.getByRole("button", { name: "Reader mode" })).toBeEnabled());
    expect(outsideButton).toHaveFocus();
  });

  it("should prevent duplicate requests while fullscreen entry is pending", async () => {
    const user = userEvent.setup();
    renderPendingEntry();

    await user.click(screen.getByRole("button", { name: "Reader mode" }));

    expect(screen.getByRole("button", { name: "Reader mode" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Reader mode" })).toHaveAccessibleDescription("Entering fullscreen. Please wait.");
  });

  it("should allow Reader again once a pending fullscreen entry completes", async () => {
    const user = userEvent.setup();
    const complete = renderPendingEntry();
    await user.click(screen.getByRole("button", { name: "Reader mode" }));

    complete();

    await waitFor(() => expect(screen.getByRole("button", { name: "Reader mode" })).toBeEnabled());
  });

  function renderReader(navigate = vi.fn<(direction: -1 | 1) => void>()) {
    render(() => (
      <FullscreenReader aspectRatio={3} canPrevious={true} canNext={true} unavailable={undefined} onNavigate={navigate} label="Kyoto">
        <div role="img" aria-label="Persisted canvas" />
      </FullscreenReader>
    ));
    return { navigate, reader: screen.getByRole("button", { name: "Reader mode" }) };
  }

  async function enterReader(user: ReturnType<typeof userEvent.setup>) {
    const rendered = renderReader();
    await user.click(rendered.reader);
    await waitFor(() => expect(screen.getByRole("button", { name: "Exit reader" })).toHaveFocus());
    return rendered;
  }

  function renderCover() {
    render(() => (
      <FullscreenReader aspectRatio={3} canPrevious={true} canNext={true} unavailable={undefined} onNavigate={vi.fn()} label="Cover">
        <div role="img" aria-label="Saved Cover" />
      </FullscreenReader>
    ));
  }

  async function exitWhileAcquiring(user: ReturnType<typeof userEvent.setup>) {
    const [unavailable, change] = createSignal<string>();
    render(() => (
      <>
        <FullscreenReader aspectRatio={3} canPrevious={true} canNext={true} unavailable={unavailable()} onNavigate={vi.fn()} label="Kyoto">
          <div role="img" aria-label="Saved book" />
        </FullscreenReader>
        <button type="button">Other control</button>
      </>
    ));
    await user.click(screen.getByRole("button", { name: "Reader mode" }));
    await screen.findByRole("button", { name: "Exit reader" });
    change("Loading saved content.");
    await user.click(screen.getByRole("button", { name: "Exit reader" }));
    return change;
  }

  function renderPendingEntry() {
    let completeFullscreenRequest: () => void = () => undefined;
    request.mockImplementation(
      () =>
        new Promise<void>((resolve) => {
          completeFullscreenRequest = resolve;
        }),
    );
    render(() => (
      <FullscreenReader aspectRatio={3} canPrevious={true} canNext={true} unavailable={undefined} onNavigate={vi.fn()} label="Cover">
        <div />
      </FullscreenReader>
    ));
    return () => {
      completeFullscreenRequest();
    };
  }
});
