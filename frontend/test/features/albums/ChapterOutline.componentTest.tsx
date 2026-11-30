import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import {
  ChapterOutline,
  SpreadThumbnail,
  getChapterCapacityReason,
  explainSpreadActions,
} from "../../../src/features/albums/workspace/ChapterOutline";
import type { Spread } from "../../../src/features/albums/model/Workspace";

const observers: Observer[] = [];
class Observer implements ResizeObserver {
  constructor(readonly callback: ResizeObserverCallback) {
    observers.push(this);
  }
  observe = vi.fn<ResizeObserver["observe"]>();
  unobserve = vi.fn<ResizeObserver["unobserve"]>();
  disconnect = vi.fn<ResizeObserver["disconnect"]>();
}
beforeEach(() => {
  vi.clearAllMocks();
  observers.length = 0;
  vi.stubGlobal("ResizeObserver", Observer);
});
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe("ChapterOutline", () => {
  const opening: Spread = {
    id: "opening",
    kind: "album_start",
    chapter: null,
    templateId: "layout",
    slots: [],
    placements: [],
    bleed: { state: "disabled", available: true },
  };
  const chapterOpening: Spread = { ...opening, id: "chapter-opening", kind: "chapter_start", chapter: "chapter" };
  const first: Spread = { ...chapterOpening, id: "first", kind: "photos_only" };
  const outlineSpreads = [opening, chapterOpening, first, { ...first, id: "middle" }, { ...first, id: "last" }];
  const savedPhoto = {
    id: "photo",
    filename: "Saved.jpg",
    width: 1200,
    height: 800,
    capturedLocal: null,
    caption: null,
    thumbnail: { url: "/saved.jpg", width: 600, height: 400 },
  };
  const slot = { id: "slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };
  const placement = {
    id: "placement",
    kind: "spread" as const,
    slotId: slot.id,
    photoId: savedPhoto.id,
    captionCorner: "bottom_right" as const,
    transform: { x: 0, y: 0, zoom: 1, mirrored: false },
  };

  const availableActions = { add: undefined, earlier: undefined, later: undefined, remove: undefined };
  const photoSelection = "Select a photo spread first.";
  const photoActions = { earlier: photoSelection, later: photoSelection, remove: photoSelection };
  const missingSelection = { add: "Select a chapter opening or photo spread first.", ...photoActions };
  const firstPhoto = "This is the first photo spread in its chapter.";
  const lastPhoto = "This is the last photo spread in its chapter.";
  const actionSpreads: Spread[] = [
    {
      id: "album",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "album_start",
      chapter: null,
      slots: [],
      placements: [],
    },
    {
      id: "opening",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "chapter_start",
      chapter: "vacation",
      slots: [],
      placements: [],
    },
    ...["first", "middle", "last"].map((id) => ({
      id,
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "photos_only" as const,
      chapter: "vacation",
      slots: [],
      placements: [],
    })),
    {
      id: "home-opening",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "chapter_start",
      chapter: "home",
      slots: [],
      placements: [],
    },
    {
      id: "single",
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "photos_only",
      chapter: "home",
      slots: [],
      placements: [],
    },
  ];

  it.each([
    { name: "Add spread", callback: "onAdd", args: ["chapter", "middle"] },
    { name: "Shift spread left", callback: "onMove", args: ["middle", "earlier"] },
    { name: "Shift spread right", callback: "onMove", args: ["middle", "later"] },
    { name: "Delete spread", callback: "onDelete", args: ["middle"] },
    { name: "Add chapter", callback: "onCreate", args: [] },
  ] as const)("should deliver $name for the selected spread with its opener", async ({ name, callback, args }) => {
    const user = userEvent.setup();
    const outline = renderOutline();
    const button = screen.getByRole("button", { name });

    await user.click(button);

    expect(outline[callback]).toHaveBeenCalledExactlyOnceWith(...args, button);
  });

  it.each([
    { name: "Synopsis", role: "link", selected: null },
    { name: "Kyoto", role: "link", selected: "chapter" },
    { name: "Kyoto · Photo spread 1", role: "link", selected: "first" },
    { name: "First spread", role: "button", selected: null },
    { name: "Previous spread", role: "button", selected: "first" },
    { name: "Next spread", role: "button", selected: "last" },
    { name: "Last spread", role: "button", selected: "last" },
  ] as const)("should select $selected from $name", async ({ name, role, selected }) => {
    const user = userEvent.setup();
    const { onSelect } = renderOutline();

    await user.click(screen.getByRole(role, { name }));

    expect(onSelect).toHaveBeenCalledExactlyOnceWith(selected);
  });

  it("should explain unavailable chapter creation", () => {
    const { setUnavailable } = renderOutline();

    setUnavailable("Read saved workspace");

    expect(screen.getByRole("button", { name: "Add chapter" })).toHaveAccessibleDescription("Read saved workspace");
  });

  it("should ask for a spread when the selected part is absent", () => {
    const { setPart } = renderOutline();

    setPart("absent");

    expect(screen.getByText("Choose a spread")).toBeInTheDocument();
  });

  it("should disconnect the navigator observer once disposed", async () => {
    renderOutline();
    await Promise.resolve();
    cleanup();
    const observer = observers[0];
    if (observer === undefined) throw new Error("Navigator observer was not created");

    observer.callback([], observer);

    expect(observer.disconnect).toHaveBeenCalledOnce();
  });

  it("should show capacity feedback and present saved navigator media", () => {
    renderFullOutline();

    expect(screen.getByRole("img", { name: "Saved.jpg", hidden: true })).toHaveAttribute("src", "/saved.jpg");
    expect(screen.getByText("This album has 65 interior spreads. No more chapters can be added.")).toBeInTheDocument();
  });

  it("should retry navigator media after an image error", async () => {
    const user = userEvent.setup();
    renderFullOutline();
    fireEvent.error(screen.getByRole("img", { name: "Saved.jpg", hidden: true }));

    await user.click(screen.getByRole("button", { name: "Retry navigator photographs" }));

    expect(screen.getByRole("img", { name: "Saved.jpg", hidden: true })).toHaveAttribute("src", "/saved.jpg?retry=1");
  });

  it("should reload navigator data when referenced photos are missing", async () => {
    const user = userEvent.setup();
    const { retry, setPhotos } = renderFullOutline();
    setPhotos([]);

    await user.click(screen.getByRole("button", { name: "Reload navigator data" }));

    expect(retry).toHaveBeenCalledOnce();
  });

  it("should keep a thumbnail photograph after an image error without a recovery callback", () => {
    render(() => (
      <SpreadThumbnail slots={[slot, { ...slot, id: "text", kind: "text", x: 50, width: 48 }]} placements={[placement]} photos={[savedPhoto]} />
    ));

    fireEvent.error(screen.getByRole("img", { name: "Saved.jpg", hidden: true }));

    expect(screen.getByRole("img", { name: "Saved.jpg", hidden: true })).toHaveAttribute("src", "/saved.jpg");
  });

  it("should not present media for a thumbnail without saved photographs", () => {
    render(() => <SpreadThumbnail slots={[slot]} />);

    expect(screen.queryByRole("img", { hidden: true })).not.toBeInTheDocument();
  });

  it.each([
    [64, undefined],
    [65, "This album has 65 interior spreads. No more chapters can be added."],
  ] as const)("should explain chapter creation availability at %i spreads", (count, expected) => {
    expect(getChapterCapacityReason(count)).toBe(expected);
  });

  it.each([
    {
      name: "unavailable",
      selected: undefined,
      total: 65,
      unavailable: "Saving changes.",
      expected: { add: "Saving changes.", earlier: "Saving changes.", later: "Saving changes.", remove: "Saving changes." },
    },
    { name: "no selection", selected: undefined, total: 7, unavailable: undefined, expected: missingSelection },
    { name: "album opening", selected: actionSpreads[0], total: 7, unavailable: undefined, expected: missingSelection },
    { name: "chapter opening", selected: actionSpreads[1], total: 7, unavailable: undefined, expected: { add: undefined, ...photoActions } },
    {
      name: "capacity",
      selected: actionSpreads[3],
      total: 65,
      unavailable: undefined,
      expected: { ...availableActions, add: "This album has 65 interior spreads. No more spreads can be added." },
    },
    { name: "first", selected: actionSpreads[2], total: 7, unavailable: undefined, expected: { ...availableActions, earlier: firstPhoto } },
    { name: "middle", selected: actionSpreads[3], total: 7, unavailable: undefined, expected: availableActions },
    { name: "last", selected: actionSpreads[4], total: 7, unavailable: undefined, expected: { ...availableActions, later: lastPhoto } },
    {
      name: "single",
      selected: actionSpreads[6],
      total: 7,
      unavailable: undefined,
      expected: { ...availableActions, earlier: firstPhoto, later: lastPhoto },
    },
  ])("should explain spread actions for $name", ({ selected, total, unavailable, expected }) => {
    const remaining = Array.from({ length: total - actionSpreads.length }, (_, index): Spread => ({
      id: `other-${String(index)}`,
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "photos_only",
      chapter: "other",
      slots: [],
      placements: [],
    }));
    expect(explainSpreadActions([...actionSpreads, ...remaining], selected, unavailable)).toEqual(expected);
  });

  function renderOutline() {
    const [part, setPart] = createSignal<string | null>("middle");
    const [unavailable, setUnavailable] = createSignal<string>();
    const callbacks = { onSelect: vi.fn(), onCreate: vi.fn(), onAdd: vi.fn(), onMove: vi.fn(), onDelete: vi.fn() };
    render(() => (
      <ChapterOutline
        albumId="album"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        spreads={outlineSpreads}
        part={part()}
        unavailable={unavailable()}
        creationReason={unavailable()}
        {...callbacks}
      />
    ));
    return { ...callbacks, setPart, setUnavailable };
  }

  function renderFullOutline() {
    const [photos, setPhotos] = createSignal<readonly (typeof savedPhoto)[]>([savedPhoto]);
    const retry = vi.fn();
    const photoOpening: Spread = { ...opening, slots: [slot], placements: [placement] };
    const spreads = Array.from({ length: 65 }, (_, index) => ({ ...photoOpening, id: `spread-${String(index)}` }));
    render(() => (
      <ChapterOutline
        albumId="album"
        chapters={[]}
        spreads={spreads}
        photos={photos()}
        part={null}
        creationReason="Capacity reached"
        unavailable={undefined}
        onSelect={vi.fn()}
        onCreate={vi.fn()}
        onAdd={vi.fn()}
        onMove={vi.fn()}
        onDelete={vi.fn()}
        onRetry={retry}
      />
    ));
    return { retry, setPhotos };
  }
});
