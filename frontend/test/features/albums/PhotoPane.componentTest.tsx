import { fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { PhotoPane } from "../../../src/features/albums/workspace/PhotoPane";
import type { PhotoInventory } from "../../../src/features/albums/model/Photo";

describe("photo pane browser controls", () => {
  const inventory: PhotoInventory = {
    placedPhotoIds: [],
    photos: [
      {
        id: "photo",
        filename: "Photo.jpg",
        capturedLocal: null,
        width: 1200,
        height: 800,
        caption: null,
        thumbnail: { url: "/thumbnails/key/version.jpg", width: 600, height: 400 },
      },
    ],
    counts: { unplaced: 0, total: 1 },
    processing: {
      state: "failed",
      unsupportedCount: 2,
      skippedCount: 1,
      issues: [
        { stage: "cleanup", code: "cleanup_failed", filename: null },
        { stage: "read", code: "undecodable", filename: "bad.jpg" },
      ],
    },
  };
  const disconnect = vi.fn();
  const notifications: (() => void)[] = [];
  const nativeCapture = Object.getOwnPropertyDescriptor(HTMLElement.prototype, "setPointerCapture");
  beforeEach(() => {
    Object.defineProperty(HTMLElement.prototype, "setPointerCapture", { configurable: true, value: vi.fn() });
    notifications.length = 0;
    disconnect.mockClear();
    vi.stubGlobal(
      "ResizeObserver",
      class {
        observe = vi.fn();
        unobserve = vi.fn();
        disconnect = disconnect;
        constructor(receive: ResizeObserverCallback) {
          notifications.push(() => {
            receive([], this);
          });
        }
      },
    );
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockImplementation(function (this: HTMLElement) {
      return this.getAttribute("aria-label") === "Photo browser and editor" ? 1000 : 308;
    });
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockImplementation(function (this: HTMLElement) {
      return new DOMRect(0, 0, this.getAttribute("aria-label") === "Photo browser and editor" ? 1000 : 308.5, 0);
    });
  });
  afterEach(() => {
    if (nativeCapture === undefined) Reflect.deleteProperty(HTMLElement.prototype, "setPointerCapture");
    else Object.defineProperty(HTMLElement.prototype, "setPointerCapture", nativeCapture);
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("should choose an authoritative unplaced photo", async () => {
    const { user, choose, button } = renderChoosable();

    await user.click(button);

    expect(choose).toHaveBeenCalledExactlyOnceWith("photo");
  });

  it("should drag a loaded unplaced photo with a rendered drag image", () => {
    const { button } = renderChoosable();
    const image = screen.getByRole("img", { name: "Photo.jpg" });
    Object.defineProperties(image, { complete: { value: true }, naturalWidth: { value: 1600 } });
    vi.spyOn(button, "getBoundingClientRect").mockReturnValue(new DOMRect(0, 0, 120, 80));
    vi.spyOn(image, "getBoundingClientRect").mockReturnValue(new DOMRect(0, 0, 120, 80));
    const context = { scale: vi.fn(), translate: vi.fn(), drawImage: vi.fn() };
    vi.spyOn(HTMLCanvasElement.prototype, "getContext").mockImplementation(vi.fn().mockReturnValue(context));
    const transfer = { setData: vi.fn(), setDragImage: vi.fn() };

    fireEvent.dragStart(button, { dataTransfer: transfer });

    expect(transfer.setDragImage).toHaveBeenCalled();
    expect(context.drawImage).toHaveBeenCalled();
  });

  it("should disable a photo with the temporary structural reason", () => {
    const { setReason } = renderChoosable();

    setReason("Saving spread. Please wait.");

    expect(screen.getByRole("button", { name: "Choose Photo.jpg", description: "Saving spread. Please wait." })).toBeDisabled();
  });

  it("should withdraw a photo once it is placed", () => {
    const { setInventories } = renderChoosable();

    setInventories({ chapter: { ...inventory, placedPhotoIds: ["photo"] } });

    expect(screen.queryByRole("button", { name: "Choose Photo.jpg" })).not.toBeInTheDocument();
  });

  it("should refuse to drag an unready thumbnail and offer keyboard selection", () => {
    const { button } = renderUnreadyThumbnail();

    const accepted = fireEvent.dragStart(button, { dataTransfer: { setData: vi.fn(), setDragImage: vi.fn() } });

    expect(accepted).toBe(false);
    expect(screen.getByRole("alert")).toHaveTextContent("Wait for the photo to load, or use keyboard selection");
  });

  it("should choose a refused photo and clear the drag explanation", async () => {
    const user = userEvent.setup();
    const { button, choose } = renderUnreadyThumbnail();
    fireEvent.dragStart(button, { dataTransfer: { setData: vi.fn(), setDragImage: vi.fn() } });

    await user.click(button);

    expect(choose).toHaveBeenCalledExactlyOnceWith("photo");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should disable photo placement without a visible status banner while the spread is read-only", () => {
    render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={{ chapter: inventory }}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
        unavailable="Confirming editing ownership."
        quietUnavailable
      >
        <div />
      </PhotoPane>
    ));
    const photo = screen.getByRole("button", { name: "Choose Photo.jpg" });

    expect(photo).toBeDisabled();
    expect(photo).toHaveAccessibleDescription("Read only.");
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
  });

  it("should keep import diagnostics out of the pane", () => {
    const { image } = renderFailedInventory();

    expect(screen.getByText("0 unplaced / 1 total")).toBeInTheDocument();
    expect(screen.queryByText(/Kyoto photos|unsupported|skipped|bad\.jpg|Inventory unavailable|interrupted/i)).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(image).toHaveAttribute("src", inventory.photos[0]?.thumbnail.url);
    expect(image).toHaveAttribute("loading", "lazy");
  });

  it("should preserve focus and scroll position when chapters update", () => {
    const { button, changeChapters } = renderFailedInventory();
    button.focus();
    screen.getByRole("region", { name: "Chapter photos" }).scrollTop = 40;

    changeChapters([{ id: "chapter", name: "Kyoto" }]);

    expect(button).toHaveFocus();
    expect(screen.getByRole("region", { name: "Chapter photos" }).scrollTop).toBe(40);
  });

  it("should not open a preview from a thumbnail", async () => {
    const { user, image } = renderFailedInventory();

    await user.click(image);

    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  it("should refresh and retry failed inventory reads", async () => {
    const { user, button, refresh, retryInventory } = renderFailedInventory();

    await user.click(button);

    expect(refresh).toHaveBeenCalledOnce();
    expect(retryInventory).toHaveBeenCalledExactlyOnceWith("chapter");
  });

  it("should keep the thumbnail and Refresh focus when processing completes", async () => {
    const { user, button, image, change } = renderFailedInventory();
    await user.click(button);

    change({ chapter: { ...inventory, processing: { state: "completed", unsupportedCount: 0, skippedCount: 0, issues: [] } } });

    expect(screen.getByRole("img", { name: "Photo.jpg" })).toBe(image);
    expect(screen.getByRole("button", { name: "Refresh photos" })).toHaveFocus();
  });

  it("should disconnect its viewport observer on exit", () => {
    const { view } = renderFailedInventory();

    view.unmount();

    expect(disconnect).toHaveBeenCalledOnce();
  });

  it("should describe the grip as a collapse command", () => {
    const { grip } = renderResizable();

    expect(grip).toHaveAttribute("title", "Collapse photo pane");
    expect(grip).toHaveAccessibleDescription(/320px/);
  });

  it.each([
    { keys: "{ArrowRight}", width: "320px" },
    { keys: "{Alt>}{Tab}{/Alt}", width: "320px" },
    { keys: "{Alt>}{ArrowRight}{/Alt}", width: "336px" },
    { keys: "{Alt>}{ArrowRight}{ArrowLeft}{/Alt}", width: "320px" },
  ])("should resize to $width with $keys", async ({ keys, width }) => {
    const { user, grip } = renderResizable();
    grip.focus();

    await user.keyboard(keys);

    expect(grip).toHaveAccessibleDescription(new RegExp(width));
  });

  it("should ignore a secondary-button drag", async () => {
    const { user, grip } = renderResizable();

    await user.pointer([{ keys: "[MouseRight>]", target: grip, coords: { clientX: 320 } }, { coords: { clientX: 440 } }, { keys: "[/MouseRight]" }]);

    expect(grip).toHaveAccessibleDescription(/320px/);
  });

  it.each([
    { moves: [322], width: "320px" },
    { moves: [322, 440, 321], width: "321px" },
    { moves: [440], width: "440px" },
  ])("should resize to $width by dragging through $moves", async ({ moves, width }) => {
    const { user, grip } = renderResizable();

    await user.pointer([
      { keys: "[MouseLeft>]", target: grip, coords: { clientX: 320 } },
      ...moves.map((clientX) => ({ coords: { clientX } })),
      { keys: "[/MouseLeft]" },
    ]);

    expect(grip).toHaveAccessibleDescription(new RegExp(width));
  });

  it("should keep the pane expanded on the click that ends a drag", async () => {
    const { user, grip } = renderResizable();

    await user.pointer([{ keys: "[MouseLeft>]", target: grip, coords: { clientX: 320 } }, { coords: { clientX: 440 } }, { keys: "[/MouseLeft]" }]);

    expect(grip).toHaveAttribute("aria-expanded", "true");
  });

  it("should collapse hidden controls out of focus order and focus the expand command", async () => {
    const { user, grip } = renderResizable();

    await user.click(grip);

    expect(screen.queryByRole("button", { name: "Refresh photos" })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Expand photo pane" })).toHaveFocus();
    expect(grip).toHaveAttribute("title", "Expand photo pane");
  });

  it("should restore the chosen width when expanding", async () => {
    const { user, grip } = renderResizable();
    await user.pointer([{ keys: "[MouseLeft>]", target: grip, coords: { clientX: 320 } }, { coords: { clientX: 440 } }, { keys: "[/MouseLeft]" }]);
    await user.click(grip);

    await user.click(screen.getByRole("button", { name: "Expand photo pane" }));

    expect(grip).toHaveAccessibleDescription(/440px/);
    expect(screen.getByRole("button", { name: "Refresh photos" })).toBeInTheDocument();
  });

  it("should stop resizing when the browser cancels the pointer", async () => {
    const { user, grip } = renderResizable();
    await user.pointer({ keys: "[MouseLeft>]", target: grip, coords: { clientX: 320 } });

    fireEvent(window, new MouseEvent("pointercancel"));
    await user.pointer({ coords: { clientX: 440 } });

    expect(grip).toHaveAccessibleDescription(/320px/);
  });

  it.each(["connecting", "catching-up", "interrupted", "invalid"] as const)("should disable Refresh without chapters while %s", (liveStatus) => {
    renderLiveStatus(liveStatus);

    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Refresh photos" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Refresh photos" })).toHaveAccessibleDescription("Add a chapter to refresh photos.");
  });

  it.each(["connecting", "catching-up", "interrupted"] as const)("should not alert during %s recovery", (liveStatus) => {
    renderLiveStatus(liveStatus);

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should alert on invalid live updates", () => {
    renderLiveStatus("invalid");

    expect(screen.getByRole("alert")).toHaveTextContent("Reopen the album");
  });

  it.each([
    ["pending", "Processing photos…", "true"],
    ["queued", "Processing photos…", "true"],
    ["coalesced", "Processing photos…", "true"],
    ["not-requested", "Refresh photos", null],
  ] as const)("should keep routine %s receipts out of the photo explorer", (scheduling, description, ariaDisabled) => {
    render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={{
          chapter: {
            ...inventory,
            processing: { state: "completed", unsupportedCount: 0, skippedCount: 0, issues: [] },
          },
        }}
        inventoryErrors={{}}
        scheduling={{ chapter: scheduling }}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
      >
        <div />
      </PhotoPane>
    ));

    expect(screen.getByRole("button", { name: "Refresh photos" }).getAttribute("aria-disabled")).toBe(ariaDisabled);
    expect(screen.getByRole("button", { name: "Refresh photos" })).toHaveAccessibleDescription(description);
    expect(screen.getByRole("heading", { name: "Photos" })).toBeInTheDocument();
    expect(screen.getByText("0 unplaced / 1 total")).toBeInTheDocument();
    expect(screen.queryByText(/completed|unsupported|skipped|Refresh request/)).not.toBeInTheDocument();
    expect(screen.queryByRole("region", { name: "Processing Kyoto" })).not.toBeInTheDocument();
  });

  it("should measure fractional content bounds", () => {
    const { image } = renderMeasured();

    expect(image).toHaveStyle({ width: "308.5px" });
  });

  it("should coalesce observer work into one frame", () => {
    const { notify, request } = renderMeasured();

    notify();
    notify();

    expect(request).toHaveBeenCalledOnce();
  });

  it("should keep the last measured bounds while content is hidden", () => {
    const { notify, runFrame, image } = renderMeasured();
    hideContent();
    notify();

    runFrame();

    expect(screen.getByRole("img", { name: "Photo.jpg" })).toBe(image);
    expect(image).toHaveStyle({ width: "308.5px" });
  });

  it("should cancel its pending frame on exit", () => {
    const { notify, view, cancel } = renderMeasured();
    notify();

    view.unmount();

    expect(cancel).toHaveBeenCalledExactlyOnceWith(7);
  });

  it("should present Refresh as busy while displayed chapters process", () => {
    const { button } = renderProcessing();

    expect(button).toHaveAttribute("aria-disabled", "true");
    expect(button).toHaveAttribute("title", "Processing photos…");
    expect(button).toHaveAccessibleDescription("Processing photos…");
    expect(screen.queryByText(/Kyoto photos|Home photos|^running$|^queued$/)).not.toBeInTheDocument();
  });

  it("should ignore Refresh while busy", async () => {
    const { user, button, refresh } = renderProcessing();

    await user.click(button);

    expect(refresh).not.toHaveBeenCalled();
  });

  it("should stay busy until every displayed chapter finishes", () => {
    const { button, setState, setHomeState } = renderProcessing();

    setState("running");
    setHomeState("completed");

    expect(button).toHaveAttribute("aria-disabled", "true");
  });

  it("should enable Refresh in place once processing ends", () => {
    const { button, setState, setHomeState } = renderProcessing();
    button.focus();

    setHomeState("completed");
    setState("failed");

    expect(button).not.toHaveAttribute("aria-disabled");
    expect(button).toHaveFocus();
  });

  it("should allow recovery from stale activity after a failed read", () => {
    const { button, setState, setFailedRead } = renderProcessing();

    setState("failed");
    setFailedRead(true);

    expect(button).not.toHaveAttribute("aria-disabled");
  });

  it("should retry the failed read and refresh from stale activity", async () => {
    const { user, button, setState, setFailedRead, refresh, retryInventory } = renderProcessing();
    setState("failed");
    setFailedRead(true);

    await user.click(button);

    expect(retryInventory).toHaveBeenCalledExactlyOnceWith("home");
    expect(refresh).toHaveBeenCalledOnce();
  });

  function renderChoosable() {
    const choose = vi.fn();
    const [reason, setReason] = createSignal<string>();
    const [inventories, setInventories] = createSignal({ chapter: { ...inventory, counts: { unplaced: 1, total: 1 } } });
    render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={inventories()}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
        onChoosePhoto={choose}
        unavailable={reason()}
      >
        <div />
      </PhotoPane>
    ));
    return { choose, setReason, setInventories, button: screen.getByRole("button", { name: "Choose Photo.jpg" }), user: userEvent.setup() };
  }

  function renderUnreadyThumbnail() {
    const choose = vi.fn();
    const photos: PhotoInventory = {
      ...inventory,
      counts: { unplaced: 1, total: 1 },
      processing: { state: "idle", unsupportedCount: 0, skippedCount: 0, issues: [] },
    };
    render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={{ chapter: photos }}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
        onChoosePhoto={choose}
      >
        <div />
      </PhotoPane>
    ));
    const button = screen.getByRole("button", { name: "Choose Photo.jpg" });
    vi.spyOn(button, "getBoundingClientRect").mockReturnValue(new DOMRect(0, 0, 120, 80));
    return { choose, button };
  }

  function renderFailedInventory() {
    const refresh = vi.fn();
    const retryInventory = vi.fn();
    const [inventories, change] = createSignal({ chapter: inventory });
    const [chapters, changeChapters] = createSignal([{ id: "chapter", name: "Kyoto" }]);
    const view = render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={chapters()}
        inventories={inventories()}
        inventoryErrors={{ chapter: "Inventory unavailable" }}
        scheduling={{ chapter: "failed" }}
        liveStatus="interrupted"
        onRefresh={refresh}
        onRetryInventory={retryInventory}
      >
        <div>Editor</div>
      </PhotoPane>
    ));
    return {
      view,
      refresh,
      retryInventory,
      change,
      changeChapters,
      image: screen.getByRole("img", { name: "Photo.jpg" }),
      button: screen.getByRole("button", { name: "Refresh photos" }),
      user: userEvent.setup(),
    };
  }

  function renderResizable() {
    render(() => (
      <PhotoPane
        label="Album photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={{ chapter: inventory }}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
      >
        <div>Editor</div>
      </PhotoPane>
    ));
    return { grip: screen.getByRole("button", { name: "Collapse photo pane" }), user: userEvent.setup() };
  }

  function renderLiveStatus(liveStatus: "connecting" | "catching-up" | "interrupted" | "invalid") {
    render(() => (
      <PhotoPane
        label="Album photos"
        chapters={[]}
        inventories={{}}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus={liveStatus}
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
      >
        <div />
      </PhotoPane>
    ));
  }

  function renderMeasured() {
    let runFrame: FrameRequestCallback | undefined;
    const request = vi.spyOn(window, "requestAnimationFrame").mockImplementation((callback) => {
      runFrame = callback;
      return 7;
    });
    const cancel = vi.spyOn(window, "cancelAnimationFrame").mockImplementation(() => undefined);
    const view = render(() => (
      <PhotoPane
        label="Chapter photos"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        inventories={{ chapter: inventory }}
        inventoryErrors={{}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={vi.fn()}
        onRetryInventory={vi.fn()}
      >
        <div />
      </PhotoPane>
    ));
    const notify = notifications[0];
    if (notify === undefined) throw new Error("Missing viewport observer");
    return { view, request, cancel, notify, runFrame: () => runFrame?.(0), image: screen.getByRole("img", { name: "Photo.jpg" }) };
  }

  function hideContent() {
    vi.spyOn(HTMLElement.prototype, "clientWidth", "get").mockReturnValue(0);
    vi.spyOn(HTMLElement.prototype, "getBoundingClientRect").mockReturnValue(new DOMRect());
  }

  function renderProcessing() {
    const retryInventory = vi.fn();
    const refresh = vi.fn();
    const [state, setState] = createSignal<PhotoInventory["processing"]["state"]>("queued");
    const [homeState, setHomeState] = createSignal<PhotoInventory["processing"]["state"]>("running");
    const [failedRead, setFailedRead] = createSignal(false);
    render(() => (
      <PhotoPane
        label="Album photos"
        chapters={[
          { id: "chapter", name: "Kyoto" },
          { id: "home", name: "Home" },
        ]}
        inventories={{
          chapter: { ...inventory, processing: { ...inventory.processing, state: state() } },
          home: { ...inventory, photos: [], processing: { ...inventory.processing, state: homeState() } },
        }}
        inventoryErrors={failedRead() ? { home: "Unavailable inventory" } : {}}
        scheduling={{}}
        liveStatus="live"
        onRefresh={refresh}
        onRetryInventory={retryInventory}
      >
        <div />
      </PhotoPane>
    ));
    return {
      retryInventory,
      refresh,
      setState,
      setHomeState,
      setFailedRead,
      button: screen.getByRole("button", { name: "Refresh photos" }),
      user: userEvent.setup(),
    };
  }
});
