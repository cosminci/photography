import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@solidjs/testing-library";
import userEvent from "@testing-library/user-event";
import { createSignal, type ComponentProps } from "solid-js";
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
const firstPhotoSpread: Spread = { ...chapterOpening, id: "first", kind: "photos_only" };
const outlineSpreads: Spread[] = [
  opening,
  chapterOpening,
  firstPhotoSpread,
  { ...firstPhotoSpread, id: "middle" },
  { ...firstPhotoSpread, id: "last" },
];
const savedPhoto = {
  id: "photo",
  filename: "Saved.jpg",
  width: 1200,
  height: 800,
  capturedLocal: null,
  caption: null,
  thumbnail: { url: "/saved.jpg", width: 600, height: 400 },
};
const photoSlot = { id: "slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };
const photoPlacement = {
  id: "placement",
  kind: "spread" as const,
  slotId: photoSlot.id,
  photoId: savedPhoto.id,
  captionCorner: "bottom_right" as const,
  transform: { x: 0, y: 0, zoom: 1, mirrored: false },
};
const photoOpening: Spread = { ...opening, slots: [photoSlot], placements: [photoPlacement] };

describe("ChapterOutline", () => {
  it("should show chapter links in saved spread order", () => {
    renderOutline();

    const navigation = within(screen.getByRole("navigation", { name: "Album organization" }));
    expect(navigation.getAllByRole("link").map((link) => link.getAttribute("href"))).toEqual([
      "/albums/album",
      "?part=chapter",
      "?part=first",
      "?part=middle",
      "?part=last",
    ]);
  });

  it.each([
    ["Synopsis", "/albums/album", null, "Spread 1 / 5"],
    ["Kyoto", "?part=chapter", "chapter", "Spread 2 / 5"],
    ["Kyoto · Photo spread 1", "?part=first", "first", "Spread 3 / 5"],
  ] as const)("should select %s without leaving the navigator", async (name, href, part, position) => {
    const user = userEvent.setup();
    const { onSelect } = renderOutline();
    const link = screen.getByRole("link", { name });
    const location = window.location.href;

    await user.click(link);

    expect(link).toHaveAttribute("href", href);
    expect(link).toHaveFocus();
    expect(onSelect).toHaveBeenCalledExactlyOnceWith(part);
    expect(window.location.href).toBe(location);
    expect(screen.getByRole("link", { name, current: "page" })).toBe(link);
    expect(screen.getByText(position)).toBeInTheDocument();
  });

  it.each([
    ["First spread", null, "Synopsis"],
    ["Previous spread", "first", "Kyoto · Photo spread 1"],
    ["Next spread", "last", "Kyoto · Photo spread 3"],
    ["Last spread", "last", "Kyoto · Photo spread 3"],
  ] as const)("should navigate from the middle using %s", async (name, part, selectedLink) => {
    const user = userEvent.setup();
    const { onSelect } = renderOutline();

    await user.click(screen.getByRole("button", { name }));

    expect(onSelect).toHaveBeenCalledExactlyOnceWith(part);
    expect(screen.getByRole("link", { name: selectedLink, current: "page" })).toBeInTheDocument();
  });

  it.each([
    [null, "Previous spread", "Spread 1 / 5"],
    ["last", "Next spread", "Spread 5 / 5"],
    ["absent", "Next spread", "Choose a spread"],
  ] as const)("should disable unavailable navigation at %s", async (part, name, description) => {
    const user = userEvent.setup();
    const { onSelect } = renderOutline({ part });
    const button = screen.getByRole("button", { name });

    await user.click(button);

    expect(button).toBeDisabled();
    expect(button).toHaveAccessibleDescription(description);
    expect(onSelect).not.toHaveBeenCalled();
  });

  it.each([
    ["Add spread", "onAdd", ["chapter", "middle"]],
    ["Add chapter", "onCreate", []],
    ["Shift spread left", "onMove", ["middle", "earlier"]],
    ["Shift spread right", "onMove", ["middle", "later"]],
    ["Delete spread", "onDelete", ["middle"]],
  ] as const)("should send the focused %s button with its command", async (name, callback, args) => {
    const user = userEvent.setup();
    const callbacks = renderOutline();
    const opener = screen.getByRole("button", { name });

    await user.click(opener);

    expect(opener).toHaveFocus();
    expect(callbacks[callback]).toHaveBeenCalledExactlyOnceWith(...args, opener);
  });

  it.each([
    ["first", "Shift spread left", "This is the first photo spread in its chapter."],
    ["last", "Shift spread right", "This is the last photo spread in its chapter."],
  ] as const)("should keep the %s photo spread within its chapter", async (part, name, reason) => {
    const user = userEvent.setup();
    const homeOpening: Spread = { ...chapterOpening, id: "home-opening", chapter: "home" };
    const homePhoto: Spread = { ...firstPhotoSpread, id: "home-photo", chapter: "home" };
    const { onMove } = renderOutline({
      part,
      chapters: [
        { id: "home", name: "Home" },
        { id: "chapter", name: "Kyoto" },
        { id: "away", name: "Away" },
      ],
      spreads: [
        opening,
        homeOpening,
        homePhoto,
        ...outlineSpreads.slice(1),
        { ...homeOpening, id: "away-opening", chapter: "away" },
        { ...homePhoto, id: "away-photo", chapter: "away" },
      ],
    });
    const button = screen.getByRole("button", { name });

    await user.click(button);

    expect(button).toBeDisabled();
    expect(button).toHaveAccessibleDescription(reason);
    expect(onMove).not.toHaveBeenCalled();
  });

  it.each([
    ["Add spread", "onAdd"],
    ["Shift spread left", "onMove"],
    ["Shift spread right", "onMove"],
    ["Delete spread", "onDelete"],
    ["Add chapter", "onCreate"],
  ] as const)("should block %s while the workspace is locked", async (name, callback) => {
    const user = userEvent.setup();
    const [lockReason, setLockReason] = createSignal<string>();
    const callbacks = renderOutline({
      get unavailable() {
        return lockReason();
      },
      get creationReason() {
        return lockReason();
      },
    });
    const button = screen.getByRole("button", { name });

    setLockReason("Read saved workspace");
    await user.click(button);

    expect(button).toBeDisabled();
    expect(button).toHaveAccessibleDescription("Read saved workspace");
    expect(callbacks[callback]).not.toHaveBeenCalled();
  });

  it("should block deletion but permit moving when only destructive actions are locked", async () => {
    const user = userEvent.setup();
    const destructiveUnavailable = "Wait for the other editor";
    const { onDelete } = renderOutline({ destructiveUnavailable });
    const remove = screen.getByRole("button", { name: "Delete spread" });

    await user.click(remove);

    expect(remove).toBeDisabled();
    expect(remove).toHaveAccessibleDescription(destructiveUnavailable);
    expect(onDelete).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Shift spread left" })).toBeEnabled();
  });

  it("should release the navigation strip resize observer on unmount", () => {
    const { unmount } = renderOutline();
    const navigation = screen.getByRole("navigation", { name: "Album organization" });
    const observer = observers[0];
    if (observer === undefined) throw new Error("Navigator observer was not created");

    unmount();
    observer.callback([], observer);

    expect(observer.observe).toHaveBeenCalledExactlyOnceWith(navigation);
    expect(observer.disconnect).toHaveBeenCalledOnce();
  });

  it("should reload the rendered photograph after an image error", async () => {
    const user = userEvent.setup();
    renderOutline({ part: null, spreads: [photoOpening], photos: [savedPhoto] });
    const synopsis = within(screen.getByRole("link", { name: "Synopsis" }));
    const image = synopsis.getByAltText(savedPhoto.filename);
    expect(image).toHaveAttribute("src", savedPhoto.thumbnail.url);

    fireEvent.error(image);

    const alert = screen.getByRole("alert");
    expect(alert).toHaveTextContent("Some navigator photographs could not be loaded.");
    await user.click(within(alert).getByRole("button", { name: "Retry navigator photographs" }));

    expect(synopsis.getByAltText(savedPhoto.filename)).toHaveAttribute("src", "/saved.jpg?retry=1");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it.each([
    ["with a reload callback", true, 1],
    ["without a reload callback", false, 0],
  ] as const)("should report missing photo data %s", async (_name, hasReload, reloads) => {
    const user = userEvent.setup();
    const onRetry = vi.fn();
    const [photos, setPhotos] = createSignal<readonly (typeof savedPhoto)[]>([savedPhoto]);
    renderOutline({
      part: null,
      spreads: [photoOpening],
      get photos() {
        return photos();
      },
      ...(hasReload ? { onRetry } : {}),
    });

    setPhotos([]);
    const alert = screen.getByRole("alert");
    await user.click(within(alert).getByRole("button", { name: "Reload navigator data" }));

    expect(alert).toHaveTextContent("Saved navigator photo data is unavailable.");
    expect(within(screen.getByRole("link", { name: "Synopsis" })).queryByAltText(savedPhoto.filename)).not.toBeInTheDocument();
    expect(onRetry).toHaveBeenCalledTimes(reloads);
  });

  it("should render a layout-only thumbnail without a photograph", () => {
    const { container } = render(() => <SpreadThumbnail slots={[photoSlot, { ...photoSlot, id: "text", kind: "text", x: 50, width: 48 }]} />);

    expect(within(container).queryByAltText(savedPhoto.filename)).not.toBeInTheDocument();
  });

  it("should leave a thumbnail in place if its image fails without a recovery callback", () => {
    const { container } = render(() => <SpreadThumbnail slots={[photoSlot]} placements={[photoPlacement]} photos={[savedPhoto]} />);
    const image = within(container).getByAltText(savedPhoto.filename);

    fireEvent.error(image);

    expect(image).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should explain why chapters and spreads cannot be added at capacity", () => {
    const spreads = [...outlineSpreads, ...Array.from({ length: 60 }, (_, index) => ({ ...firstPhotoSpread, id: `extra-${String(index)}` }))];
    renderOutline({ spreads, creationReason: getChapterCapacityReason(spreads.length) });

    expect(screen.getByRole("button", { name: "Add chapter" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Add chapter" })).toHaveAccessibleDescription(
      "This album has 65 interior spreads. No more chapters can be added.",
    );
    expect(screen.getByRole("button", { name: "Add spread" })).toBeDisabled();
    expect(screen.getByRole("button", { name: "Add spread" })).toHaveAccessibleDescription(
      "This album has 65 interior spreads. No more spreads can be added.",
    );
    for (const paragraph of screen.getAllByText("This album has 65 interior spreads. No more chapters can be added.", { selector: "p" })) {
      expect(paragraph).toBeVisible();
    }
    expect(screen.getByText("This album has 65 interior spreads. No more spreads can be added.", { selector: "p" })).toBeVisible();
  });

  it.each([
    [64, undefined],
    [65, "This album has 65 interior spreads. No more chapters can be added."],
  ] as const)("should explain chapter creation availability at %i spreads", (count, expected) => {
    expect(getChapterCapacityReason(count)).toBe(expected);
  });

  function renderOutline(options: Partial<ComponentProps<typeof ChapterOutline>> = {}) {
    const [part, setPart] = createSignal<string | null>(options.part === undefined ? "middle" : options.part);
    const callbacks = {
      onSelect: vi.fn((selection: string | null) => setPart(selection)),
      onCreate: vi.fn(),
      onAdd: vi.fn(),
      onMove: vi.fn(),
      onDelete: vi.fn(),
    };
    const { unmount } = render(() => (
      <ChapterOutline
        albumId="album"
        chapters={[{ id: "chapter", name: "Kyoto" }]}
        spreads={outlineSpreads}
        creationReason={undefined}
        unavailable={undefined}
        {...options}
        {...callbacks}
        part={part()}
      />
    ));
    return { ...callbacks, unmount };
  }

  const availableActions = { add: undefined, earlier: undefined, later: undefined, remove: undefined };
  const photoSelection = "Select a photo spread first.";
  const photoActions = { earlier: photoSelection, later: photoSelection, remove: photoSelection };
  const missingSelection = { add: "Select a chapter opening or photo spread first.", ...photoActions };
  const firstPhoto = "This is the first photo spread in its chapter.";
  const lastPhoto = "This is the last photo spread in its chapter.";
  it.each([
    {
      name: "unavailable",
      selectedIndex: undefined,
      total: 65,
      unavailable: "Saving changes.",
      expected: { add: "Saving changes.", earlier: "Saving changes.", later: "Saving changes.", remove: "Saving changes." },
    },
    { name: "no selection", selectedIndex: undefined, total: 7, unavailable: undefined, expected: missingSelection },
    { name: "album opening", selectedIndex: 0, total: 7, unavailable: undefined, expected: missingSelection },
    { name: "chapter opening", selectedIndex: 1, total: 7, unavailable: undefined, expected: { add: undefined, ...photoActions } },
    {
      name: "capacity",
      selectedIndex: 3,
      total: 65,
      unavailable: undefined,
      expected: { ...availableActions, add: "This album has 65 interior spreads. No more spreads can be added." },
    },
    { name: "first", selectedIndex: 2, total: 7, unavailable: undefined, expected: { ...availableActions, earlier: firstPhoto } },
    { name: "middle", selectedIndex: 3, total: 7, unavailable: undefined, expected: availableActions },
    { name: "last", selectedIndex: 4, total: 7, unavailable: undefined, expected: { ...availableActions, later: lastPhoto } },
    { name: "single", selectedIndex: 6, total: 7, unavailable: undefined, expected: { ...availableActions, earlier: firstPhoto, later: lastPhoto } },
  ])("should explain spread actions for $name", ({ selectedIndex, total, unavailable, expected }) => {
    const spreads: Spread[] = [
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
    const selected = selectedIndex === undefined ? undefined : spreads[selectedIndex];
    const remaining = Array.from({ length: total - spreads.length }, (_, index): Spread => ({
      id: `other-${String(index)}`,
      bleed: { state: "disabled" as const, available: true },
      templateId: "layout",
      kind: "photos_only",
      chapter: "other",
      slots: [],
      placements: [],
    }));
    expect(explainSpreadActions([...spreads, ...remaining], selected, unavailable)).toEqual(expected);
  });
});
