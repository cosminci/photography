import { coverGeometries } from "./CoverGeometry";
import { render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createRoot, createSignal } from "solid-js";
import { describe, expect, it, vi } from "vitest";
import { CompositionControls } from "../../../src/features/albums/workspace/CompositionControls";
import { createPlacementSession } from "../../../src/features/albums/workspace/PlacementSession";
import type { CoverSnapshot, SpreadSnapshot } from "../../../src/features/albums/model/Placement";
import { buildPlacementSession } from "./PlacementSessionStub";

const spread: SpreadSnapshot = {
  kind: "spread",
  id: "spread",
  placements: [],
  layout: { kind: "photos_only", templateId: "template", slots: [], bleed: { state: "disabled", available: true } },
};
const cover: CoverSnapshot = {
  kind: "cover",
  frontSlotId: "front",
  backSlotId: "back",
  pageCount: 30,
  geometry: coverGeometries.front,
  spineOwner: "front",
  placements: [],
};

describe("saved composition controls", () => {
  it("should explain unavailable outer photo slots independently of saved bleed", () => {
    renderStubbedControls();

    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toBeDisabled();
    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toHaveAccessibleDescription("This spread has no eligible outer photo slots.");
  });

  it.each([
    { unavailable: "Read failed", shared: true },
    { unavailable: "Ownership unavailable", shared: false },
  ])("should reference shared feedback=$shared when unavailable for $unavailable", ({ unavailable, shared }) => {
    const refs = renderStubbedControls();
    refs.setError("Read failed");

    refs.setUnavailable(unavailable);

    expect(screen.getByRole("checkbox", { name: "Spread bleed" }).getAttribute("aria-describedby")?.includes("shared")).toBe(shared);
  });

  it("should remove the bleed control without a saved spread", () => {
    const refs = renderStubbedControls();

    refs.setSnapshot(undefined);

    expect(screen.queryByRole("checkbox", { name: "Spread bleed" })).not.toBeInTheDocument();
  });

  it.each([{ readerOpen: false }, { readerOpen: true }])(
    "should not steal focus after the user moves away during acknowledgement with readerOpen=$readerOpen",
    async ({ readerOpen }) => {
      const user = userEvent.setup();
      const [readerState, setReaderState] = createRoot(() => createSignal(false));
      const { edit, acknowledge } = createDeferredEdit();
      const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: edit }, vi.fn()));
      session.selectSpread("album", spread);
      render(() => (
        <>
          <CompositionControls session={session} unavailable={undefined} readerOpen={readerState()} />
          <button type="button">Continue viewing</button>
        </>
      ));
      await user.click(screen.getByRole("checkbox", { name: "Spread bleed" }));
      const next = screen.getByRole("button", { name: "Continue viewing" });
      await user.click(next);

      acknowledge({ ...spread, layout: { ...spread.layout, bleed: { state: "enabled", available: true } } });
      setReaderState(readerOpen);
      await waitFor(() => {
        expect(session.unavailable()).toBeUndefined();
      });

      expect(next).toHaveFocus();
    },
  );

  const mixed: SpreadSnapshot = {
    ...spread,
    layout: {
      ...spread.layout,
      bleed: { state: "mixed", available: true },
      slots: [
        {
          id: "outer",
          kind: "photo",
          x: 0,
          y: 0,
          width: 50,
          height: 100,
          presentation: {
            bleed: ["top"],
            contentBox: { x: 7, y: 7, width: 36, height: 86 },
            visibleBox: { x: 7, y: 0, width: 36, height: 93 },
          },
        },
      ],
    },
  };

  it("should preserve nonstandard saved bleed and explain why its toggle is disabled", () => {
    renderMixed();

    const bleedCheckbox = screen.getByRole("checkbox", { name: "Spread bleed" });
    expect(bleedCheckbox).toHaveAttribute("aria-checked", "mixed");
    expect(bleedCheckbox).toBeDisabled();
    expect(bleedCheckbox).toHaveAccessibleDescription("This spread has nonstandard bleed. The bleed toggle is unavailable.");
  });

  it("should ignore activation of nonstandard saved bleed", async () => {
    const user = userEvent.setup();
    const { session, read, edit, refresh } = renderMixed();

    await user.click(screen.getByRole("checkbox", { name: "Spread bleed" }));

    expect(session.snapshot()).toBe(mixed);
    expect(read).not.toHaveBeenCalled();
    expect(edit).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
  });

  it("should enable the toggle when a standard spread replaces nonstandard bleed", () => {
    const { session } = renderMixed();

    session.selectSpread("album", spread);

    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toBeEnabled();
    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toHaveAttribute("aria-checked", "false");
  });

  it.each([
    { state: "disabled", checked: "false" },
    { state: "enabled", checked: "true" },
  ] as const)("should present standard $state bleed as an icon-only toggle", ({ state, checked }) => {
    const { edit } = renderStandardBleed(state);

    const bleedCheckbox = screen.getByRole("checkbox", { name: "Spread bleed" });
    expect(bleedCheckbox).toHaveAttribute("aria-checked", checked);
    expect(bleedCheckbox).toHaveAttribute("title", `Spread bleed: ${state}`);
    expect(bleedCheckbox.textContent).toBe("");
    expect(edit).not.toHaveBeenCalled();
  });

  it.each([
    { state: "disabled", enabled: true },
    { state: "enabled", enabled: false },
  ] as const)("should save toggled standard $state bleed and fence the toggle while pending", async ({ state, enabled }) => {
    const user = userEvent.setup();
    const { edit } = renderStandardBleed(state);
    const bleedCheckbox = screen.getByRole("checkbox", { name: "Spread bleed" });

    await user.click(bleedCheckbox);

    expect(edit).toHaveBeenCalledWith("album", { kind: "spread", id: "spread" }, { operation: "bleed", enabled });
    expect(bleedCheckbox).toBeDisabled();
    expect(bleedCheckbox).toHaveAccessibleDescription("Saving photos. Please wait.");
  });

  it.each([
    { state: "disabled", enabled: true },
    { state: "enabled", enabled: false },
  ] as const)("should restore focus to the acknowledged standard $state bleed toggle", async ({ state, enabled }) => {
    const user = userEvent.setup();
    const { acknowledge } = renderStandardBleed(state);
    const bleedCheckbox = screen.getByRole("checkbox", { name: "Spread bleed" });
    await user.click(bleedCheckbox);
    moveFocusToBody();

    acknowledge({ ...spread, layout: { ...spread.layout, bleed: { state: enabled ? "enabled" : "disabled", available: true } } });
    await waitFor(() => expect(bleedCheckbox).toBeEnabled());

    expect(bleedCheckbox).toHaveAttribute("aria-checked", String(enabled));
    expect(bleedCheckbox).toHaveFocus();
  });

  it("should reject an unavailable spread and expose ownership feedback without acquiring access", () => {
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: vi.fn() }, vi.fn()));
    session.selectSpread("album", { ...spread, layout: { ...spread.layout, bleed: { state: "disabled", available: false } } });

    render(() => <CompositionControls session={session} unavailable={undefined} readerOpen={false} />);

    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toHaveAccessibleDescription("This spread has no eligible outer photo slots.");
    expect(screen.getByRole("checkbox", { name: "Spread bleed" })).toBeDisabled();
  });

  const ownerCases = [
    { initialOwner: "front", nextOwner: "back", currentLabel: "Front", nextLabel: "Back" },
    { initialOwner: "back", nextOwner: "front", currentLabel: "Back", nextLabel: "Front" },
  ] as const;

  it.each(ownerCases)("should present saved $initialOwner spine ownership as pressed", async ({ initialOwner, currentLabel, nextLabel }) => {
    await renderSpineOwner(initialOwner);

    expect(screen.getByRole("group", { name: "Spine/gutter owner" })).toContainElement(screen.getByRole("button", { name: nextLabel }));
    expect(screen.getByRole("button", { name: currentLabel })).toHaveAttribute("aria-pressed", "true");
  });

  it.each(ownerCases)("should not save reselected $initialOwner spine ownership", async ({ initialOwner, currentLabel }) => {
    const user = userEvent.setup();
    const { edit } = await renderSpineOwner(initialOwner);

    await user.click(screen.getByRole("button", { name: currentLabel }));

    expect(edit).not.toHaveBeenCalled();
  });

  it.each(ownerCases)(
    "should fence spine ownership while moving it from $initialOwner",
    async ({ initialOwner, nextOwner, currentLabel, nextLabel }) => {
      const user = userEvent.setup();
      const { edit } = await renderSpineOwner(initialOwner);
      const owner = screen.getByRole("button", { name: nextLabel });

      await user.click(owner);

      expect(screen.getByRole("button", { name: currentLabel })).toBeDisabled();
      expect(owner).toBeDisabled();
      expect(owner).toHaveAccessibleDescription("Saving photos. Please wait.");
      expect(edit).toHaveBeenCalledExactlyOnceWith("album", { kind: "cover" }, { operation: "spineOwner", owner: nextOwner });
    },
  );

  it.each(ownerCases)(
    "should press and focus acknowledged spine ownership moved from $initialOwner",
    async ({ initialOwner, nextOwner, currentLabel, nextLabel }) => {
      const user = userEvent.setup();
      const { acknowledge } = await renderSpineOwner(initialOwner);
      const owner = screen.getByRole("button", { name: nextLabel });
      await user.click(owner);
      moveFocusToBody();

      acknowledge({ ...cover, spineOwner: nextOwner, geometry: coverGeometries[nextOwner] });
      await waitFor(() => expect(owner).toBeEnabled());
      await waitFor(() => expect(owner).toHaveAttribute("aria-pressed", "true"));

      expect(owner).toHaveFocus();
      expect(screen.getByRole("button", { name: currentLabel })).toHaveAttribute("aria-pressed", "false");
    },
  );

  it("should hide spine ownership in reader mode", async () => {
    const { session, view } = await renderSpineOwner("front");
    view.unmount();

    render(() => <CompositionControls session={session} unavailable="Another editor owns this cover." readerOpen={true} />);

    expect(screen.queryByRole("group", { name: "Spine/gutter owner" })).not.toBeInTheDocument();
  });

  function renderStubbedControls() {
    const refs = buildPlacementSession();
    refs.setSnapshot({ ...spread, layout: { ...spread.layout, bleed: { state: "disabled", available: false } } });
    render(() => (
      <>
        <p id="shared">Read failed</p>
        <CompositionControls session={refs.session} unavailable={undefined} readerOpen={false} feedbackId="shared" />
      </>
    ));
    return refs;
  }

  function renderMixed() {
    const read = vi.fn();
    const edit = vi.fn();
    const refresh = vi.fn();
    const session = createRoot(() => createPlacementSession({ readPlacements: read, editPlacements: edit }, refresh));
    session.selectSpread("album", mixed);
    render(() => <CompositionControls session={session} unavailable={undefined} readerOpen={false} />);
    return { session, read, edit, refresh };
  }

  function renderStandardBleed(state: "disabled" | "enabled") {
    const deferred = createDeferredEdit();
    const session = createRoot(() => createPlacementSession({ readPlacements: vi.fn(), editPlacements: deferred.edit }, vi.fn()));
    session.selectSpread("album", { ...spread, layout: { ...spread.layout, bleed: { state, available: true } } });
    render(() => <CompositionControls session={session} unavailable={undefined} readerOpen={false} />);
    return deferred;
  }

  async function renderSpineOwner(initialOwner: "front" | "back") {
    const deferred = createDeferredEdit();
    const initial: CoverSnapshot = { ...cover, spineOwner: initialOwner, geometry: coverGeometries[initialOwner] };
    const session = createRoot(() =>
      createPlacementSession({ readPlacements: vi.fn().mockResolvedValue(initial), editPlacements: deferred.edit }, vi.fn()),
    );
    await session.load("album", { kind: "cover" });
    const view = render(() => <CompositionControls session={session} unavailable={undefined} readerOpen={false} />);
    return { ...deferred, session, view };
  }
});

function moveFocusToBody() {
  document.body.tabIndex = -1;
  document.body.focus();
  document.body.removeAttribute("tabindex");
}

function createDeferredEdit() {
  let acknowledge!: (value: SpreadSnapshot | CoverSnapshot) => void;
  const edit = vi.fn().mockImplementation(
    () =>
      new Promise<SpreadSnapshot | CoverSnapshot>((resolve) => {
        acknowledge = resolve;
      }),
  );
  return {
    edit,
    acknowledge: (value: SpreadSnapshot | CoverSnapshot) => {
      acknowledge(value);
    },
  };
}
